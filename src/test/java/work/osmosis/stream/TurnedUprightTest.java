package work.osmosis.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** Just after the phone is turned back upright iOS still reports the space it keeps clear sideways; the page must not use it. */
class TurnedUprightTest {

    private static final String SIDES = "--safe-left: env(safe-area-inset-left); --safe-right: env(safe-area-inset-right);";

    @Test
    void uprightThePageIgnoresTheSpaceKeptClearSideways() throws Exception {
        String css = new ClassPathResource("static/app.css").getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("(?s)/\\*.*?\\*/", "");
        assertThat(css).contains(SIDES)
                .contains("@media (orientation: portrait) { :root { --safe-left: 0px; --safe-right: 0px; } }");
        assertThat(css.replace(SIDES, "")).doesNotContain("env(safe-area-inset-left", "env(safe-area-inset-right");
    }
}
