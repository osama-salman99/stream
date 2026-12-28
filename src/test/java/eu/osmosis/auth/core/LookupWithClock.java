package eu.osmosis.auth.core;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The login wall's lookup with a clock a test can move on, so a test of "asked again after 15 seconds" does not
 * have to wait for them. It sits in the library's package because only there can a lookup be given a clock.
 */
public final class LookupWithClock {

    private final AtomicLong ahead = new AtomicLong();

    public PrivilegeLookup lookup(String url) {
        return new PrivilegeLookup(URI.create(url), () -> System.currentTimeMillis() + ahead.get(), Duration.ofSeconds(10));
    }

    /** Every answer kept so far is now too old to use again. */
    public void forgetAnswers() {
        ahead.addAndGet(PrivilegeLookup.FRESH_MILLIS + 1);
    }
}
