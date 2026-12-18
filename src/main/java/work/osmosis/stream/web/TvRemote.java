package work.osmosis.stream.web;

import eu.osmosis.auth.core.AccessRecheck;
import eu.osmosis.auth.core.RequiresPrivilege;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import work.osmosis.stream.library.Library;

/**
 * The phone as the TV's remote. The TV app keeps a line open to the server ({@code /api/tv/listen}) and says what
 * it is playing ({@code /api/tv/state}); the owner's phone reads that ({@code GET /api/tv}) and sends a film to
 * play, a pause, a skip or a stop ({@code /api/tv/command}), which goes down the TV's open line.
 *
 * <p>The TV's own account may only listen and say what it plays ({@code stream:watch}); sending the TV anything
 * needs {@code stream:edit}. An open line is asked about again every few seconds and ends once the sign-in that
 * opened it is signed out or may no longer watch; the TV app reconnects by itself and then meets the login. Nothing here is kept on disk: a new release forgets it all and the TV, which reconnects
 * by itself, says again what it plays.
 */
@RestController
public class TvRemote {

    /** More TVs than one home has; past it the one quiet longest makes way. */
    static final int MAX_TVS = 4;
    /** Often enough that a TV that went away is noticed in seconds, and Cloudflare never closes the line (100 s). */
    private static final long HEARTBEAT_SECONDS = 10;
    /** A line is closed after this long; the TV opens a new one at once, so its access is asked about again. */
    private static final long LINE_MILLIS = 30 * 60 * 1000L;
    private static final Pattern KEY = Pattern.compile("[a-z0-9]{8,40}");
    private static final Set<String> ACTIONS = Set.of("play", "pause", "resume", "toggle", "back", "forward", "seek", "stop");

