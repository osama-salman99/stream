package work.osmosis.stream.library;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Reads what a video file is (its length, size on screen and how it is encoded) with ffprobe, and takes
 * one still picture out of it with ffmpeg. Both are optional: without them, or when a file cannot be
 * read, the video still plays, only without a length or a picture on its tile.
 */
@Component
public class Prober {

    private static final Logger log = LoggerFactory.getLogger(Prober.class);

    /** What ffprobe could tell; any part may be unknown. */
    public record Facts(Double duration, Integer width, Integer height, String videoCodec, String audioCodec) {
    }

    /** A cover picture inside a music or video file is listed as a video stream too; it is not the film. */
    private static final Set<String> STILLS = Set.of("mjpeg", "png", "bmp", "gif", "webp");

    private static final Pattern LINE = Pattern.compile("^streams\\.stream\\.(\\d+)\\.(\\w+)=\"?(.*?)\"?$");
    private static final Pattern DURATION = Pattern.compile("^format\\.duration=\"?([0-9.]+)\"?$");

    private final String ffprobe;
    private final String ffmpeg;
    private final boolean nice = Files.isExecutable(Path.of("/usr/bin/nice"));
    private final boolean choom = Files.isExecutable(Path.of("/usr/bin/choom"));

    public Prober(@Value("${stream.ffprobe:ffprobe}") String ffprobe, @Value("${stream.ffmpeg:ffmpeg}") String ffmpeg) {
        this.ffprobe = ffprobe;
        this.ffmpeg = ffmpeg;
    }

    /** What the file is, or {@code null} when ffprobe is missing or could not read it. */
    public Facts probe(Path file) {
        String out = run(30, ffprobe, "-v", "error", "-show_entries",
                "format=duration:stream=codec_type,codec_name,width,height", "-of", "flat", file.toString());
        return out == null ? null : parse(out);
    }

    /** ffprobe's flat listing, turned into the facts kept about a video. */
    static Facts parse(String flat) {
        Double duration = null;
        Map<Integer, Map<String, String>> streams = new TreeMap<>();
        for (String raw : flat.split("\\R")) {
            String line = raw.trim();
            Matcher d = DURATION.matcher(line);
            if (d.matches()) {
                try {
                    duration = Double.valueOf(d.group(1));
                } catch (NumberFormatException e) {
                    // "N/A": a file whose length is not written down
                }
                continue;
            }
            Matcher m = LINE.matcher(line);
            if (m.matches()) {
                streams.computeIfAbsent(Integer.valueOf(m.group(1)), k -> new TreeMap<>()).put(m.group(2), m.group(3));
            }
        }
        Integer width = null;
        Integer height = null;
        String video = null;
        String audio = null;
        for (Map<String, String> s : streams.values()) {
            String type = s.get("codec_type");
            String codec = s.getOrDefault("codec_name", "").toLowerCase(Locale.ROOT);
            if ("video".equals(type) && video == null && !STILLS.contains(codec)) {
                video = codec;
                width = number(s.get("width"));
                height = number(s.get("height"));
            } else if ("audio".equals(type) && audio == null) {
                audio = codec;
            }
        }
        if (duration != null && (duration.isNaN() || duration <= 0)) duration = null;
        return new Facts(duration, width, height, clip(video), clip(audio));
    }

    private static Integer number(String s) {
        try {
            return s == null ? null : Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String clip(String s) {
        if (s == null || s.isBlank()) return null;
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    /** Writes the frame at {@code at} seconds as a small JPEG. True when the picture is there afterwards. */
    public boolean poster(Path file, double at, Path out) {
        // One thread and a small picture: this runs beside everything else on the server.
        String done = run(120, ffmpeg, "-v", "error", "-threads", "1", "-ss", String.format(Locale.ROOT, "%.2f", at),
                "-i", file.toString(), "-an", "-sn", "-frames:v", "1", "-vf", "scale=640:-2", "-q:v", "5", "-y",
                out.toString());
        try {
            if (done != null && Files.isRegularFile(out) && Files.size(out) > 0) return true;
            Files.deleteIfExists(out);
        } catch (IOException e) {
            log.warn("could not check the poster {}", out.getFileName());
        }
        return false;
    }

    /**
     * Writes a small picture of the film near {@code at} seconds, fitted inside {@code width} x {@code height}.
     * Only whole pictures the file keeps are decoded (the first at or after {@code at}), so each takes a moment
     * even in a long 4K film. True when the picture is there afterwards.
     */
    public boolean still(Path file, double at, int width, int height, Path out) {
        String done = run(30, ffmpeg, "-v", "error", "-threads", "1", "-skip_frame", "nokey",
                "-ss", String.format(Locale.ROOT, "%.2f", at), "-i", file.toString(), "-an", "-sn", "-frames:v", "1",
                "-vf", "scale=" + width + ":" + height + ":force_original_aspect_ratio=decrease", "-q:v", "4", "-y",
                out.toString());
        try {
            if (done != null && Files.isRegularFile(out) && Files.size(out) > 0) return true;
            Files.deleteIfExists(out);
        } catch (IOException e) {
            log.warn("could not check the still {}", out.getFileName());
        }
        return false;
    }

    /** Runs a tool to its end; its output, or {@code null} when it is missing, fails or takes too long. */
    private String run(int seconds, String... command) {
        List<String> cmd = new ArrayList<>();
        if (nice) {
            cmd.addAll(List.of("/usr/bin/nice", "-n", "15"));
        }
        if (choom) {
            // Should memory run short while a large film is being read, it is the tool that goes, never the app
            // (they may share one memory allowance on the server).
            cmd.addAll(List.of("/usr/bin/choom", "-n", "1000", "--"));
        }
        cmd.addAll(List.of(command));
        Process p = null;
        try {
            Path out = Files.createTempFile("stream-tool", ".out");
            try {
                p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile())
                        .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))).start();
                if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    log.warn("{} took longer than {} s and was stopped", command[0], seconds);
                    return null;
                }
                String text = Files.readString(out, StandardCharsets.UTF_8);
                if (p.exitValue() != 0) {
                    log.info("{} could not read the file: {}", command[0], text.lines().findFirst().orElse("no reason given"));
                    return null;
                }
                return text;
            } finally {
                Files.deleteIfExists(out);
            }
        } catch (IOException e) {
            // Not installed: videos simply have no length or picture.
            log.debug("{} is not available: {}", command[0], e.getMessage());
            return null;
        } catch (InterruptedException e) {
            if (p != null) p.destroyForcibly();
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
