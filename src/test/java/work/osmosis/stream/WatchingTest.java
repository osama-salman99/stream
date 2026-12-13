package work.osmosis.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import work.osmosis.stream.library.Library;
import work.osmosis.stream.library.Video;

/**
 * Adding a video in slices and playing it back: a player gets just the part it asks for, a broken
 * upload carries on where it stopped, and the place a video was left is kept as a viewer would expect.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-watching",
        "stream.scan-first-ms=3600000"
})
@AutoConfigureMockMvc
class WatchingTest {

    static final String KEY = "watching-test-signing-key-0123456789";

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

    @Autowired
    Library library;

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i * 7 + 3);
        return b;
    }

    private static MockHttpServletRequestBuilder slice(String id, long offset, long size, String name, byte[] body) {
        return put("/api/upload/" + id + "?offset=" + offset + "&size=" + size).cookie(OWNER).with(csrf())
                .accept(MediaType.APPLICATION_JSON).contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-File-Name", name).content(body);
    }

    private Video aVideo(String name, byte[] content) throws Exception {
        Path tmp = Files.createTempFile("watching", ".bin");
        Files.write(tmp, content);
        return library.take(tmp, name);
    }

    private MockHttpServletRequestBuilder left(Video v, String body) {
        return put("/api/videos/" + v.getId() + "/position").cookie(OWNER).with(csrf())
                .accept(MediaType.APPLICATION_JSON).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void aVideoArrivesInSlicesAndPlaysBackInParts() throws Exception {
        byte[] film = bytes(1000);
        String id = "0123456789abcdef";
        mvc.perform(slice(id, 0, 1000, "Summer%20at%20the%20lake.mp4", Arrays.copyOfRange(film, 0, 400)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.received").value(400));
        // The answer to a slice was lost and the page sends it again: told where to carry on, nothing doubled.
        mvc.perform(slice(id, 0, 1000, "Summer%20at%20the%20lake.mp4", Arrays.copyOfRange(film, 0, 400)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.received").value(400));
        String done = mvc.perform(slice(id, 400, 1000, "Summer%20at%20the%20lake.mp4", Arrays.copyOfRange(film, 400, 1000)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.title").value("Summer at the lake"))
                .andReturn().getResponse().getContentAsString();
        long video = ((Number) JsonPath.read(done, "$.id")).longValue();
        assertThat(library.partsDir().resolve(id + ".part")).doesNotExist();
        assertThat(library.videosDir().resolve("Summer at the lake.mp4")).hasBinaryContent(film);

        String file = "/api/videos/" + video + "/file";
        mvc.perform(get(file).cookie(OWNER)).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "video/mp4"))
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(content().bytes(film));
        // A player jumping to the middle gets the middle, not the whole film.
        mvc.perform(get(file).cookie(OWNER).header("Range", "bytes=100-199")).andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 100-199/1000"))
                .andExpect(content().bytes(Arrays.copyOfRange(film, 100, 200)));
        mvc.perform(get(file).cookie(OWNER).header("Range", "bytes=900-")).andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 900-999/1000"))
                .andExpect(content().bytes(Arrays.copyOfRange(film, 900, 1000)));

        // The same name again gets a number; the first film is not written over.
        mvc.perform(slice("fedcba9876543210", 0, 3, "Summer%20at%20the%20lake.mp4", new byte[] {1, 2, 3}))
                .andExpect(status().isOk()).andExpect(jsonPath("$.done").value(true));
        assertThat(library.videosDir().resolve("Summer at the lake (2).mp4")).hasBinaryContent(new byte[] {1, 2, 3});
        assertThat(library.videosDir().resolve("Summer at the lake.mp4")).hasBinaryContent(film);
    }

    @Test
    void whatIsNotAVideoOrDoesNotFitIsRefused() throws Exception {
        mvc.perform(slice("aaaaaaaaaaaaaaaa", 0, 3, "notes.txt", new byte[] {1, 2, 3}))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(slice("aaaaaaaaaaaaaaaa", 0, 3, "run.mp4.sh", new byte[] {1, 2, 3}))
                .andExpect(status().isUnsupportedMediaType());
        // An id is the page's own random hex: anything else could name a path.
        mvc.perform(slice("..%2F..%2Fetc", 0, 3, "a.mp4", new byte[] {1, 2, 3})).andExpect(status().is4xxClientError());
        mvc.perform(slice("NOT-HEX-NOT-HEX-0", 0, 3, "a.mp4", new byte[] {1, 2, 3})).andExpect(status().isBadRequest());
        // More bytes than the file was said to hold.
        mvc.perform(slice("bbbbbbbbbbbbbbbb", 0, 2, "a.mp4", new byte[] {1, 2, 3})).andExpect(status().isBadRequest());
        assertThat(library.partsDir().resolve("bbbbbbbbbbbbbbbb.part")).doesNotExist();
        // A film larger than the room left is refused at its first slice, with the reason.
        mvc.perform(slice("cccccccccccccccc", 0, Long.MAX_VALUE / 2, "huge.mkv", new byte[] {1, 2, 3}))
                .andExpect(status().isInsufficientStorage())
                .andExpect(jsonPath("$.error").value("Not enough room on the server."));
        assertThat(library.partsDir().resolve("cccccccccccccccc.part")).doesNotExist();
        // A folder in the name is dropped: the file lands in the library, nowhere else.
        mvc.perform(slice("dddddddddddddddd", 0, 3, "..%2F..%2Fescape.mp4", new byte[] {1, 2, 3}))
                .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("escape"));
        assertThat(library.videosDir().resolve("escape.mp4")).exists();
    }

    @Test
    void thePlaceAVideoWasLeftIsKept() throws Exception {
        Video v = aVideo("Long film.mkv", bytes(64));
        mvc.perform(get("/api/videos/" + v.getId() + "/file").cookie(OWNER))
                .andExpect(header().string("Content-Type", "video/x-matroska"));
        // The first seconds are not worth coming back to.
        mvc.perform(left(v, "{\"position\":8,\"duration\":6000}")).andExpect(jsonPath("$.position").value(0.0))
                .andExpect(jsonPath("$.duration").value(6000.0)).andExpect(jsonPath("$.finished").value(false));
        mvc.perform(left(v, "{\"position\":1800.5,\"duration\":6000}")).andExpect(jsonPath("$.position").value(1800.5))
                .andExpect(jsonPath("$.finished").value(false));
        // Into the credits: finished, and it starts from the beginning next time.
        mvc.perform(left(v, "{\"position\":5900,\"duration\":6000}")).andExpect(jsonPath("$.position").value(0.0))
                .andExpect(jsonPath("$.finished").value(true));
        // Watching it again clears "finished".
        mvc.perform(left(v, "{\"position\":300,\"duration\":6000}")).andExpect(jsonPath("$.position").value(300.0))
                .andExpect(jsonPath("$.finished").value(false));
        mvc.perform(left(v, "{}")).andExpect(status().isBadRequest());
        mvc.perform(left(v, "{\"position\":\"soon\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void aDeletedVideoIsGoneFromThePageAndCanComeBack() throws Exception {
        Video v = aVideo("Going.mp4", bytes(16));
        String file = "/api/videos/" + v.getId() + "/file";
        mvc.perform(delete("/api/videos/" + v.getId()).cookie(OWNER).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get(file).cookie(OWNER)).andExpect(status().isNotFound());
        // Still inside the Undo time: the file is kept.
        assertThat(library.videosDir().resolve("Going.mp4")).exists();
        assertThat(library.restore(v.getId())).isTrue();
        mvc.perform(get(file).cookie(OWNER)).andExpect(status().isOk());
        mvc.perform(get("/api/videos/999999/file").cookie(OWNER)).andExpect(status().isNotFound());
    }
}
