package work.osmosis.stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** The page loads its font from here, never from Google, and the font file may be kept for a year. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-fonts"
})
@AutoConfigureMockMvc
class FontsTest {

    static final String KEY = "fonts-test-signing-key-0123456789";

    /** The sign-in service, which answers this test's owner cookie as the owner. */
    static final FakeAuthServer AUTH = FakeAuthServer.start(KEY);

    @DynamicPropertySource
    static void lookup(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", AUTH::url);
    }

    private static final Cookie OWNER = new Cookie(SsoCookie.NAME,
            SsoCookie.mint(KEY, "owner", System.currentTimeMillis() / 1000 + 3600));

    @Autowired
    MockMvc mvc;

    @Test
    void thePageAsksNoOneElseForItsFont() throws Exception {
        mvc.perform(get("/index.html").cookie(OWNER).accept(MediaType.TEXT_HTML)).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("fonts.googleapis.com"))))
                .andExpect(content().string(containsString("/fonts/manrope-v23-latin.woff2")));
    }

    /** Fetched signed in, and kept by the phone for a year. */
    @Test
    void theFontIsKeptForAYear() throws Exception {
        mvc.perform(get("/fonts/manrope-v23-latin.woff2").cookie(OWNER))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("immutable")));
    }
}
