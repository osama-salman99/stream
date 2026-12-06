package work.osmosis.stream;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * stream.example.test: the owner's videos, kept on the VPS and played anywhere: a phone, a computer, or
 * the TV through its own small Android TV app (the {@code tv/} folder).
 *
 * <p>Videos are sent as they are, never re-encoded: the player asks for the bytes it needs and the
 * server hands over exactly those. How far each video was watched is kept here, so a film started on the
 * phone carries on from the same minute on the TV.
 */
@SpringBootApplication
@EnableScheduling
public class StreamApplication {
    public static void main(String[] args) {
        SpringApplication.run(StreamApplication.class, args);
    }
}
