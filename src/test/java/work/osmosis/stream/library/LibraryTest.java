package work.osmosis.stream.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The folder is the truth: files put into it by hand show up, files taken out disappear, a deleted
 * video's file goes only after Undo has run out, and what ffprobe reads from a real video is kept.
 */
@SpringBootTest(properties = {
        "SSO_SIGNING_KEY=library-test-signing-key-0123456789",
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-library",
        "stream.scan-first-ms=3600000",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me"
})
class LibraryTest {

    @Autowired
    Library library;

    @Autowired
    VideoRepository videos;

    @Autowired
    Storyboard storyboard;

    private Path dropped(String name, int ageSeconds) throws Exception {
        Path p = library.videosDir().resolve(name);
        Files.write(p, new byte[] {1, 2, 3, 4});
        Files.setLastModifiedTime(p, FileTime.from(Instant.now().minusSeconds(ageSeconds)));
        return p;
    }

    private Video named(String file) {
        return videos.findAll().stream().filter(v -> v.getFile().equals(file)).findFirst().orElse(null);
    }

    @Test
    void aTitleIsReadFromTheFileName() {
        assertThat(Library.titleOf("Summer at the lake.mp4")).isEqualTo("Summer at the lake");
        assertThat(Library.titleOf("The.Big.Film.2019.1080p.mkv")).isEqualTo("The Big Film 2019 1080p");
        assertThat(Library.titleOf("holiday_clip_03.MOV")).isEqualTo("holiday clip 03");
        assertThat(Library.titleOf(".mp4")).isEqualTo("mp4");
        assertThat(Library.titleOf("   .mp4")).isEqualTo("Video");
    }

