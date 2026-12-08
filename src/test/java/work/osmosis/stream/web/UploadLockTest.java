package work.osmosis.stream.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import work.osmosis.stream.library.Library;

/**
 * Two pieces of the same upload are never written at once: a third piece arriving just as the first one
 * finishes must still wait for the second.
 */
@SpringBootTest(properties = {
        "SSO_SIGNING_KEY=upload-lock-test-signing-key-0123456789",
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};DB_CLOSE_DELAY=-1",
        "management.server.port=0",
        "stream.data-dir=build/test-data-upload-lock",
        "stream.scan-first-ms=3600000",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me"
})
class UploadLockTest {

    private static final String ID = "00112233445566778899aabbccddeeff";

    @Autowired
    UploadController uploads;

    @Autowired
    Library library;

    /** A request whose body says "I am being read" and then waits until it is let go; it holds no bytes. */
    private static final class HeldRequest extends MockHttpServletRequest {
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch letGo = new CountDownLatch(1);

        @Override
        public ServletInputStream getInputStream() {
            return new ServletInputStream() {
                @Override
                public int read() {
                    reading.countDown();
                    try {
                        letGo.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return -1;
                }

                @Override
                public boolean isFinished() {
                    return letGo.getCount() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener l) {
                }
            };
        }
    }

    private Thread send(HeldRequest r) {
        Thread t = new Thread(() -> {
            try {
                uploads.slice(ID, 0, 10, "a.mp4", r);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        t.start();
        return t;
    }

    private static void waitUntilBlocked(Thread t) throws InterruptedException {
        for (int i = 0; i < 200 && t.getState() != Thread.State.BLOCKED; i++) Thread.sleep(10);
        assertThat(t.getState()).isEqualTo(Thread.State.BLOCKED);
    }

    @Test
    void aLatePieceWaitsForTheOneBeingWritten() throws Exception {
        Files.deleteIfExists(library.partsDir().resolve(ID + ".part"));
        HeldRequest first = new HeldRequest();
        HeldRequest second = new HeldRequest();
        HeldRequest third = new HeldRequest();
        try {
            Thread a = send(first);
            assertThat(first.reading.await(5, TimeUnit.SECONDS)).isTrue();
            Thread b = send(second);
            waitUntilBlocked(b);

            first.letGo.countDown();
            a.join(5000);
            assertThat(second.reading.await(5, TimeUnit.SECONDS)).isTrue();

            send(third);
            assertThat(third.reading.await(1, TimeUnit.SECONDS))
                    .as("a third piece was written while the second was still being written")
                    .isFalse();
        } finally {
            first.letGo.countDown();
            second.letGo.countDown();
            third.letGo.countDown();
            Thread.sleep(200);
            Files.deleteIfExists(library.partsDir().resolve(ID + ".part"));
        }
    }
}
