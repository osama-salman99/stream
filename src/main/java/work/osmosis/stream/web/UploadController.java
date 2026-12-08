package work.osmosis.stream.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.stream.library.Library;
import work.osmosis.stream.library.Video;

/**
 * Takes a video from the page, in slices.
 *
 * <p>Cloudflare, which every request passes, refuses any request over 100 MB, and a film is far larger.
 * So the page cuts the file up and sends the slices one after another; each is added to a part file,
 * and the last one moves the whole video into the library. A slice must start exactly where the part
 * file ends. If it does not (a slice that broke off half-way, a retry after the answer was lost), the
 * answer is 409 with how much is held, and the page carries on from there: a dropped connection never
 * means starting a film again.
 */
@RestController
public class UploadController {

    private static final Logger log = LoggerFactory.getLogger(UploadController.class);

    /** An upload id is the page's own random hex, so it can never name a path. */
    private static final Pattern UPLOAD_ID = Pattern.compile("[0-9a-f]{16,64}");

    /** The most one slice may hold; the page sends 16 MB. */
    static final long MAX_SLICE = 32L * 1024 * 1024;

    private final Library library;
    /**
     * One lock per group of uploads, kept for the app's life: a lock taken out of a map once its piece is
     * written let a late piece of the same upload in beside one that was still being written.
     */
    private final Object[] locks = new Object[64];

    public UploadController(Library library) {
        this.library = library;
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
    }

    @RequiresPrivilege("stream:edit")
    // Raw bytes only: a form-typed body would be parsed (and used up) before this method reads it.
    @PutMapping(value = "/api/upload/{id}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<?> slice(@PathVariable String id, @RequestParam long offset, @RequestParam long size,
            // URI-encoded, in a header rather than the address, so it stays out of access logs.
            @RequestHeader("X-File-Name") String encodedName, HttpServletRequest request) throws IOException {
        if (!UPLOAD_ID.matcher(id).matches() || offset < 0 || size <= 0 || offset > size) {
            return ResponseEntity.badRequest().body(Map.of("error", "bad upload"));
        }
        String name = decode(encodedName);
        if (Library.contentType(name).isEmpty()) {
            return ResponseEntity.status(415).body(Map.of("error", "That file is not a video."));
        }
        synchronized (locks[Math.floorMod(id.hashCode(), locks.length)]) {
            return receive(id, offset, size, name, request);
        }
    }

    private ResponseEntity<?> receive(String id, long offset, long size, String name, HttpServletRequest request)
            throws IOException {
        Path part = library.partsDir().resolve(id + ".part");
        long held = Files.exists(part) ? Files.size(part) : 0;
        if (offset == 0 && held == 0) sweepStaleParts();
        if (offset != held) {
            return ResponseEntity.status(409).body(Map.of("received", held));
        }
        // Refused before the first byte is kept, not when the disk is full: other apps live on it too.
        if (size - held > library.room()) {
            Files.deleteIfExists(part);
            return ResponseEntity.status(507).body(Map.of("error", "Not enough room on the server.", "room", library.room()));
        }
        long room = Math.min(MAX_SLICE, size - held);
        try (var in = request.getInputStream();
                var out = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            byte[] buf = new byte[64 * 1024];
            long got = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                got += n;
                if (got > room) {
                    out.close();
                    Files.deleteIfExists(part);
                    return ResponseEntity.badRequest().body(Map.of("error", "slice longer than the file"));
                }
                out.write(buf, 0, n);
            }
        }
        held = Files.size(part);
        if (held < size) return ResponseEntity.ok(Map.of("received", held));

        Video v = library.take(part, name);
        log.info("stored \"{}\" ({} bytes)", v.getFile(), size);
        return ResponseEntity.ok(Map.of("done", true, "id", v.getId(), "title", v.getTitle()));
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    /** A part left behind by an upload nobody finished goes after a day. */
    private void sweepStaleParts() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(1));
        try (var list = Files.list(library.partsDir())) {
            list.filter(p -> p.getFileName().toString().endsWith(".part")).forEach(p -> {
                try {
                    if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("could not sweep {}", p.getFileName(), e);
                }
            });
        } catch (IOException e) {
            log.warn("could not sweep upload parts", e);
        }
    }
}
