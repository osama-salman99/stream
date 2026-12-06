package work.osmosis.stream;

import eu.osmosis.auth.core.PublicEndpoint;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.stream.library.Library;

/**
 * The Android TV app's installer, handed out from the data folder ({@code app/stream-tv.apk}, with its
 * version beside it in {@code app/app.json}). The app is built from the {@code tv/} folder and copied
 * there by {@code tv/publish.sh}; a new one needs no release of this server.
 *
 * <p>The installer is public on purpose: a TV fetches it before anyone is signed in on it, by typing
 * the address into a downloader. It holds nothing private. It is only a window onto this site, and what
 * it shows still asks for a sign-in.
 */
@RestController
public class TvApp {

    /** The installer as it is on disk right now. */
    public record Version(int code, String name, long size) {
        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("name", name);
            m.put("size", size);
            return m;
        }
    }

    private static final Pattern CODE = Pattern.compile("\"versionCode\"\\s*:\\s*(\\d{1,9})");
    private static final Pattern NAME = Pattern.compile("\"versionName\"\\s*:\\s*\"([0-9A-Za-z._-]{1,30})\"");

    private final Library library;

    public TvApp(Library library) {
        this.library = library;
    }

    private Path apk() {
        return library.appDir().resolve("stream-tv.apk");
    }

    /** The installer's version, or nothing while no app has been published. */
    public Optional<Version> current() {
        try {
            Path apk = apk();
            Path json = library.appDir().resolve("app.json");
            if (!Files.isRegularFile(apk) || !Files.isRegularFile(json) || Files.size(json) > 4096) return Optional.empty();
            String text = Files.readString(json, StandardCharsets.UTF_8);
            Matcher code = CODE.matcher(text);
            Matcher name = NAME.matcher(text);
            if (!code.find()) return Optional.empty();
            return Optional.of(new Version(Integer.parseInt(code.group(1)), name.find() ? name.group(1) : code.group(1),
                    Files.size(apk)));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @PublicEndpoint
    @GetMapping("/tv.apk")
    public ResponseEntity<Resource> download() {
        if (current().isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.android.package-archive"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"stream-tv.apk\"")
                // Always the newest: an old installer kept somewhere on the way would undo an update.
                .cacheControl(CacheControl.noStore())
                .body(new FileSystemResource(apk()));
    }
}
