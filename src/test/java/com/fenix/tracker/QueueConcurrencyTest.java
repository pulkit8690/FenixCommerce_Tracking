package com.fenix.tracker;

import com.fenix.tracker.store.Db;
import com.fenix.tracker.store.Job;
import com.fenix.tracker.worker.CarrierGate;
import com.fenix.tracker.worker.JobClaimer;
import com.fenix.tracker.worker.RateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static com.fenix.tracker.Harness.*;
import static org.assertj.core.api.Assertions.assertThat;

class QueueConcurrencyTest {
    @TempDir Path dir;
    Db db;
    static final Instant T0 = Instant.parse("2025-10-07T15:00:00Z");
    static final LocalDate TODAY = LocalDate.of(2025, 10, 7);

    @BeforeEach
    void setUp() { db = new Db(dir.resolve("q.db"), Duration.ofSeconds(30)); }

    @AfterEach
    void tearDown() { db.close(); }

    @Test
    void sixteenThreadsClaimEveryJobExactlyOnce() throws Exception {
        var clock = new ManualClock(T0);
        importUsps(db, clock, 400, "America/Chicago");
        var claimer = new JobClaimer(db, 4);
        Set<Long> seen = ConcurrentHashMap.newKeySet();
        List<Long> all = Collections.synchronizedList(new ArrayList<>());
        ExecutorService ex = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            final int id = t;
            fs.add(ex.submit(() -> {
                go.await();
                while (true) {
                    Job j = claimer.claim("w/t" + id, T0, Duration.ofMinutes(5), List.of());
                    if (j == null) return null;
                    all.add(j.shipmentId());
                    seen.add(j.id());
                }
            }));
        }
        go.countDown();
        for (var f : fs) f.get(60, TimeUnit.SECONDS);
        ex.shutdown();
        assertThat(all).hasSize(400);                  // no double claims
        assertThat(new HashSet<>(all)).hasSize(400);   // every shipment distinct
        assertThat(db.count("SELECT COUNT(*) FROM jobs WHERE state='LEASED'")).isEqualTo(400);
    }

    @Test
    void parallelWorkersProcessEachJobOnceWithBoundedConcurrencyAndNoDuplicateEvents() throws Exception {
        var clock = new ManualClock(T0);
        int n = 300;
        importUsps(db, clock, n, "America/Chicago");
        var cfg = config(dir).with("carrier.usps.max_in_flight", "4");
        var client = new ScriptedClient(15, num -> page("in_transit_expected", num, TODAY));
        var gate = new CarrierGate(4, 100000, 1);
        var pool = pool(db, client, cfg, clock, 12, gate);
        var summary = pool.runOnce();
        assertThat(summary.completed()).isEqualTo(n);
        assertThat(client.calls.get()).isEqualTo(n);
        assertThat(client.perNumber.values()).allSatisfy(c -> assertThat(c.get()).isEqualTo(1)); // exactly once each
        assertThat(client.peak.get()).isLessThanOrEqualTo(4).isGreaterThan(1);
        assertThat(gate.peakInFlight()).isLessThanOrEqualTo(4);
        assertThat(db.count("SELECT COUNT(*) FROM fetches")).isEqualTo(n);
        assertThat(db.count("SELECT COUNT(*) FROM scan_events")).isEqualTo(5L * n);
        assertThat(db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id,event_key HAVING COUNT(*)>1)")).isZero();
        assertThat(db.count("SELECT COUNT(*) FROM jobs WHERE state='PENDING' AND due_at > ?", "2025-10-07T15:00:00.000Z")).isEqualTo(n);
    }

    @Test
    void leasedJobIsNotClaimableUntilLeaseExpires() throws Exception {
        importUsps(db, new ManualClock(T0), 1, "America/Chicago");
        var claimer = new JobClaimer(db, 4);
        assertThat(claimer.claim("a", T0, Duration.ofMinutes(2), List.of())).isNotNull();
        assertThat(claimer.claim("b", T0.plusSeconds(119), Duration.ofMinutes(2), List.of())).isNull();
        Job re = claimer.claim("b", T0.plusSeconds(121), Duration.ofMinutes(2), List.of());
        assertThat(re).isNotNull();
        assertThat(re.leaseOwner()).isEqualTo("b");
        assertThat(re.attempts()).isEqualTo(2);
    }

    @Test
    void carrierExclusionAndFutureJobsAreNotClaimed() throws Exception {
        importUsps(db, new ManualClock(T0), 2, "America/Chicago");
        var claimer = new JobClaimer(db, 4);
        assertThat(claimer.claim("a", T0, Duration.ofMinutes(2), List.of("USPS"))).isNull();
        db.update("UPDATE jobs SET due_at='2025-10-08T00:00:00.000Z'");
        assertThat(claimer.claim("a", T0, Duration.ofMinutes(2), List.of())).isNull();
    }

    @Test
    void fairnessSixHourJobsAreNotStarvedByDeliveryDayJobs() throws Exception {
        importUsps(db, new ManualClock(T0), 30, "America/Chicago");
        // 24 delivery-day jobs (priority 0), 6 normal ones (priority 1), all due
        db.update("UPDATE jobs SET priority=0 WHERE shipment_id <= 24");
        var claimer = new JobClaimer(db, 3);
        List<Integer> order = new ArrayList<>();
        Job j;
        while ((j = claimer.claim("a", T0, Duration.ofMinutes(2), List.of())) != null) order.add(j.priority());
        assertThat(order).hasSize(30);
        // pattern: at most 3 consecutive priority-0 claims while a normal job is waiting
        int run = 0, maxRun = 0;
        int lastNormal = order.lastIndexOf(1);
        for (int i = 0; i < lastNormal; i++) { // only while a normal job is still waiting
            if (order.get(i) == 0) { run++; maxRun = Math.max(maxRun, run); } else run = 0;
        }
        assertThat(maxRun).isEqualTo(3);
        assertThat(order.subList(0, 4)).containsExactly(0, 0, 0, 1);
        // and delivery-day work still goes first when there is no starvation risk
        assertThat(order.get(0)).isZero();
    }

    @Test
    void priorityZeroFirstWhenBurstNotExceeded() throws Exception {
        importUsps(db, new ManualClock(T0), 3, "America/Chicago");
        db.update("UPDATE jobs SET priority=0 WHERE shipment_id=3");
        var claimer = new JobClaimer(db, 4);
        Job first = claimer.claim("a", T0, Duration.ofMinutes(2), List.of());
        assertThat(first.shipmentId()).isEqualTo(3);
    }

    // ---- rate limiter / in-flight cap ----

    @Test
    void tokenBucketIsDeterministicWithFakeTime() {
        AtomicLong fake = new AtomicLong();
        var rl = new RateLimiter(10, 1, fake::get, fake::addAndGet);
        long start = fake.get();
        for (int i = 0; i < 11; i++) rl.acquire();
        // 1 burst token + 10 more at 10/s = 1.0 s
        assertThat(fake.get() - start).isBetween(990_000_000L, 1_010_000_000L);
        // idle time refills only up to the burst
        fake.addAndGet(5_000_000_000L);
        long t = fake.get();
        rl.acquire();
        rl.acquire();
        assertThat(fake.get() - t).isBetween(95_000_000L, 105_000_000L);
        assertThat(new RateLimiter(10, 1, fake::get, fake::addAndGet).tryAcquire(0)).isTrue();
    }

    @Test
    void tokenBucketTryAcquireGivesUpWithoutConsuming() {
        AtomicLong fake = new AtomicLong();
        var rl = new RateLimiter(1, 1, fake::get, fake::addAndGet);
        assertThat(rl.tryAcquire(0)).isTrue();
        assertThat(rl.tryAcquire(500_000_000L)).isFalse();   // would need 1 s
        assertThat(rl.tryAcquire(1_000_000_000L)).isTrue();
    }

    @Test
    void rateLimiterBoundsRealRateAcrossThreads() throws Exception {
        var rl = new RateLimiter(200, 1);
        int threads = 8, per = 25; // 200 acquisitions at 200/s -> >= ~0.99 s
        long t0 = System.nanoTime();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) fs.add(ex.submit(() -> { for (int k = 0; k < per; k++) rl.acquire(); }));
        for (var f : fs) f.get(30, TimeUnit.SECONDS);
        ex.shutdown();
        double secs = (System.nanoTime() - t0) / 1e9;
        assertThat(secs).isGreaterThan(0.90);
        assertThat(threads * per / secs).isLessThan(200 * 1.12);
    }

    @Test
    void inFlightCapIsNeverExceededAndPermitsAlwaysReleased() throws Exception {
        var gate = new CarrierGate(3, 100000, 1000);
        var live = new java.util.concurrent.atomic.AtomicInteger();
        var max = new java.util.concurrent.atomic.AtomicInteger();
        ExecutorService ex = Executors.newFixedThreadPool(12);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            fs.add(ex.submit(() -> {
                if (!gate.acquire(Duration.ofSeconds(20))) throw new IllegalStateException("no permit");
                try {
                    max.accumulateAndGet(live.incrementAndGet(), Math::max);
                    Thread.sleep(10);
                    live.decrementAndGet();
                    return null;
                } finally { gate.release(); }
            }));
        }
        for (var f : fs) f.get(60, TimeUnit.SECONDS);
        ex.shutdown();
        assertThat(max.get()).isLessThanOrEqualTo(3).isGreaterThan(1);
        assertThat(gate.peakInFlight()).isLessThanOrEqualTo(3);
        assertThat(gate.currentInFlight()).isZero();
        assertThat(gate.totalRequests()).isEqualTo(60);
    }

    @Test
    void gateGivesUpWhenSaturatedAndLeaksNoPermit() {
        var gate = new CarrierGate(1, 100000, 1000);
        assertThat(gate.acquire(Duration.ofMillis(50))).isTrue();
        assertThat(gate.acquire(Duration.ofMillis(50))).isFalse();
        gate.release();
        assertThat(gate.acquire(Duration.ofMillis(50))).isTrue();
        gate.release();
        assertThat(gate.currentInFlight()).isZero();
    }
}
