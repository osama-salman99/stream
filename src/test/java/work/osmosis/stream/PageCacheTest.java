package work.osmosis.stream;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The page may be kept in the browser's back/forward cache (no-cache: still checked with the server),
 * so coming back to the app shows the page where it was left. Its stylesheets and script are kept by the phone only when asked
 * for with the release in the address; without it they keep no-store, as does the API.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-page-cache"
})
@AutoConfigureMockMvc
class PageCacheTest {

    static final String KEY = "cache-test-key";

    /** The sign-in service, which answers this test's owner cookie as the owner. */
    static final FakeAuthServer AUTH = FakeAuthServer.start(KEY);

    @DynamicPropertySource
    static void lookup(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", AUTH::url);
    }

    @Autowired private MockMvc mvc;

    @Test
    void thePageMayBeRestoredItsReleasedFilesKeptAndTheApiNeverStored() throws Exception {
        Cookie owner = new Cookie(SsoCookie.NAME, SsoCookie.mint(KEY, "owner", System.currentTimeMillis() / 1000 + 3600));
        for (String page : new String[] {"/", "/index.html"}) {
            mvc.perform(get(page).cookie(owner).accept(MediaType.TEXT_HTML, MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "private, no-cache"));
        }
        // With the release in the address, the page's stylesheets are kept by the phone (never by Cloudflare).
        for (String file : new String[] {"/app.css?v=v9", "/app.js?v=v9", "/brand.css?v=v9", "/favicon.svg?v=v9"}) {
            mvc.perform(get(file).cookie(owner).accept(MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "private, max-age=31536000, immutable"));
        }
        // The page asks for them that way.
        mvc.perform(get("/index.html").cookie(owner).accept(MediaType.TEXT_HTML))
                .andExpect(content().string(Matchers.containsString("/app.css?v=")))
                .andExpect(content().string(Matchers.containsString("/app.js?v=")))
                .andExpect(content().string(Matchers.containsString("/brand.css?v=")))
                .andExpect(content().string(Matchers.containsString("/favicon.svg?v=")));
        // The header logo, a stencil of the favicon, asks for the same kept copy, so the page fetches it once.
        mvc.perform(get("/app.css").cookie(owner).accept(MediaType.ALL))
                .andExpect(content().string(Matchers.containsString("url(/favicon.svg?v=")))
                .andExpect(content().string(Matchers.not(Matchers.containsString("@OSMOSIS_VERSION@"))));
        for (String kept : new String[] {"/app.css", "/app.js", "/brand.css", "/app.css?v=", "/favicon.svg", "/api/library", "/api/library?v=v9"}) {
            mvc.perform(get(kept).cookie(owner).accept(MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));
        }
    }

    /** The sign-in's redirect is for a signed-out visitor: never kept by anyone, or a phone could open it again. */
    @Test
    void theSignInRedirectIsNeverStored() throws Exception {
        for (String page : new String[] {"/", "/index.html"}) {
            mvc.perform(get(page).accept(MediaType.TEXT_HTML, MediaType.ALL))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));
        }
    }
}
