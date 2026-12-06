package work.osmosis.stream;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Login cookies minted here (copied from auth-core's test sources), from the contract's own recipe, not
 * by the library under test: a test that minted with auth-core's {@code SsoCookie} could not notice the
 * library getting the recipe wrong.
 * v1 (owner): {@code sig = HMAC(key, "user:exp")}. v2 (everyone else):
 * {@code sig = HMAC(HMAC(key, "osmosis-sso-users-v2"), "user:exp")}. Either way the cookie is
 * {@code base64url_padded("user:exp:sig")} with the signature in lower-case hex.
 */
final class TestCookies {

    private TestCookies() {}

    static String v1(String key, String user, long exp) {
        return encode(user, exp, hmac(key.getBytes(StandardCharsets.UTF_8), user + ":" + exp));
    }

    static String v2(String key, String user, long exp) {
        byte[] k2 = hmac(key.getBytes(StandardCharsets.UTF_8), "osmosis-sso-users-v2");
        return encode(user, exp, hmac(k2, user + ":" + exp));
    }

    static long inAnHour() {
        return Instant.now().getEpochSecond() + 3600;
    }

    static byte[] hmac(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String encode(String user, long exp, byte[] sig) {
        String raw = user + ":" + exp + ":" + HexFormat.of().formatHex(sig);
        return Base64.getUrlEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
}
