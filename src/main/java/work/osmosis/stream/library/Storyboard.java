package work.osmosis.stream.library;

import jakarta.annotation.PreDestroy;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Small pictures through a film, all on one sheet, so the phone can show where a jump on its time bar lands.
 * Up to {@value #MOST} pictures, evenly spread, {@value #COLUMNS} to a row. A sheet is made the first time it is
 * asked for, in the background and one film at a time; it is kept until the film goes.
 */
@Component
public class Storyboard {

    private static final Logger log = LoggerFactory.getLogger(Storyboard.class);

    public static final int COLUMNS = 10;
    public static final int MOST = 100;
    public static final int WIDTH = 240;
    public static final int HEIGHT = 135;
    /** Never closer together than this, so a short clip gets fewer pictures rather than near copies. */
    static final double CLOSEST = 2.0;

    /** A sheet that is ready: its file, how many seconds apart its pictures are and how many there are. */
    public record Board(Path file, double every, int count) {
    }

    /** What there is for a film: a sheet, one on its way, or neither (no picture in the file). */
    public record State(Board board, boolean coming) {
    }

    private final Library library;
    private final Prober prober;
    private final ExecutorService maker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "storyboard-maker");
        t.setDaemon(true);
        return t;
    });
    private final Set<Long> making = ConcurrentHashMap.newKeySet();
    private final Set<Long> failed = ConcurrentHashMap.newKeySet();

    public Storyboard(Library library, Prober prober) {
        this.library = library;
        this.prober = prober;
    }

    @PreDestroy
    void stop() {
        maker.shutdownNow();
    }

    /** Seconds between pictures for a film this long. */
    static double every(double duration) {
        return Math.max(CLOSEST, duration / MOST);
    }

    /** How many pictures a film this long gets. */
    static int count(double duration) {
        return (int) Math.max(1, Math.min(MOST, Math.ceil(duration / every(duration))));
    }

    /** The sheet for a film; asked for and not there yet, it is started. */
    public State get(Video v) {
        Double duration = v.getDuration();
        if (duration == null || duration <= 0 || v.getVideoCodec() == null || library.file(v).isEmpty()) {
            return new State(null, false);
        }
        Path file = library.storyboard(v);
        if (Files.isRegularFile(file)) {
            return new State(new Board(file, every(duration), count(duration)), false);
        }
        if (failed.contains(v.getId())) {
            return new State(null, false);
        }
        long id = v.getId();
        if (making.add(id)) {
            maker.execute(() -> {
                try {
                    make(id);
                } catch (Exception e) {
                    failed.add(id);
                    log.warn("could not make the storyboard of video {}: {}", id, e.toString());
                } finally {
                    making.remove(id);
                }
            });
        }
        return new State(null, true);
    }

    private void make(long id) throws IOException {
        Video v = library.find(id).orElse(null);
        if (v == null || v.getDuration() == null) return;
        Path film = library.file(v).orElse(null);
        if (film == null) return;
        double duration = v.getDuration(), every = every(duration);
        int count = count(duration), rows = (count + COLUMNS - 1) / COLUMNS;
        long began = System.nanoTime();
        Path work = Files.createTempDirectory(library.storyboardsDir(), ".making-" + id + "-");
        try {
            BufferedImage sheet = new BufferedImage(COLUMNS * WIDTH, rows * HEIGHT, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = sheet.createGraphics();
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            BufferedImage last = null;
            int got = 0;
            for (int i = 0; i < count; i++) {
                if (Thread.currentThread().isInterrupted()) return;
                double at = Math.min((i + 0.5) * every, Math.max(0, duration - 1));
                Path still = work.resolve(i + ".jpg");
                BufferedImage picture = prober.still(film, at, WIDTH, HEIGHT, still) ? ImageIO.read(still.toFile()) : null;
                if (picture != null) {
                    got++;
                    last = picture;
                }
                // A moment with no picture of its own shows the one before it.
                BufferedImage show = picture != null ? picture : last;
                if (show != null) {
                    int w = Math.min(WIDTH, show.getWidth()), h = Math.min(HEIGHT, show.getHeight());
                    int x = (i % COLUMNS) * WIDTH + (WIDTH - w) / 2, y = (i / COLUMNS) * HEIGHT + (HEIGHT - h) / 2;
                    g.drawImage(show, x, y, w, h, null);
                }
                Files.deleteIfExists(still);
            }
            g.dispose();
            if (got * 2 < count) {
                failed.add(id);
                log.info("no storyboard for video {}: only {} of {} pictures could be taken", id, got, count);
                return;
            }
            Path part = work.resolve("sheet.jpg");
            writeJpeg(sheet, part);
            if (library.find(id).isEmpty()) return;   // deleted meanwhile
            Files.move(part, library.storyboard(v), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            log.info("storyboard of video {}: {} pictures in {} s", id, count, (System.nanoTime() - began) / 1_000_000_000);
        } finally {
            try (Stream<Path> left = Files.walk(work)) {
                left.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void writeJpeg(BufferedImage image, Path to) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        try (ImageOutputStream out = ImageIO.createImageOutputStream(to.toFile())) {
            writer.setOutput(out);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(0.72f);
            writer.write(null, new IIOImage(image, null, null), p);
        } finally {
            writer.dispose();
        }
    }

    /** For tests: whether a sheet is still being made. */
    boolean busy() {
        return !making.isEmpty();
    }

    Optional<Path> ready(Video v) {
        Path file = library.storyboard(v);
        return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }
}
