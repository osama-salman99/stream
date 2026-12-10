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
 * reads the user out of the forwarded {@code osmosis_sso} cookie (without checking it; the library has
 * already done that) and answers what the test set up for that user. Unknown users get the real
 * service's 401.
 */
final class FakeAuthServer implements AutoCloseable {

    private record Reply(int status, String body, long delayMillis) {}

    private final HttpServer server;
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    final List<String> cookieHeaders = new CopyOnWriteArrayList<>();

    private FakeAuthServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/me", this::answer);
        server.start();
    }

    static FakeAuthServer start() {
        try {
            return new FakeAuthServer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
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

    /** the sign-in service no longer accepts {@code user}'s cookie (signed out everywhere, or removed). */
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
