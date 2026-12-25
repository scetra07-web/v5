package de.carve;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Follows the Spotify desktop app through the Windows media controls (the same data as the
 * volume popup) and loads matching synced lyrics. Needs no login.
 */
final class Spotify {
    private record Track(boolean playing, long position, long duration, String artist, String title, long received) {
        String key() { return artist + "\n" + title; }
    }

    private static final String SCRIPT = """
            $ErrorActionPreference = 'SilentlyContinue'
            [Console]::OutputEncoding = [Text.Encoding]::UTF8
            Add-Type -AssemblyName System.Runtime.WindowsRuntime
            $asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
                $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
                $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
            function Await($operation, $type) {
                $task = $asTask.MakeGenericMethod($type).Invoke($null, @($operation))
                if ($task.Wait(3000)) { $task.Result }
            }
            $managerType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager,Windows.Media.Control,ContentType=WindowsRuntime]
            $propertyType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties,Windows.Media.Control,ContentType=WindowsRuntime]
            $manager = Await ($managerType::RequestAsync()) $managerType
            if (-not $manager) { exit 1 }
            while ($true) {
                $line = 'none'
                $session = $manager.GetSessions() | Where-Object { $_.SourceAppUserModelId -match 'Spotify' } | Select-Object -First 1
                if ($session) {
                    $media = Await ($session.TryGetMediaPropertiesAsync()) $propertyType
                    $time = $session.GetTimelineProperties()
                    $playing = $session.GetPlaybackInfo().PlaybackStatus -eq 'Playing'
                    $position = $time.Position.TotalMilliseconds
                    $duration = $time.EndTime.TotalMilliseconds
                    if ($playing) {
                        $age = ([DateTimeOffset]::Now - $time.LastUpdatedTime).TotalMilliseconds
                        if ($age -gt 0 -and $age -lt $duration + 5000) { $position += $age }
                    }
                    if ($media.Title) {
                        $line = @([int]$playing, [long]$position, [long]$duration,
                            ($media.Artist -replace '\\s', ' '), ($media.Title -replace '\\s', ' ')) -join "`t"
                    }
                }
                try { [Console]::Out.WriteLine($line); [Console]::Out.Flush() } catch { break }
                Start-Sleep -Milliseconds 500
            }
            """;

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private static volatile Track latest;
    private static volatile Process process;
    private static long nextStart;
    private static String key = "";
    private static long keySince, anchor, pausedAt, seen;
    private static boolean loaded, playing, active;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(Spotify::stop));
    }

    static boolean enabled() { return Settings.number("spotifySync", 1) == 1; }

    static boolean active() { return active; }

    static long position() { return playing ? System.currentTimeMillis() - anchor : pausedAt; }

    static String describe() {
        if (!enabled()) return "Spotify Sync: aus";
        if (!WINDOWS) return "Spotify Sync: nur unter Windows";
        if (!active) return "Spotify Sync: an (warte auf Spotify)";
        int offset = Settings.number("spotifyOffset", 0);
        return "Spotify Sync: an" + (offset == 0 ? "" : String.format(" (%+.1fs)", offset / 1000.0));
    }

    private static void stop() {
        Process running = process;
        if (running != null) running.destroy();
    }

    private static void start() {
        if (System.currentTimeMillis() < nextStart) return;
        nextStart = System.currentTimeMillis() + 30000;
        try {
            Path script = Lyrics.FOLDER.getParent().resolve("spotify.ps1");
            Files.createDirectories(script.getParent());
            Files.writeString(script, SCRIPT);
            Process started = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-File", script.toAbsolutePath().toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process = started;
            Thread reader = new Thread(() -> read(started), "SnowVisuals-Spotify");
            reader.setDaemon(true);
            reader.start();
        } catch (IOException e) {
            System.err.println("Snow Visuals: " + e.getMessage());
        }
    }

    private static void read(Process source) {
        try (var in = new BufferedReader(new InputStreamReader(source.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) latest = parse(line.replace("\uFEFF", ""));
        } catch (IOException e) {
            System.err.println("Snow Visuals: " + e.getMessage());
        }
    }

    private static Track parse(String line) {
        String[] p = line.split("\t", -1);
        if (p.length != 5) return null;
        try {
            return new Track(p[0].equals("1"), Long.parseLong(p[1]), Long.parseLong(p[2]), p[3], p[4], System.currentTimeMillis());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Called every client tick on the main thread. */
    static void tick() {
        if (!WINDOWS || !enabled()) {
            release();
            stop();
            process = null;
            latest = null;
            nextStart = 0;
            return;
        }
        if (process == null || !process.isAlive()) start();
        Track track = latest;
        long now = System.currentTimeMillis();
        if (track == null || now - track.received() > 4000) {
            release();
            return;
        }
        if (!track.key().equals(key)) {
            key = track.key();
            keySince = now;
            loaded = false;
            seen = 0;
            Lyrics.lines = List.of();
            Lyrics.title = track.artist() + " - " + track.title();
        }
        if (track.received() != seen) {
            seen = track.received();
            long start = track.received() - track.position();
            // ignore small jitter between two readings, but follow seeking at once
            if (!active || !playing || Math.abs(start - anchor) > 300) anchor = start;
            pausedAt = track.position();
            playing = track.playing();
        }
        active = true;
        Lyrics.playing = playing;
        // wait a moment after a song change, Spotify reports the new length slightly late
        if (!loaded && now - keySince > 1200) {
            loaded = true;
            load(track);
        }
    }

    private static void release() {
        if (!active) return;
        Lyrics.freeze(position(), false);
        active = false;
        key = "";
    }

    private static Path cache(Track track) {
        String safe = (track.artist() + " - " + track.title()).replaceAll("[^\\p{L}\\p{N} ._-]", "").trim();
        return Lyrics.FOLDER.resolve((safe.length() > 80 ? safe.substring(0, 80) : safe) + ".lrc");
    }

    private static void show(Track track, String lrc) {
        Lyrics.lines = Lyrics.parse(lrc);
        Lyrics.status = "Spotify: " + track.title();
        SkyLyrics.recenter();
    }

    private static void load(Track track) {
        try {
            Path file = cache(track);
            if (Files.exists(file)) {
                show(track, Files.readString(file));
                return;
            }
        } catch (IOException e) {
            System.err.println("Snow Visuals: " + e.getMessage());
        }
        Lyrics.status = "Suche Lyrics...";
        request(track, "track_name=" + encode(track.title()) + "&artist_name=" + encode(track.artist()), true);
    }

    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    private static void request(Track track, String query, boolean retry) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://lrclib.net/api/search?" + query))
                .header("User-Agent", "SnowVisuals/1.2")
                .timeout(Duration.ofSeconds(15))
                .build();
        HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete((response, error) -> {
            String found = null;
            boolean failed = false;
            try {
                if (error != null || response.statusCode() != 200) throw new IOException("request failed");
                found = best(response.body(), track.duration());
            } catch (Exception e) {
                failed = true;
            }
            String lrc = found;
            boolean broken = failed;
            Minecraft.getInstance().execute(() -> {
                if (!track.key().equals(key)) return; // song changed meanwhile
                if (lrc != null) {
                    show(track, lrc);
                    try {
                        Files.createDirectories(Lyrics.FOLDER);
                        Files.writeString(cache(track), lrc);
                    } catch (IOException e) {
                        System.err.println("Snow Visuals: " + e.getMessage());
                    }
                } else if (broken) {
                    Lyrics.status = "Suche fehlgeschlagen";
                } else if (retry) {
                    // second try without additions like "(feat. ...)" or "- Remastered"
                    String title = track.title().replaceAll("\\s*[(\\[].*?[)\\]]", "").replaceAll("\\s+-\\s+.*$", "");
                    String artist = track.artist().split(",")[0];
                    request(track, "q=" + encode(artist + " " + title), false);
                } else {
                    Lyrics.status = "Keine synchronen Lyrics für diesen Song";
                }
            });
        });
    }

    /** The synced result whose length is closest to the running song, or null. */
    private static String best(String body, long duration) {
        String best = null;
        double closest = Double.MAX_VALUE;
        for (JsonElement element : JsonParser.parseString(body).getAsJsonArray()) {
            var o = element.getAsJsonObject();
            var synced = o.get("syncedLyrics");
            var length = o.get("duration");
            if (synced == null || synced.isJsonNull() || synced.getAsString().isBlank()) continue;
            double off = duration <= 0 || length == null || length.isJsonNull() ? 0
                    : Math.abs(length.getAsDouble() - duration / 1000.0);
            if (off < closest && off <= 8) {
                closest = off;
                best = synced.getAsString();
            }
        }
        return best;
    }
}
