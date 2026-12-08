package work.osmosis.stream.web;

import eu.osmosis.auth.core.Privileges;
import eu.osmosis.auth.core.RequiresPrivilege;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.stream.TvApp;
import work.osmosis.stream.library.Library;
import work.osmosis.stream.library.Storyboard;
import work.osmosis.stream.library.Video;

/**
 * What the page asks for: the library, a video's bytes and picture, and the few changes there are.
 * Looking and playing need {@code stream:view}; remembering where a video was left needs
 * {@code stream:watch}; adding, renaming and deleting need {@code stream:edit}.
 */
@RestController
public class ApiController {

    private final Library library;
    private final TvApp tvApp;
    private final Storyboard storyboard;

    public ApiController(Library library, TvApp tvApp, Storyboard storyboard) {
        this.library = library;
        this.tvApp = tvApp;
        this.storyboard = storyboard;
    }

    /** Everything the page shows, in one answer. */
    @RequiresPrivilege("stream:view")
    @GetMapping("/api/library")
    public Map<String, Object> library() {
        List<Map<String, Object>> videos = new ArrayList<>();
        for (Video v : library.list()) videos.add(json(v));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("videos", videos);
        // What this person may do, so the page only offers what will work.
        out.put("canEdit", Privileges.has("stream:edit"));
        out.put("canWatch", Privileges.has("stream:watch"));
        out.put("room", library.room());
        out.put("tvApp", tvApp.current().map(TvApp.Version::json).orElse(null));
        return out;
    }

    private Map<String, Object> json(Video v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("title", v.getTitle());
        m.put("size", v.getSize());
        m.put("duration", v.getDuration());
        m.put("width", v.getWidth());
        m.put("height", v.getHeight());
        m.put("video", v.getVideoCodec());
        m.put("audio", v.getAudioCodec());
        m.put("type", Library.contentType(v.getFile()).orElse("application/octet-stream"));
        // The poster's own name is in its address, so a picture never changes under an address the phone kept.
        m.put("poster", v.getPoster() == null ? null
                : "/api/videos/" + v.getId() + "/poster?v=" + v.getPoster().substring(0, 8));
        m.put("ready", v.isProbed());
        m.put("position", v.getPosition());
        m.put("finished", v.isFinished());
        m.put("watchedAt", v.getWatchedAt() == null ? null : v.getWatchedAt().toEpochMilli());
        m.put("addedAt", v.getAddedAt().toEpochMilli());
        return m;
    }

    private Video video(long id) {
        return library.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "That video is gone."));
    }

    /**
     * The video itself. A player asks for the part it needs ({@code Range}), and Spring answers with just
     * that part, so jumping to the middle of a film does not send the first half.
     */
    @RequiresPrivilege("stream:view")
    @GetMapping("/api/videos/{id}/file")
    public ResponseEntity<Resource> file(@PathVariable long id) {
        Video v = video(id);
        Path file = library.file(v).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "That video is gone."));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(Library.contentType(v.getFile()).orElse("application/octet-stream")))
                // Never kept by Cloudflare or anyone between: it sits behind the sign-in.
                .cacheControl(CacheControl.noStore())
                .body(new FileSystemResource(file));
    }

    @RequiresPrivilege("stream:view")
    @GetMapping("/api/videos/{id}/poster")
    public ResponseEntity<Resource> poster(@PathVariable long id) {
        Path file = library.poster(video(id)).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable())
                .body(new FileSystemResource(file));
    }

    /**
     * Small pictures through the film on one sheet, for the preview above the phone's time bar. While the
     * sheet is being made the answer is 202 with nothing in it (ask again shortly); a film that has no
     * pictures to give answers 404. The sheet's layout comes in headers: seconds apart, how many, columns.
     */
    @RequiresPrivilege("stream:view")
    @GetMapping("/api/videos/{id}/storyboard")
    public ResponseEntity<Resource> storyboard(@PathVariable long id) {
        Storyboard.State s = storyboard.get(video(id));
        if (s.board() == null) {
            if (!s.coming()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate())
                .header("X-Every", String.format(Locale.ROOT, "%.3f", s.board().every()))
                .header("X-Count", String.valueOf(s.board().count()))
                .header("X-Columns", String.valueOf(Storyboard.COLUMNS))
                .header("X-Tile", Storyboard.WIDTH + "x" + Storyboard.HEIGHT)
                .body(new FileSystemResource(s.board().file()));
    }

    /** Where the video was left, sent by whatever is playing it. */
    public record Left(Double position, Double duration) {
    }

    @RequiresPrivilege("stream:watch")
    @PutMapping("/api/videos/{id}/position")
    public Map<String, Object> left(@PathVariable long id, @RequestBody Left body) {
        if (body == null || body.position() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No position.");
        return json(library.left(video(id), body.position(), body.duration()));
    }

    public record Rename(String title) {
    }

    @RequiresPrivilege("stream:edit")
    @PatchMapping("/api/videos/{id}")
    public Map<String, Object> rename(@PathVariable long id, @RequestBody Rename body) {
        String title = body == null || body.title() == null ? "" : body.title().replaceAll("\\s+", " ").trim();
        if (title.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give it a name.");
        if (title.length() > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That name is too long.");
        return json(library.rename(video(id), title));
    }

    /** Takes the video off the page. The file goes a moment later, unless Undo brings it back first. */
    @RequiresPrivilege("stream:edit")
    @DeleteMapping("/api/videos/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        library.find(id).ifPresent(library::delete);
        return ResponseEntity.noContent().build();
    }

    @RequiresPrivilege("stream:edit")
    @PostMapping("/api/videos/{id}/restore")
    public ResponseEntity<Void> restore(@PathVariable long id) {
        if (!library.restore(id)) throw new ResponseStatusException(HttpStatus.GONE, "Too late to undo.");
        return ResponseEntity.noContent().build();
    }

    /** The token every change must carry, for the page to send back in a header. */
    @RequiresPrivilege("stream:*")
    @GetMapping("/api/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }
}