    @Test
    void aNameFromOutsideIsMadeSafeToKeep() {
        assertThat(Library.safeName("../../etc/passwd.mp4")).isEqualTo("passwd.mp4");
        assertThat(Library.safeName("C:\\Users\\me\\Film.MKV")).isEqualTo("Film.mkv");
        assertThat(Library.safeName(".hidden.mp4")).isEqualTo("hidden.mp4");
        assertThat(Library.safeName("a\u0000b\nc.mp4")).isEqualTo("abc.mp4");
        assertThat(Library.safeName("what?*.mp4")).isEqualTo("what.mp4");
        assertThat(Library.safeName(null)).isEqualTo("video");
        assertThat(Library.safeName("ف".repeat(300) + ".mp4").getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(255);
    }

    @Test
    void onlyVideoNamesCount() {
        assertThat(Library.contentType("a.mp4")).contains("video/mp4");
        assertThat(Library.contentType("a.MKV")).contains("video/x-matroska");
        assertThat(Library.contentType("a.webm")).contains("video/webm");
        assertThat(Library.contentType("a.mp4.sh")).isEmpty();
        assertThat(Library.contentType("a.html")).isEmpty();
        assertThat(Library.contentType("mp4")).isEmpty();
    }

    @Test
    void ffprobesListingIsUnderstood() {
        Prober.Facts f = Prober.parse("""
                streams.stream.0.codec_name="mjpeg"
                streams.stream.0.codec_type="video"
                streams.stream.0.width=600
                streams.stream.0.height=600
                streams.stream.1.codec_name="hevc"
                streams.stream.1.codec_type="video"
                streams.stream.1.width=3840
                streams.stream.1.height=2160
                streams.stream.2.codec_name="eac3"
                streams.stream.2.codec_type="audio"
                streams.stream.3.codec_name="aac"
                streams.stream.3.codec_type="audio"
                streams.stream.4.codec_name="subrip"
                streams.stream.4.codec_type="subtitle"
                format.duration="5423.211000"
                """);
        // The cover picture is not the film, and the first sound track is the one that plays.
        assertThat(f).isEqualTo(new Prober.Facts(5423.211, 3840, 2160, "hevc", "eac3"));
        assertThat(Prober.parse("format.duration=\"N/A\"\n")).isEqualTo(new Prober.Facts(null, null, null, null, null));
        assertThat(Prober.parse("")).isEqualTo(new Prober.Facts(null, null, null, null, null));
    }

    @Test
    void aFilePutInTheFolderByHandBecomesAVideoOnceItIsQuiet() throws Exception {
        dropped("By hand.mp4", 120);
        dropped("Still copying.mp4", 1);
        dropped("notes.txt", 120);
        dropped(".hidden.mp4", 120);
        library.scan();
        assertThat(named("By hand.mp4")).isNotNull().extracting(Video::getTitle).isEqualTo("By hand");
        assertThat(named("By hand.mp4").getSize()).isEqualTo(4);
        assertThat(named("Still copying.mp4")).isNull();
        assertThat(named("notes.txt")).isNull();
        assertThat(named(".hidden.mp4")).isNull();
        // Scanning again lists nothing twice.
        library.scan();
        assertThat(videos.findAll().stream().filter(v -> v.getFile().equals("By hand.mp4"))).hasSize(1);
    }

    @Test
    void aFileTakenOutOfTheFolderDisappearsFromTheList() throws Exception {
        Path p = dropped("Short lived.mp4", 120);
        library.scan();
        assertThat(named("Short lived.mp4")).isNotNull();
        Files.delete(p);
        library.scan();
        assertThat(named("Short lived.mp4")).isNull();
    }

    @Test
    void aDeletedVideosFileGoesOnlyAfterUndoHasRunOut() throws Exception {
        Path p = dropped("Deleted.mp4", 120);
        library.scan();
        Video v = named("Deleted.mp4");
        library.delete(v);
        assertThat(library.find(v.getId())).isEmpty();
        library.scan();
        assertThat(p).exists();
        assertThat(library.restore(v.getId())).isTrue();
        assertThat(library.find(v.getId())).isPresent();

        library.delete(v);
        videos.deletedAt(v.getId(), Instant.now().minus(Library.UNDO).minusSeconds(1));
        library.scan();
        assertThat(p).doesNotExist();
        assertThat(named("Deleted.mp4")).isNull();
        assertThat(library.restore(v.getId())).isFalse();
    }

    @Test
    void renamingAndWatchingDoNotUndoEachOther() throws Exception {
        dropped("Both.mp4", 120);
        library.scan();
        library.settle();
        Video stale = named("Both.mp4");
        library.rename(named("Both.mp4"), "A new name");
        // The player still holds what it loaded before the rename.
        Video after = library.left(stale, 500, 4000.0);
        assertThat(after.getTitle()).isEqualTo("A new name");
        assertThat(after.getPosition()).isEqualTo(500);
        assertThat(after.getDuration()).isEqualTo(4000);
        assertThat(after.isProbed()).isTrue();
    }

    /** With ffmpeg at hand (as on the server), a real video gets its length, size and a picture. */
    @Test
    void aRealVideoGetsItsLengthAndAPicture() throws Exception {
        Path made = Files.createTempFile("library-test", ".mp4");
        boolean ok;
        try {
            Process p = new ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
                    "testsrc=duration=4:size=320x180:rate=10", "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
                    "-c:v", "mpeg4", "-c:a", "aac", "-shortest", made.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            ok = p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0 && Files.size(made) > 0;
        } catch (java.io.IOException e) {
            ok = false;
        }
        assumeTrue(ok, "ffmpeg is not installed here");

        Video v = library.take(made, "Test card.mp4");
        library.settle();
        v = videos.findById(v.getId()).orElseThrow();
        assertThat(v.isProbed()).isTrue();
        assertThat(v.getDuration()).isCloseTo(4.0, within(0.5));
        assertThat(v.getWidth()).isEqualTo(320);
        assertThat(v.getHeight()).isEqualTo(180);
        assertThat(v.getVideoCodec()).isEqualTo("mpeg4");
        assertThat(v.getAudioCodec()).isEqualTo("aac");
        Path poster = library.poster(v).orElseThrow();
        byte[] jpeg = Files.readAllBytes(poster);
        assertThat(jpeg.length).isGreaterThan(500);
        assertThat(jpeg[0]).isEqualTo((byte) 0xFF);
        assertThat(jpeg[1]).isEqualTo((byte) 0xD8);
        // The film's length read from the file wins over what a player says later.
        assertThat(library.left(v, 1, 99.0).getDuration()).isCloseTo(4.0, within(0.5));
    }

    @Test
    void aSheetsLayoutFollowsTheFilmsLength() {
        assertThat(Storyboard.count(4)).isEqualTo(2);
        assertThat(Storyboard.every(4)).isEqualTo(2.0);
        assertThat(Storyboard.count(30)).isEqualTo(15);
        assertThat(Storyboard.count(7200)).isEqualTo(100);
        assertThat(Storyboard.every(7200)).isEqualTo(72.0);
        assertThat(Storyboard.count(0.5)).isEqualTo(1);
    }

    /** The preview above the phone's time bar: a sheet of small pictures, made once on first ask, gone with the film. */
    @Test
    void aRealVideoGetsASheetOfSmallPicturesWhenAskedAndLosesItWhenItGoes() throws Exception {
        Path made = Files.createTempFile("library-test", ".mp4");
        boolean ok;
        try {
            Process p = new ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
                    "testsrc=duration=30:size=640x360:rate=10", "-c:v", "mpeg4", "-g", "10", made.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            ok = p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0 && Files.size(made) > 0;
        } catch (java.io.IOException e) {
            ok = false;
        }
        assumeTrue(ok, "ffmpeg is not installed here");

        Video v = library.take(made, "Sheet test.mp4");
        library.settle();
        v = videos.findById(v.getId()).orElseThrow();
        assertThat(storyboard.ready(v)).isEmpty();

        Storyboard.State first = storyboard.get(v);
        assertThat(first.board()).isNull();
        assertThat(first.coming()).isTrue();
        long until = System.currentTimeMillis() + 60_000;
        while (storyboard.busy() && System.currentTimeMillis() < until) Thread.sleep(50);

        Storyboard.State done = storyboard.get(v);
        assertThat(done.board()).isNotNull();
        assertThat(done.board().count()).isEqualTo(15);
        assertThat(done.board().every()).isEqualTo(2.0);
        java.awt.image.BufferedImage sheet = javax.imageio.ImageIO.read(done.board().file().toFile());
        assertThat(sheet.getWidth()).isEqualTo(Storyboard.COLUMNS * Storyboard.WIDTH);
        assertThat(sheet.getHeight()).isEqualTo(2 * Storyboard.HEIGHT);
        // The 15th picture is there, not left black: its middle is not dark.
        int rgb = sheet.getRGB(4 * Storyboard.WIDTH + Storyboard.WIDTH / 2, Storyboard.HEIGHT + Storyboard.HEIGHT / 2);
        int light = ((rgb >> 16) & 0xff) + ((rgb >> 8) & 0xff) + (rgb & 0xff);
        assertThat(light).isGreaterThan(60);
        // No leftovers from making it.
        try (var left = Files.list(library.storyboardsDir())) {
            assertThat(left.filter(p -> p.getFileName().toString().startsWith(".making"))).isEmpty();
        }

        library.delete(v);
        videos.deletedAt(v.getId(), Instant.now().minus(Library.UNDO).minusSeconds(1));
        library.scan();
        assertThat(Files.exists(library.storyboard(v))).isFalse();
    }
}
