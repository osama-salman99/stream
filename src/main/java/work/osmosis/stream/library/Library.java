package work.osmosis.stream.library;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

/**
 * The videos folder and what is known about each file in it.
 *
 * <p>The folder is the truth: a file copied into it by hand becomes a video on the page within half a
 * minute, and one removed by hand disappears from it. The database only adds what a folder cannot hold:
 * a title, the length and picture read from the file, and where the video was left.
 */
@Component
public class Library {

    private static final Logger log = LoggerFactory.getLogger(Library.class);

    /** What counts as a video, and what a browser is told it is. */
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("mp4", "video/mp4"), Map.entry("m4v", "video/mp4"), Map.entry("mov", "video/quicktime"),
            Map.entry("webm", "video/webm"), Map.entry("mkv", "video/x-matroska"), Map.entry("avi", "video/x-msvideo"),
            Map.entry("ts", "video/mp2t"), Map.entry("m2ts", "video/mp2t"), Map.entry("mpg", "video/mpeg"),
            Map.entry("mpeg", "video/mpeg"), Map.entry("wmv", "video/x-ms-wmv"), Map.entry("flv", "video/x-flv"),
            Map.entry("3gp", "video/3gpp"), Map.entry("ogv", "video/ogg"));

    /** A file still being copied in by hand keeps changing; it is left alone until it has been quiet this long. */
    private static final Duration SETTLE = Duration.ofSeconds(30);

    /** How long a deleted video can still be brought back with Undo. */
    static final Duration UNDO = Duration.ofSeconds(20);

    private final VideoRepository videos;
    private final Prober prober;
    private final Path root;
    private final long keepFree;
    /** One file at a time: reading a film and cutting its picture is the heaviest thing this app does. */
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "video-reader");
        t.setDaemon(true);
        return t;
    });
    private final Set<Long> reading = ConcurrentHashMap.newKeySet();

    public Library(VideoRepository videos, Prober prober, @Value("${stream.data-dir:./data}") String dataDir,
            @Value("${stream.keep-free:2GB}") DataSize keepFree) {
        this.videos = videos;
        this.prober = prober;
        this.root = Path.of(dataDir).toAbsolutePath().normalize();
        this.keepFree = keepFree.toBytes();
    }

    @PostConstruct
    void folders() throws IOException {
        for (Path p : List.of(videosDir(), postersDir(), partsDir(), appDir(), storyboardsDir())) Files.createDirectories(p);
    }

    @PreDestroy
    void stop() {
        reader.shutdownNow();
    }

    public Path videosDir() {
        return root.resolve("videos");
    }

    public Path postersDir() {
        return root.resolve("posters");
    }

    public Path storyboardsDir() {
        return root.resolve("storyboards");
    }

    /** Where a video's sheet of small pictures is kept, whether or not it is made yet. */
    public Path storyboard(Video v) {
        return storyboardsDir().resolve(v.getId() + ".jpg");
    }

    public Path partsDir() {
        return root.resolve("parts");
    }

    public Path appDir() {
        return root.resolve("app");
    }

    /** The library as the page shows it, newest first. */
    public List<Video> list() {
        return videos.findByDeletedAtIsNullOrderByAddedAtDescIdDesc();
    }

    public Optional<Video> find(long id) {
        return videos.findByIdAndDeletedAtIsNull(id);
    }

    /** Where a video's file is, or nothing when the file is no longer there. */
    public Optional<Path> file(Video v) {
        Path p = videosDir().resolve(v.getFile()).normalize();
        return p.getParent().equals(videosDir()) && Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    public Optional<Path> poster(Video v) {
        if (v.getPoster() == null) return Optional.empty();
        Path p = postersDir().resolve(v.getPoster()).normalize();
        return p.getParent().equals(postersDir()) && Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** What a browser is told the file is; nothing for a name that is not a video. */
    public static Optional<String> contentType(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? Optional.empty() : Optional.ofNullable(TYPES.get(name.substring(dot + 1).toLowerCase(Locale.ROOT)));
    }

    /** Room left for new videos, after what must stay free. */
    public long room() {
        try {
            return Math.max(0, Files.getFileStore(videosDir()).getUsableSpace() - keepFree);
        } catch (IOException e) {
            return 0;
        }
    }

    /** The title a file gets until someone gives it a better one: its name without the ending, read as words. */
    static String titleOf(String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        if (!base.contains(" ")) base = base.replace('_', ' ').replace('.', ' ');
        base = base.replaceAll("\\s+", " ").trim();
        if (base.isEmpty()) base = "Video";
        return base.length() > 200 ? base.substring(0, 200).trim() : base;
    }

    /**
     * A name that is safe to keep on disk for what the sender called the file: no folders, no control
     * characters, never hidden, and not longer than a file name may be.
     */
    static String safeName(String original) {
        String name = original == null ? "" : original;
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        name = name.replaceAll("[\\p{Cntrl}<>:\"|?*]", "").replaceAll("\\s+", " ").trim();
        while (name.startsWith(".")) name = name.substring(1);
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String base = dot > 0 ? name.substring(0, dot).trim() : name;
        if (base.isEmpty()) base = "video";
        // 255 bytes is the most a file name may be; other alphabets take up to four bytes a letter.
        while (base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 180) base = base.substring(0, base.length() - 1);
        return ext.isEmpty() ? base : base + "." + ext;
    }

    /**
     * Takes a finished upload into the library under the name it was sent with (numbered when that name
     * is taken) and returns its video.
     */
    public Video take(Path arrived, String originalName) throws IOException {
        String name = safeName(originalName);
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int n = 1; n < 1000; n++) {
            String candidate = n == 1 ? name : base + " (" + n + ")" + ext;
            Path target = videosDir().resolve(candidate);
            try {
                // Claims the name first, so two uploads of "film.mp4" finishing together cannot both take it.
                Files.createFile(target);
            } catch (FileAlreadyExistsException e) {
                continue;
            }
            Files.move(arrived, target, StandardCopyOption.REPLACE_EXISTING);
            Video v = register(candidate, Files.size(target));
            if (v == null) throw new IOException("the video could not be listed");
            return v;
        }
        throw new IOException("no free name for " + name);
    }

    /** Lists a file of the folder as a video and starts reading it; the existing video when it is listed already. */
    private Video register(String file, long size) {
        Video v;
        try {
            v = videos.save(new Video(file, titleOf(file), size, Instant.now()));
        } catch (DataIntegrityViolationException e) {
            // The other running copy (there are two during a release) listed it first.
            return null;
        }
        read(v.getId());
        return v;
    }

    /**
     * Brings the list in line with the folder: new files become videos, videos whose file is gone are
     * dropped, and videos deleted on the page lose their file once Undo has run out.
     */
    @Scheduled(fixedDelayString = "${stream.scan-ms:30000}", initialDelayString = "${stream.scan-first-ms:5000}")
    public void scan() {
        sweep();
        Map<String, Long> onDisk = new HashMap<>();
        Instant quiet = Instant.now().minus(SETTLE);
        Set<String> busy = new HashSet<>();
        try (Stream<Path> files = Files.list(videosDir())) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith(".") || !Files.isRegularFile(p) || contentType(name).isEmpty()) continue;
                long size = Files.size(p);
                if (size == 0 || Files.getLastModifiedTime(p).toInstant().isAfter(quiet)) {
                    busy.add(name);
                    continue;
                }
                onDisk.put(name, size);
            }
        } catch (IOException e) {
            // A folder that cannot be listed says nothing about which videos are gone.
            log.warn("the videos folder could not be read: {}", e.getMessage());
            return;
        }
        Set<String> known = new HashSet<>();
        for (Video v : videos.findAll()) {
            known.add(v.getFile());
            if (v.getDeletedAt() != null) continue;
            if (!onDisk.containsKey(v.getFile()) && !busy.contains(v.getFile())) {
                log.info("\"{}\" is no longer in the folder; dropped from the list", v.getFile());
                forget(v);
            } else if (!v.isProbed()) {
                read(v.getId());
            }
        }
        onDisk.forEach((name, size) -> {
            if (!known.contains(name) && register(name, size) != null) log.info("found \"{}\" in the folder", name);
        });
    }

    /** Removes for good what was deleted on the page longer ago than Undo allows. */
    void sweep() {
        for (Video v : videos.findByDeletedAtBefore(Instant.now().minus(UNDO))) {
            try {
                Files.deleteIfExists(videosDir().resolve(v.getFile()));
            } catch (IOException e) {
                log.warn("could not remove \"{}\": {}", v.getFile(), e.getMessage());
                continue;
            }
            forget(v);
        }
    }

    private void forget(Video v) {
        try {
            Files.deleteIfExists(storyboard(v));
        } catch (IOException e) {
            log.warn("could not remove the storyboard of \"{}\"", v.getFile());
        }
        if (v.getPoster() != null) {
            try {
                Files.deleteIfExists(postersDir().resolve(v.getPoster()));
            } catch (IOException e) {
                log.warn("could not remove the poster of \"{}\"", v.getFile());
            }
        }
        videos.delete(v);
    }

    /** Reads a video's length and makes its picture, in the background and once at a time. */
    private void read(long id) {
        if (!reading.add(id)) return;
        reader.execute(() -> {
            try {
                Video v = videos.findById(id).orElse(null);
                if (v == null || v.isProbed()) return;
                Path file = file(v).orElse(null);
                if (file == null) return;
                Prober.Facts facts = prober.probe(file);
                String poster = null;
                if (facts != null && facts.videoCodec() != null) {
                    double at = facts.duration() == null ? 3 : Math.min(facts.duration() * 0.1, 300);
                    String name = UUID.randomUUID() + ".jpg";
                    if (prober.poster(file, at, postersDir().resolve(name))) poster = name;
                }
                Prober.Facts f = facts == null ? new Prober.Facts(null, null, null, null, null) : facts;
                // Only what was read is written, so a title or place changed meanwhile stays as it is.
                if (videos.read(id, f.duration(), f.width(), f.height(), f.videoCodec(), f.audioCodec(), poster) == 0
                        && poster != null) {
                    // Deleted while it was being read.
                    Files.deleteIfExists(postersDir().resolve(poster));
                }
            } catch (Exception e) {
                log.warn("could not read video {}: {}", id, e.toString());
            } finally {
                reading.remove(id);
            }
        });
    }

    /** Waits until every file handed to the reader so far has been read (tests). */
    void settle() throws Exception {
        reader.submit(() -> { }).get();
    }

    public Video rename(Video v, String title) {
        videos.rename(v.getId(), title);
        return videos.findById(v.getId()).orElse(v);
    }

    /** Takes a video off the page; its file stays for a moment, so the delete can be undone. */
    public void delete(Video v) {
        videos.deletedAt(v.getId(), Instant.now());
    }

    /** Brings back a video deleted a moment ago. False when it is gone for good. */
    public boolean restore(long id) {
        Video v = videos.findById(id).orElse(null);
        if (v == null || file(v).isEmpty()) return false;
        if (v.getDeletedAt() != null) videos.deletedAt(id, null);
        return true;
    }

    /**
     * Remembers where a video was left. Within the last stretch (the credits) it counts as finished and
     * starts from the beginning next time; the first seconds are not worth coming back to either.
     */
    public Video left(Video v, double position, Double duration) {
        Double known = v.getDuration();
        if (known == null && duration != null && duration > 0 && !duration.isInfinite() && !duration.isNaN()) {
            // A file ffprobe could not read (or no ffprobe at all): the player knows how long it is.
            videos.lengthFromPlayer(v.getId(), duration);
            known = duration;
        }
        double pos = Double.isFinite(position) ? Math.max(0, position) : 0;
        boolean ended = known != null && pos >= Math.max(known * 0.95, known - 120) && pos > 0;
        if (ended) {
            videos.left(v.getId(), 0, true, Instant.now());
        } else if (pos < 15) {
            // Stopped in the first seconds: nothing to come back to, and what was finished stays finished.
            videos.left(v.getId(), 0, v.isFinished(), Instant.now());
        } else {
            videos.left(v.getId(), known == null ? pos : Math.min(pos, known), false, Instant.now());
        }
        return videos.findById(v.getId()).orElse(v);
    }
}
