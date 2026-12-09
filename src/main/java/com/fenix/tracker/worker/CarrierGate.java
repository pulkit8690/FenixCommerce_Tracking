package com.fenix.tracker.worker;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-carrier limits shared by ALL worker threads: a cap on in-flight requests (Semaphore) and a request-rate cap
 * (token bucket). Permits are always released in finally blocks by the caller ({@link #release()}).
 */
public final class CarrierGate {
    private final Semaphore inFlight;
    private final RateLimiter limiter;
    private final AtomicInteger current = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicLong total = new AtomicLong();

    public CarrierGate(int maxInFlight, double ratePerSecond, int burst) {
        this(maxInFlight, new RateLimiter(ratePerSecond, burst));
    }

    public CarrierGate(int maxInFlight, RateLimiter limiter) {
        this.inFlight = new Semaphore(maxInFlight, true);
        this.limiter = limiter;
    }

    /** Acquire an in-flight permit and a rate token within {@code max}; false = give up (nothing is held). */
    public boolean acquire(Duration max) {
        long deadline = System.nanoTime() + max.toNanos();
        try {
            if (!inFlight.tryAcquire(max.toNanos(), TimeUnit.NANOSECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        boolean ok = false;
        try {
            ok = limiter.tryAcquire(Math.max(0, deadline - System.nanoTime()));
        } catch (RuntimeException e) {
            ok = false;
        } finally {
            if (!ok) inFlight.release();
        }
        if (ok) {
            int c = current.incrementAndGet();
            peak.accumulateAndGet(c, Math::max);
            total.incrementAndGet();
        }
        return ok;
    }

    public void release() {
        current.decrementAndGet();
        inFlight.release();
    }

    public int currentInFlight() { return current.get(); }
    public int peakInFlight() { return peak.get(); }
    public long totalRequests() { return total.get(); }
}
