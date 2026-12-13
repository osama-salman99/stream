package work.osmosis.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import work.osmosis.stream.library.Library;
import work.osmosis.stream.library.Video;

/**
 * Who gets in: the owner everywhere; a guest of another app nowhere (the "no access" page, never the
 * login); the TV's own account (it holds stream:view and stream:watch) watches and has its place
 * remembered but adds, renames and deletes nothing; and the icons and the TV app's installer stay
 * public. Each test uses its own guest name, because the wall remembers the sign-in service's answer for 15 seconds.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-access",
        "stream.scan-first-ms=3600000"
})
@AutoConfigureMockMvc
class AccessTest {

    static final String KEY = "access-test-key";
    static final FakeAuthServer AUTH = FakeAuthServer.start(KEY);

    @DynamicPropertySource
    static void lookup(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", AUTH::url);
    }

    @AfterAll
    static void stop() {
        AUTH.close();
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    Library library;

    static final String[] PUBLIC_FILES = {"/favicon.svg", "/favicon.png", "/apple-touch-icon.png", "/manifest.json",
            "/icon-192.png", "/icon-512.png", "/icon-maskable-512.png", "/startup-dark.png",
            "/app.css", "/app.js", "/brand.css", "/version"};

    private static Cookie owner() {
        return new Cookie(SsoCookie.NAME, TestCookies.v1(KEY, "owner", TestCookies.inAnHour()));
    }

    private static Cookie guest(String user) {
        return new Cookie(SsoCookie.NAME, TestCookies.v2(KEY, user, TestCookies.inAnHour()));
    }

    private static MockHttpServletRequestBuilder page(String path, Cookie c) {
        return get(path).cookie(c).accept(MediaType.TEXT_HTML, MediaType.ALL);
    }

    private static MockHttpServletRequestBuilder api(MockHttpServletRequestBuilder b, Cookie c) {
        return b.cookie(c).accept(MediaType.APPLICATION_JSON);
    }

    private static MockHttpServletRequestBuilder change(MockHttpServletRequestBuilder b, Cookie c, String body) {
        return b.cookie(c).with(csrf()).accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder slice(String id, Cookie c, byte[] bytes) {
        return put("/api/upload/" + id + "?offset=0&size=" + bytes.length).cookie(c).with(csrf())
                .accept(MediaType.APPLICATION_JSON).contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-File-Name", "Sneaked%20in.mp4").content(bytes);
    }

    /** A video in the library, so there is something to watch and something to protect. */
    private Video aVideo(String name) throws Exception {
        Path tmp = Files.createTempFile("access", ".bin");
        Files.write(tmp, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        return library.take(tmp, name);
    }

    private String state() throws Exception {
        return mvc.perform(api(get("/api/library"), owner())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()
                // Room on the disk moves by itself while the tests write files, and the background reader marks
                // a file as read whenever it gets to it: neither is a change someone made.
                .replaceAll("\"room\":\\d+", "\"room\":0")
                .replaceAll("\"ready\":(true|false)", "\"ready\":0");
    }

    @Test
    void theOwnerGetsEverythingOnceTheSignInServiceSaysSo() throws Exception {
        Video v = aVideo("Owner film.mp4");
        mvc.perform(page("/", owner())).andExpect(status().isOk());
        mvc.perform(page("/index.html", owner())).andExpect(status().isOk())
                .andExpect(content().string(containsString("<title>Stream</title>")));
        for (String path : new String[] {"/api/library", "/api/csrf", "/api/videos/" + v.getId() + "/file"}) {
            mvc.perform(get(path).cookie(owner())).andExpect(status().isOk());
        }
        mvc.perform(api(get("/api/library"), owner()))
                .andExpect(jsonPath("$.canEdit").value(true)).andExpect(jsonPath("$.canWatch").value(true));
        mvc.perform(change(put("/api/videos/" + v.getId() + "/position"), owner(), "{\"position\":40,\"duration\":900}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.position").value(40.0));
        mvc.perform(change(patch("/api/videos/" + v.getId()), owner(), "{\"title\":\"Mine\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("Mine"));
        assertThat(AUTH.hits("owner")).isPositive();
    }

    /** The app holds no key: a cookie made up with the owner's name is the sign-in service's to refuse. */
    @Test
    void aMadeUpOwnerCookieIsSentToTheLogin() throws Exception {
        Video v = aVideo("Not yours.mp4");
        Cookie forged = new Cookie(SsoCookie.NAME, TestCookies.v1("not-the-key", "owner", TestCookies.inAnHour()));
        for (String path : new String[] {"/", "/api/library", "/api/videos/" + v.getId() + "/file"}) {
            mvc.perform(get(path).cookie(forged))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Location", startsWith("https://auth.example.test/?next=")));
        }
        mvc.perform(change(patch("/api/videos/" + v.getId()), forged, "{\"title\":\"Taken\"}"))
                .andExpect(status().is3xxRedirection());
        assertThat(library.find(v.getId()).orElseThrow().getTitle()).isNotEqualTo("Taken");
    }

    @Test
    void aGuestOfAnotherAppSeesTheNoAccessPageNeverTheLogin() throws Exception {
        AUTH.grant("notes-guest", "notes:edit");
        Video v = aVideo("Not for guests.mp4");
        String before = state();
        String html = mvc.perform(page("/", guest("notes-guest")))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<h1>Stream</h1>", "Ask the owner for access.",
                "https://auth.example.test/logout?next=", "Sign out");

        for (RequestBuilder r : new RequestBuilder[] {
                api(get("/api/library"), guest("notes-guest")),
                api(get("/api/csrf"), guest("notes-guest")),
                api(get("/api/videos/" + v.getId() + "/file"), guest("notes-guest")),
                api(get("/api/videos/" + v.getId() + "/poster"), guest("notes-guest")),
                api(get("/api/videos/" + v.getId() + "/storyboard"), guest("notes-guest")),
                api(get("/osmosis/me"), guest("notes-guest")),
                change(put("/api/videos/" + v.getId() + "/position"), guest("notes-guest"), "{\"position\":40}"),
                change(delete("/api/videos/" + v.getId()), guest("notes-guest"), "")}) {
            mvc.perform(r)
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist("Location"))
                    .andExpect(content().json("{\"error\":\"no access\"}", JsonCompareMode.STRICT));
        }
        // Their phone still gets the icons the home-screen app shows.
        mvc.perform(get("/manifest.json").cookie(guest("notes-guest"))).andExpect(status().isOk());
        assertThat(state()).isEqualTo(before);
    }

    /** The account the TV signs in with: it watches, and that is all. */
    @Test
    void theTvAccountWatchesAndChangesNothing() throws Exception {
        AUTH.grant("living-room-tv", "stream:view", "stream:watch");
        Video v = aVideo("Film night.mp4");
        String file = "/api/videos/" + v.getId() + "/file";

        mvc.perform(page("/", guest("living-room-tv"))).andExpect(status().isOk());
        for (String path : new String[] {"/api/library", "/api/csrf", file}) {
            mvc.perform(get(path).cookie(guest("living-room-tv"))).andExpect(status().isOk());
        }
        mvc.perform(api(get("/api/library"), guest("living-room-tv")))
                .andExpect(jsonPath("$.canEdit").value(false)).andExpect(jsonPath("$.canWatch").value(true));
        mvc.perform(api(get("/osmosis/me"), guest("living-room-tv")))
                .andExpect(status().isOk())
                .andExpect(content().json(
                        "{\"user\":\"living-room-tv\",\"owner\":false,\"privileges\":[\"stream:view\",\"stream:watch\"]}",
                        JsonCompareMode.STRICT));
        // Where it stopped is remembered: that is part of watching.
        mvc.perform(change(put("/api/videos/" + v.getId() + "/position"), guest("living-room-tv"),
                "{\"position\":120,\"duration\":3000}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.position").value(120.0));

        String before = state();
        for (RequestBuilder r : new RequestBuilder[] {
                change(patch("/api/videos/" + v.getId()), guest("living-room-tv"), "{\"title\":\"Renamed by the TV\"}"),
                change(delete("/api/videos/" + v.getId()), guest("living-room-tv"), ""),
                change(post("/api/videos/" + v.getId() + "/restore"), guest("living-room-tv"), ""),
                slice("00000000000000aa", guest("living-room-tv"), new byte[] {9, 9, 9})}) {
            mvc.perform(r)
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist("Location"))
                    .andExpect(content().json("{\"error\":\"forbidden\"}", JsonCompareMode.STRICT));
        }
        assertThat(state()).isEqualTo(before);
        assertThat(library.partsDir().resolve("00000000000000aa.part")).doesNotExist();
    }

    /** Someone let in to look only: they play, but the server does not keep their place for them. */
    @Test
    void aViewerPlaysButLeavesNoTrace() throws Exception {
        AUTH.grant("viewer", "stream:view");
        Video v = aVideo("Viewer film.mp4");
        mvc.perform(get("/api/videos/" + v.getId() + "/file").cookie(guest("viewer"))).andExpect(status().isOk());
        mvc.perform(api(get("/api/library"), guest("viewer")))
                .andExpect(jsonPath("$.canEdit").value(false)).andExpect(jsonPath("$.canWatch").value(false));
        String before = state();
        mvc.perform(change(put("/api/videos/" + v.getId() + "/position"), guest("viewer"), "{\"position\":40}"))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"error\":\"forbidden\"}", JsonCompareMode.STRICT));
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void anEditorCanChangeTheLibrary() throws Exception {
        AUTH.grant("editor", "stream:view", "stream:edit");
        Video v = aVideo("Editor film.mp4");
        mvc.perform(change(patch("/api/videos/" + v.getId()), guest("editor"), "{\"title\":\"A better name\"}"))
                .andExpect(status().isOk());
        assertThat(library.find(v.getId()).orElseThrow().getTitle()).isEqualTo("A better name");
        mvc.perform(change(delete("/api/videos/" + v.getId()), guest("editor"), "")).andExpect(status().isNoContent());
        assertThat(library.find(v.getId())).isEmpty();
        mvc.perform(change(post("/api/videos/" + v.getId() + "/restore"), guest("editor"), "")).andExpect(status().isNoContent());
        assertThat(library.find(v.getId())).isPresent();
    }

    @Test
    void aChangeWithoutTheTokenIsRefused() throws Exception {
        Video v = aVideo("Token film.mp4");
        mvc.perform(delete("/api/videos/" + v.getId()).cookie(owner()).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
        assertThat(library.find(v.getId())).isPresent();
    }

    @Test
    void theIconsAnswerAnyoneAndTheRestStillAsksForTheLogin() throws Exception {
        Video v = aVideo("Behind the wall.mp4");
        for (String path : PUBLIC_FILES) {
            mvc.perform(get(path)).andExpect(status().isOk());
        }
        for (String path : new String[] {"/", "/index.html", "/api/library", "/api/csrf",
                "/api/videos/" + v.getId() + "/file", "/api/videos/" + v.getId() + "/poster",
                "/api/videos/" + v.getId() + "/storyboard",
                "/fonts/manrope-v23-latin.woff2", "/osmosis/me", "/nothing-here"}) {
            mvc.perform(get(path))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Location", startsWith("https://auth.example.test/?next=")));
        }
    }

    /** A TV fetches the installer before anyone is signed in on it. */
    @Test
    void theTvAppInstallerAnswersAnyoneOnceThereIsOne() throws Exception {
        Files.deleteIfExists(library.appDir().resolve("stream-tv.apk"));
        Files.deleteIfExists(library.appDir().resolve("app.json"));
        mvc.perform(get("/tv.apk")).andExpect(status().isNotFound());
        mvc.perform(api(get("/api/library"), owner())).andExpect(jsonPath("$.tvApp").doesNotExist());

        Files.write(library.appDir().resolve("stream-tv.apk"), new byte[] {'P', 'K', 3, 4});
        Files.writeString(library.appDir().resolve("app.json"), "{\"versionCode\": 7, \"versionName\": \"1.6\"}");
        mvc.perform(get("/tv.apk")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/vnd.android.package-archive"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(content().bytes(new byte[] {'P', 'K', 3, 4}));
        mvc.perform(api(get("/api/library"), owner()))
                .andExpect(jsonPath("$.tvApp.code").value(7)).andExpect(jsonPath("$.tvApp.name").value("1.6"));
        Files.delete(library.appDir().resolve("stream-tv.apk"));
        Files.delete(library.appDir().resolve("app.json"));
    }

    private static final String TV_APP = "Mozilla/5.0 (Linux; Android 12) Chrome/120 Mobile Safari/537.36 StreamTV/2";

    private MvcResult listen(Cookie c, String key) throws Exception {
        return mvc.perform(get("/api/tv/listen?tv=" + key + "&v=2").cookie(c).header("User-Agent", TV_APP)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
    }

    /** The TV's account listens for the phone and says what it plays; it can neither read the TV nor send it anything. */
    @Test
    void theTvListensButOnlyAnEditorSendsItAnything() throws Exception {
        AUTH.grant("tv-listener", "stream:view", "stream:watch");
        AUTH.grant("tv-notes-guest", "notes:edit");
        Video v = aVideo("Remote film.mp4");
        MvcResult line = listen(guest("tv-listener"), "tvaccess01");
        assertThat(line.getResponse().getContentAsString()).contains("event:hello");
        mvc.perform(change(post("/api/tv/state"), guest("tv-listener"),
                "{\"tv\":\"tvaccess01\",\"id\":" + v.getId() + ",\"position\":12,\"duration\":8,\"playing\":true}"))
                .andExpect(status().isNoContent());

        for (RequestBuilder r : new RequestBuilder[] {
                api(get("/api/tv"), guest("tv-listener")),
                change(post("/api/tv/command"), guest("tv-listener"), "{\"action\":\"pause\"}")}) {
            mvc.perform(r).andExpect(status().isForbidden())
                    .andExpect(content().json("{\"error\":\"forbidden\"}", JsonCompareMode.STRICT));
        }
        // A browser is not the TV app: it may not pose as a TV.
        mvc.perform(get("/api/tv/listen?tv=tvaccess02").cookie(guest("tv-listener")).accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isBadRequest());
        // Someone with no Stream access gets nothing at all.
        for (RequestBuilder r : new RequestBuilder[] {
                get("/api/tv/listen?tv=tvaccess03").cookie(guest("tv-notes-guest")).header("User-Agent", TV_APP).accept(MediaType.APPLICATION_JSON),
                change(post("/api/tv/state"), guest("tv-notes-guest"), "{\"tv\":\"tvaccess03\"}"),
                api(get("/api/tv"), guest("tv-notes-guest")),
                change(post("/api/tv/command"), guest("tv-notes-guest"), "{\"action\":\"stop\"}")}) {
            mvc.perform(r).andExpect(status().isForbidden())
                    .andExpect(content().json("{\"error\":\"no access\"}", JsonCompareMode.STRICT));
        }
        assertThat(line.getResponse().getContentAsString()).doesNotContain("event:command");
        mvc.perform(change(post("/api/tv/state"), guest("tv-listener"), "{\"tv\":\"tvaccess01\",\"gone\":true}"))
                .andExpect(status().isNoContent());
    }

    /** The owner's phone sees the TV, sends it a film, and hears what the TV says back. */
    @Test
    void thePhoneSendsAFilmToTheTvAndSeesItPlay() throws Exception {
        AUTH.grant("tv-player", "stream:view", "stream:watch");
        Video v = aVideo("Sent to the TV.mp4");
        mvc.perform(api(get("/api/tv"), owner())).andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(false)).andExpect(jsonPath("$.playing").isEmpty());
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"play\",\"id\":" + v.getId() + "}"))
                .andExpect(status().isConflict());

        MvcResult line = listen(guest("tv-player"), "tvplayer01");
        mvc.perform(api(get("/api/tv"), owner()))
                .andExpect(jsonPath("$.online").value(true)).andExpect(jsonPath("$.version").value(2));
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"play\",\"id\":" + v.getId() + "}"))
                .andExpect(status().isOk());
        assertThat(line.getResponse().getContentAsString())
                .contains("event:command").contains("\"action\":\"play\"").contains("\"id\":" + v.getId());

        mvc.perform(change(post("/api/tv/state"), guest("tv-player"),
                "{\"tv\":\"tvplayer01\",\"id\":" + v.getId() + ",\"position\":30,\"duration\":600,\"playing\":false}"))
                .andExpect(status().isNoContent());
        mvc.perform(api(get("/api/tv"), owner()))
                .andExpect(jsonPath("$.playing.id").value(v.getId())).andExpect(jsonPath("$.playing.position").value(30.0))
                .andExpect(jsonPath("$.playing.playing").value(false));
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"seek\",\"to\":95}")).andExpect(status().isOk());
        assertThat(line.getResponse().getContentAsString()).contains("\"to\":95");

        // Nonsense is refused before it reaches the TV.
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"format\"}")).andExpect(status().isBadRequest());
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"seek\"}")).andExpect(status().isBadRequest());
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"play\",\"id\":987654}")).andExpect(status().isNotFound());

        // The app leaves the screen: the phone sees the TV off at once, and nothing is sent into the void.
        mvc.perform(change(post("/api/tv/state"), guest("tv-player"), "{\"tv\":\"tvplayer01\",\"gone\":true}"))
                .andExpect(status().isNoContent());
        mvc.perform(api(get("/api/tv"), owner()))
                .andExpect(jsonPath("$.online").value(false)).andExpect(jsonPath("$.playing").isEmpty());
        mvc.perform(change(post("/api/tv/command"), owner(), "{\"action\":\"pause\"}")).andExpect(status().isConflict());
    }
}
