package com.fenix.tracker;

import com.fenix.tracker.carrier.CarrierClient;
import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.fake.SyntheticPages;
import com.fenix.tracker.ingest.CsvImporter;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.worker.CarrierGate;
import com.fenix.tracker.worker.WorkerPool;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Shared test fixtures: manual clock, scripted carrier client, DB + import helpers. */
final class Harness {
    private Harness() {}

    static final ZoneId CHI = ZoneId.of("America/Chicago");

    static final class ManualClock extends Clock {
        private final AtomicReference<Instant> now;
        ManualClock(Instant start) { now = new AtomicReference<>(start); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
        void set(Instant i) { now.set(i); }
        void advance(Duration d) { now.updateAndGet(x -> x.plus(d)); }
    }

    /** Scripted client: result per tracking number via function; optional delay; records calls and concurrency. */
    static final class ScriptedClient implements CarrierClient {
        final Function<String, FetchResult> fn;
        final long delayMillis;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger current = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final Map<String, AtomicInteger> perNumber = new ConcurrentHashMap<>();

        ScriptedClient(long delayMillis, Function<String, FetchResult> fn) { this.fn = fn; this.delayMillis = delayMillis; }

        @Override public String carrier() { return "USPS"; }

        @Override
        public FetchResult fetch(String n, Duration deadline) {
            calls.incrementAndGet();
            perNumber.computeIfAbsent(n, k -> new AtomicInteger()).incrementAndGet();
            int c = current.incrementAndGet();
            peak.accumulateAndGet(c, Math::max);
            try {
                if (delayMillis > 0) Thread.sleep(delayMillis);
                return fn.apply(n);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FetchResult.of(Type.NETWORK_ERROR, 0, null, "interrupted");
            } finally {
                current.decrementAndGet();
            }
        }
    }

    static String number(int i) { return String.format("9400100000000000%06d", i); }

    static CarrierClient.FetchResult page(String scenario, String number, LocalDate today) {
        return CarrierClient.FetchResult.ok(200, SyntheticPages.render(SyntheticPages.scenario(scenario, number, today)));
    }

    static AppConfig config(Path dir) {
        return AppConfig.defaults()
                .with("logs.parse_failure_dir", dir.resolve("parse-failures").toString())
                .with("worker.poll_interval", "20ms")
                .with("carrier.usps.rate_per_second", "100000")
                .with("carrier.usps.max_in_flight", "64")
                .with("retry.jitter", "0");
    }

    static void importUsps(Db db, Clock clock, int count, String tz) throws Exception {
        StringBuilder sb = new StringBuilder("carrier,tracking_number,tz\n");
        for (int i = 1; i <= count; i++) sb.append("USPS,").append(number(i)).append(',').append(tz).append('\n');
        new CsvImporter(db, clock).importText(sb.toString(), "t" + count + ".csv", "sha" + count + Math.random(), true);
    }

    static WorkerPool pool(Db db, CarrierClient client, AppConfig cfg, Clock clock, int threads) {
        return new WorkerPool(db, client, new CarrierGate(cfg.integer("carrier.usps.max_in_flight"),
                cfg.dbl("carrier.usps.rate_per_second"), cfg.integer("carrier.usps.burst")), cfg, clock, threads, new Random(7));
    }

    static WorkerPool pool(Db db, CarrierClient client, AppConfig cfg, Clock clock, int threads, CarrierGate gate) {
        return new WorkerPool(db, client, gate, cfg, clock, threads, new Random(7));
    }
}