    private final Library library;
    private final Clock clock;
    private final Map<String, Tv> tvs = new ConcurrentHashMap<>();
    private volatile Playing playing;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tv-remote");
        t.setDaemon(true);
        return t;
    });

    /** Its own thread, so asking the sign-in service about a TV never holds up the beats. */
    private final ScheduledExecutorService rechecker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tv-remote-recheck");
        t.setDaemon(true);
        return t;
    });
    private final AccessRecheck recheck;

    /** One TV app on screen: its open line, the app's version, and the sign-in that opened the line. */
    private record Tv(String key, SseEmitter line, int version, long since, Authentication who) {
    }

    /** What the TV said it plays, and when it said so. */
    private record Playing(String tv, long id, double position, double duration, boolean playing, long at) {
    }

    /** The account the TV signs in as, shown on the phone's "set up the TV" steps (stream.tv-account). */
    @org.springframework.beans.factory.annotation.Value("${stream.tv-account:tv}")
    String account = "tv";

    @Autowired
    public TvRemote(Library library, AccessRecheck recheck,
                    @org.springframework.beans.factory.annotation.Value("${stream.tv.recheck-seconds:15}") long recheckSeconds) {
        this(library, Clock.systemUTC(), recheck, recheckSeconds);
    }

    TvRemote(Library library, Clock clock, AccessRecheck recheck, long recheckSeconds) {
        this.library = library;
        this.clock = clock;
        this.recheck = recheck;
        timer.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        long every = Math.max(1, recheckSeconds);
        rechecker.scheduleWithFixedDelay(this::recheck, every, every, TimeUnit.SECONDS);
    }

    // ── The TV ──

    /** The TV app's open line: it hears every command sent while it is on screen. Only the TV app opens one. */
    @RequiresPrivilege("stream:watch")
    @GetMapping(path = "/api/tv/listen", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter listen(@RequestParam("tv") String key, @RequestParam(name = "v", defaultValue = "0") int version,
                             HttpServletRequest request) {
        String agent = request.getHeader("User-Agent");
        if (agent == null || !agent.contains("StreamTV/")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only the TV app listens.");
        }
        if (!KEY.matcher(key).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad TV key.");
        }
        SseEmitter line = new SseEmitter(LINE_MILLIS);
        Tv tv = new Tv(key, line, Math.max(0, version), clock.millis(),
                SecurityContextHolder.getContext().getAuthentication());
        Tv before = tvs.put(key, tv);
        if (before != null) {
            before.line().complete();
        }
        while (tvs.size() > MAX_TVS) {
            tvs.values().stream().min(Comparator.comparingLong(Tv::since)).ifPresent(this::drop);
        }
        Runnable gone = () -> tvs.remove(key, tv);
        line.onCompletion(gone);
        line.onTimeout(gone);
        line.onError(e -> gone.run());
        try {
            line.send(SseEmitter.event().name("hello").data("{}", MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            drop(tv);
        }
        return line;
    }

    /** What the TV says it plays. {@code id} null: nothing. {@code gone}: the app left the screen. */
    public record State(String tv, Long id, Double position, Double duration, Boolean playing, Boolean gone) {
    }

    @RequiresPrivilege("stream:watch")
    @PostMapping("/api/tv/state")
    public ResponseEntity<Void> state(@RequestBody State s) {
        if (s == null || s.tv() == null || !KEY.matcher(s.tv()).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad TV key.");
        }
        if (Boolean.TRUE.equals(s.gone())) {
            Tv tv = tvs.get(s.tv());
            if (tv != null) {
                drop(tv);
            }
            Playing p = playing;
            if (p != null && p.tv().equals(s.tv())) {
                playing = null;
            }
            return ResponseEntity.noContent().build();
        }
        if (s.id() == null) {
            Playing p = playing;
            if (p == null || p.tv().equals(s.tv())) {
                playing = null;
            }
        } else {
            double position = s.position() == null || !(s.position() >= 0) ? 0 : s.position();
            double duration = s.duration() == null || !(s.duration() > 0) ? 0 : s.duration();
            playing = new Playing(s.tv(), s.id(), position, duration, Boolean.TRUE.equals(s.playing()), clock.millis());
        }
        return ResponseEntity.noContent().build();
    }

    // ── The phone ──

    /** Whether a TV is on, and what it plays: where the film stands is worked out up to this moment. */
    @RequiresPrivilege("stream:edit")
    @GetMapping("/api/tv")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        Tv tv = newest();
        out.put("online", tv != null);
        out.put("account", account);
        out.put("version", tv == null ? null : tv.version());
        Playing p = playing;
        if (tv == null || p == null || !tvs.containsKey(p.tv())) {
            out.put("playing", null);
            return out;
        }
        double at = p.position();
        if (p.playing()) {
            at += (clock.millis() - p.at()) / 1000.0;
            if (p.duration() > 0) {
                at = Math.min(at, p.duration());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("position", Math.round(at * 10) / 10.0);
        m.put("duration", p.duration());
        m.put("playing", p.playing());
        out.put("playing", m);
        return out;
    }

    /** One press on the phone's remote. */
    public record Command(String action, Long id, Double to) {
    }

    @RequiresPrivilege("stream:edit")
    @PostMapping("/api/tv/command")
    public Map<String, Object> command(@RequestBody Command c) {
        if (c == null || c.action() == null || !ACTIONS.contains(c.action())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown action.");
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("action", c.action());
        if ("play".equals(c.action())) {
            if (c.id() == null || library.find(c.id()).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "That video is gone.");
            }
            event.put("id", c.id());
        }
        if ("seek".equals(c.action())) {
            if (c.to() == null || !(c.to() >= 0) || c.to().isInfinite()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Seek where?");
            }
            event.put("to", c.to());
        }
        int heard = 0;
        for (Tv tv : new ArrayList<>(tvs.values())) {
            try {
                tv.line().send(SseEmitter.event().name("command").data(event, MediaType.APPLICATION_JSON));
                heard++;
            } catch (IOException | RuntimeException e) {
                drop(tv);
            }
        }
        if (heard == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The TV app isn't open.");
        }
        return status();
    }

    // ── Keeping the lines alive ──

    private Tv newest() {
        return tvs.values().stream().max(Comparator.comparingLong(Tv::since)).orElse(null);
    }

    private void drop(Tv tv) {
        tvs.remove(tv.key(), tv);
        try {
            tv.line().complete();
        } catch (RuntimeException ignored) {
            // already closed
        }
    }

    /** A TV that went away without a word (switched off at the wall) is found by the next beat failing. */
    void heartbeat() {
        for (Tv tv : List.copyOf(tvs.values())) {
            try {
                tv.line().send(SseEmitter.event().comment("beat"));
            } catch (IOException | RuntimeException e) {
                // Any failure drops that line only: an exception let out here would stop the beats for good.
                drop(tv);
            }
        }
    }

    /**
     * Ends every line whose sign-in has been signed out, or may no longer watch. A question that fails counts as
     * no: the TV app reconnects by itself and is asked afresh.
     */
    void recheck() {
        for (Tv tv : List.copyOf(tvs.values())) {
            boolean still;
            try {
                still = tv.who() != null && recheck.stillHas(tv.who(), "stream:watch");
            } catch (RuntimeException e) {
                still = false;
            }
            if (!still) {
                drop(tv);
            }
        }
    }

    /** How many TVs are listening (for the tests). */
    int listening() {
        return tvs.size();
    }

    /**
     * A new release is on its way in: the TVs' lines are closed first, so the web server's graceful stop does not
     * wait 30 s on them while the phone already talks to the new copy (the TVs reconnect to it at once).
     */
    @EventListener(ContextClosedEvent.class)
    void closing() {
        close();
    }

    @PreDestroy
    void close() {
        timer.shutdownNow();
        rechecker.shutdownNow();
        for (Tv tv : List.copyOf(tvs.values())) {
            drop(tv);
        }
    }
}
