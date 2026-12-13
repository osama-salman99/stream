package work.osmosis.stream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.osmosis.auth.core.SsoCookie;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for the sign-in service's loopback {@code GET /api/me} (copied from auth-core's test sources): it
 * reads the user out of the forwarded {@code osmosis_sso} cookie and answers what the test set up for that
 * user. Unknown users get the real service's 401. Started with a key ({@link #start(String)}) it checks the
 * signature the way the sign-in service does (v1 only on the owner's name "owner", v2 on anyone else), refuses a forged cookie with 401, and
 * answers a real owner's cookie as the owner.
 */
final class FakeAuthServer implements AutoCloseable {

    private record Reply(int status, String body, long delayMillis) {}

    static final String OWNER = "owner";

    private final HttpServer server;
    private final String key;
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    final List<String> cookieHeaders = new CopyOnWriteArrayList<>();

    private FakeAuthServer(String key) throws IOException {
        this.key = key;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/me", this::answer);
        server.start();
    }

    /** Answers by the name in the cookie alone, signature unchecked. */
    static FakeAuthServer start() {
        return start(null);
    }

    /** Checks each cookie's signature with {@code key} first, as the sign-in service does. */
    static FakeAuthServer start(String key) {
        try {
            return new FakeAuthServer(key);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code user} is the owner. */
    FakeAuthServer owner(String user) {
        replies.put(user, new Reply(200, ownerBody(user), 0));
        return this;
    }

    private static String ownerBody(String user) {
        return "{\"user\":\"" + user + "\",\"owner\":true,\"role\":\"osmosis\",\"privileges\":[\"*\"]}";
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/me";
    }

    /** {@code user} is a guest holding exactly {@code privileges}. */
    FakeAuthServer grant(String user, String... privileges) {
        return answerAs(user, user, privileges);
    }

    /** The answer for {@code user}'s cookie names {@code named} instead (a confused or hostile server). */
    FakeAuthServer answerAs(String user, String named, String... privileges) {
        StringBuilder list = new StringBuilder();
        for (String p : privileges) list.append(list.isEmpty() ? "" : ",").append('"').append(p).append('"');
        replies.put(user, new Reply(200, "{\"user\":\"" + named + "\",\"owner\":false,\"role\":\"guest\","
                + "\"privileges\":[" + list + "]}", 0));
        return this;
    }

    /** The sign-in service no longer accepts {@code user}'s cookie (signed out everywhere, or removed). */
    FakeAuthServer unauthorized(String user) {
        replies.put(user, new Reply(401, "{\"user\":null,\"role\":null,\"privileges\":[]}", 0));
        return this;
    }

    FakeAuthServer fail(String user, int status) {
        replies.put(user, new Reply(status, "oops", 0));
        return this;
    }

    FakeAuthServer slow(String user, long delayMillis, String... privileges) {
        grant(user, privileges);
        Reply r = replies.get(user);
        replies.put(user, new Reply(r.status(), r.body(), delayMillis));
        return this;
    }

    FakeAuthServer sendGarbage(String user) {
        replies.put(user, new Reply(200, "<html>not json", 0));
        return this;
    }

    int hits(String user) {
        AtomicInteger n = hits.get(user);
        return n == null ? 0 : n.get();
    }

    private void answer(HttpExchange ex) throws IOException {
        String cookieHeader = ex.getRequestHeaders().getFirst("Cookie");
        cookieHeaders.add(String.valueOf(cookieHeader));
        String user = userIn(cookieHeader);
        hits.computeIfAbsent(String.valueOf(user), u -> new AtomicInteger()).incrementAndGet();
        Reply r = user == null ? null : replies.get(user);
        if (key != null && !signedRight(cookieHeader)) r = null;
        else if (r == null && key != null && OWNER.equals(user)) r = new Reply(200, ownerBody(user), 0);
        if (r == null) r = new Reply(401, "{\"user\":null,\"role\":null,\"privileges\":[]}", 0);
        if (r.delayMillis() > 0) {
            try {
                Thread.sleep(r.delayMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] body = r.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(r.status(), body.length);
            ex.getResponseBody().write(body);
        } catch (IOException gone) {
            // the client gave up waiting (the timeout tests)
        } finally {
            ex.close();
        }
    }

    // The real check: re-mint the cookie from its name and expiry and compare (v1 for the owner, v2 for others).
    private boolean signedRight(String cookieHeader) {
        String value = valueIn(cookieHeader);
        if (value == null) return false;
        String user = userIn(cookieHeader);
        if (user == null) return false;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            int sig = raw.lastIndexOf(':');
            long exp = Long.parseLong(raw.substring(raw.lastIndexOf(':', sig - 1) + 1, sig));
            if (exp <= java.time.Instant.now().getEpochSecond()) return false;
            String expected = OWNER.equals(user) ? TestCookies.v1(key, user, exp) : TestCookies.v2(key, user, exp);
            return expected.equals(value);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String valueIn(String cookieHeader) {
        if (cookieHeader == null) return null;
        for (String part : cookieHeader.split(";")) {
            String p = part.trim();
            if (p.startsWith(SsoCookie.NAME + "=")) return p.substring(SsoCookie.NAME.length() + 1);
        }
        return null;
    }

    private static String userIn(String cookieHeader) {
        if (cookieHeader == null) return null;
        for (String part : cookieHeader.split(";")) {
            String p = part.trim();
            if (!p.startsWith(SsoCookie.NAME + "=")) continue;
            try {
                String raw = new String(Base64.getUrlDecoder().decode(p.substring(SsoCookie.NAME.length() + 1)),
                        StandardCharsets.UTF_8);
                int sig = raw.lastIndexOf(':');
                int exp = raw.lastIndexOf(':', sig - 1);
                return exp > 0 ? raw.substring(0, exp) : null;
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
