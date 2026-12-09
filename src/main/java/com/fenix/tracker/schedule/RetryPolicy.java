package com.fenix.tracker.schedule;

import java.time.Duration;
import java.time.Instant;
import java.util.random.RandomGenerator;

/**
 * Failure scheduling: exponential backoff with jitter, but never later than the normal next check;
 * a server-supplied Retry-After is always honoured (it may push the retry past the normal check).
 */
public final class RetryPolicy {
    private RetryPolicy() {}

    public record Retry(Instant at, String reason) { }

    /** Backoff for the n-th consecutive failure (n >= 1): min(max, base * 2^(n-1)) with +/- jitter fraction. */
    public static Duration backoff(int failures, ScheduleConfig cfg, RandomGenerator rnd) {
        int exp = Math.min(Math.max(failures, 1) - 1, 30);
        double ms = Math.min((double) cfg.retryMax().toMillis(), cfg.retryBase().toMillis() * Math.pow(2, exp));
        double j = cfg.retryJitter();
        double factor = 1.0 - j + rnd.nextDouble() * 2 * j;
        return Duration.ofMillis(Math.max(1, (long) (ms * factor)));
    }

    /**
     * @param normalNext the regular next check computed from the last good state (null = terminal / unknown)
     */
    public static Retry retryAt(Instant now, int failures, Duration retryAfter, Instant normalNext, ScheduleConfig cfg,
                                RandomGenerator rnd) {
        Instant byBackoff = now.plus(backoff(failures, cfg, rnd));
        if (normalNext != null && normalNext.isBefore(byBackoff)) byBackoff = normalNext;
        if (retryAfter != null) {
            Instant earliest = now.plus(retryAfter);
            if (earliest.isAfter(byBackoff)) return new Retry(earliest, Decision.RETRY_AFTER);
        }
        return new Retry(byBackoff, Decision.RETRY_BACKOFF);
    }
}
