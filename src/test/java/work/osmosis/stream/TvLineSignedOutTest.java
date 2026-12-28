package work.osmosis.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import eu.osmosis.auth.core.LookupWithClock;
import eu.osmosis.auth.core.PrivilegeLookup;
import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The TV's open line hears every press of the phone's remote, so it must not outlive the sign-in that opened it:
 * once the sign-in service refuses that cookie (signed out, or cut off by "sign out other devices"), the line ends.
 * The wall remembers an answer for 15 seconds, so the end comes within that plus one recheck.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-tv-line",
        "stream.scan-first-ms=3600000",
        // Asked about again every second; the wall's own 15 seconds are skipped by moving its clock on.
        "stream.tv.recheck-seconds=1"
})
@AutoConfigureMockMvc
class TvLineSignedOutTest {

    static final String KEY = "tv-line-test-key";
    static final FakeAuthServer AUTH = FakeAuthServer.start(KEY);

    static final LookupWithClock CLOCK = new LookupWithClock();
    @TestBean(name = "osmosisPrivilegeLookup")
    PrivilegeLookup lookup;

    static PrivilegeLookup lookup() {
        return CLOCK.lookup(AUTH.url());
    }

    @AfterAll
    static void stop() {
        AUTH.close();
    }

    @Autowired
    MockMvc mvc;

    private MvcResult listen(String key, Cookie cookie) throws Exception {
        return mvc.perform(get("/api/tv/listen").param("tv", key).header("User-Agent", "StreamTV/1 test").cookie(cookie))
                .andExpect(request().asyncStarted()).andReturn();
    }

    private static boolean ended(MvcResult line, long waitMs) {
        try {
            line.getAsyncResult(waitMs);
            return true;
        } catch (IllegalStateException stillOpen) {
            return false;
        }
    }

    @Test
    void theTvsLineEndsOnceItsSignInIsSignedOut() throws Exception {
        AUTH.grant("tv-out", "stream:view", "stream:watch");
        AUTH.grant("tv-stays", "stream:view", "stream:watch");
        MvcResult line = listen("tvsignedout1", new Cookie(SsoCookie.NAME, TestCookies.v2(KEY, "tv-out", TestCookies.inAnHour())));
        MvcResult other = listen("tvstayson001", new Cookie(SsoCookie.NAME, TestCookies.v2(KEY, "tv-stays", TestCookies.inAnHour())));
        assertThat(line.getResponse().getContentAsString()).contains("event:hello");

        AUTH.unauthorized("tv-out");
        CLOCK.forgetAnswers();

        assertThat(ended(line, 25_000)).as("the line of the signed-out TV has ended within the recheck time").isTrue();
        assertThat(ended(other, 1_500)).as("the line of a TV that is still signed in").isFalse();
    }

    @Test
    void theOwnersLineEndsToo() throws Exception {
        // Only the TV app opens a line, but the owner's sign-in may: it is asked about like any other.
        MvcResult line = listen("ownerline001", new Cookie(SsoCookie.NAME, TestCookies.v1(KEY, "owner", TestCookies.inAnHour())));
        AUTH.unauthorized("owner");
        CLOCK.forgetAnswers();
        try {
            assertThat(ended(line, 25_000)).as("the owner's line has ended once the sign-in is refused").isTrue();
        } finally {
            AUTH.owner("owner");
        }
    }
}
