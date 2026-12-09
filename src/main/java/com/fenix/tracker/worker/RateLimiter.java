package com.fenix.tracker.worker;

import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * Thread-safe token bucket: {@code permitsPerSecond} refill, capacity {@code burst}. One instance is shared by all
 * threads for a carrier. Time source and sleeper are injectable so tests are deterministic.
 */
public final class RateLimiter {
    private final double ratePerNano;
    private final double burst;
    private final LongSupplier nanos;
    private final LongConsumer sleeper;
    private double tokens;
    private long last;

    public RateLimiter(double permitsPerSecond, int burst) {
        this(permitsPerSecond, burst, System::nanoTime, RateLimiter::sleepNanos);
    }

    public RateLimiter(double permitsPerSecond, int burst, LongSupplier nanos, LongConsumer sleeper) {
        if (permitsPerSecond <= 0) throw new IllegalArgumentException("rate must be > 0");
        this.ratePerNano = permitsPerSecond / 1_000_000_000.0;
        this.burst = Math.max(1, burst);
        this.nanos = nanos;
        this.sleeper = sleeper;
        this.tokens = this.burst;
        this.last = nanos.getAsLong();
    }

    /** Blocks until a token is available. */
    public void acquire() { tryAcquire(Long.MAX_VALUE); }

    /** Waits at most {@code maxWaitNanos}; returns false (without consuming) when the wait would exceed it. */
    public boolean tryAcquire(long maxWaitNanos) {
        long waited = 0;
        while (true) {
            long wait;
            synchronized (this) {
                long now = nanos.getAsLong();
                tokens = Math.min(burst, tokens + (now - last) * ratePerNano);
                last = now;
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return true;
                }
                wait = (long) Math.ceil((1.0 - tokens) / ratePerNano);
                if (waited + wait > maxWaitNanos) return false;
            }
            sleeper.accept(wait);
            waited += wait;
        }
    }

    private static void sleepNanos(long n) {
        try { TimeUnit.NANOSECONDS.sleep(n); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("interrupted while rate limited", e); }
    }
}
