package com.fenix.tracker;

import com.fenix.tracker.carrier.CarrierClient.FetchResult;
import com.fenix.tracker.carrier.CarrierClient.Type;
import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.domain.Shipment;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.store.*;
import com.fenix.tracker.worker.CarrierGate;
import com.fenix.tracker.worker.JobClaimer;
import com.fenix.tracker.worker.WorkerPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicReference;

import static com.fenix.tracker.Harness.*;
import static org.assertj.core.api.Assertions.assertThat;

/** End-to-end behaviour of fetch -> parse -> store -> schedule with scripted carrier responses (no network, fake clock). */
class WorkerFlowTest {
    @TempDir Path dir;
    Db db;
    AppConfig cfg;
    ManualClock clock;
    ShipmentRepo shipments;
    EventRepo events;
    static final Instant T0 = Instant.parse("2025-10-07T15:00:00Z"); // 10:00 in Chicago
    static final LocalDate TODAY = LocalDate.of(2025, 10, 7);

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("t.db"), Duration.ofSeconds(10));
        cfg = config(dir);
        clock = new ManualClock(T0);
        shipments = new ShipmentRepo(db);
        events = new EventRepo(db);
        importUsps(db, clock, 1, "America/Chicago");
    }

    @AfterEach
    void tearDown() { db.close(); }

    Shipment s() { return shipments.byId(1); }

    WorkerPool newPool(ScriptedClient c) { return pool(db, c, cfg, clock, 2); }

    @Test
    void repeatedPageAddsZeroEventsAndLateOlderScanIsInserted() {
        AtomicReference<String> scenario = new AtomicReference<>("late_scan_v1");
        var client = new ScriptedClient(0, n -> page(scenario.get(), n, TODAY));
        newPool(client).runOnce();
        assertThat(events.count(1)).isEqualTo(5);
        assertThat(s().status()).isEqualTo(Status.IN_TRANSIT);
        long first = db.count("SELECT new_events_count FROM fetches ORDER BY id LIMIT 1");
        assertThat(first).isEqualTo(5);

        // same page again -> zero new events
        clock.advance(Duration.ofHours(7));
        newPool(client).runOnce();
        assertThat(events.count(1)).isEqualTo(5);
        assertThat(db.count("SELECT new_events_count FROM fetches ORDER BY id DESC LIMIT 1")).isZero();

        // page with an extra scan OLDER than the newest stored one -> still inserted
        scenario.set("late_scan_v2");
        clock.advance(Duration.ofHours(7));
        newPool(client).runOnce();
        assertThat(events.count(1)).isEqualTo(6);
        assertThat(db.count("SELECT new_events_count FROM fetches ORDER BY id DESC LIMIT 1")).isEqualTo(1);
        assertThat(db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id,event_key HAVING COUNT(*)>1)")).isZero();
        // retrieval time is separate from scan time and stored UTC
        assertThat(db.str("SELECT first_seen_at FROM scan_events WHERE description_raw='Processed Through Facility'"))
                .isEqualTo("2025-10-08T05:00:00.000Z");
        assertThat(db.str("SELECT scan_tz_status FROM scan_events LIMIT 1")).isEqualTo("UNKNOWN");
        assertThat(db.str("SELECT scan_timezone FROM scan_events LIMIT 1")).isNull();
    }

    @Test
    void parseErrorKeepsPriorScansAndBacksOff() {
        AtomicReference<String> scenario = new AtomicReference<>("in_transit_expected");
        var client = new ScriptedClient(0, n -> page(scenario.get(), n, TODAY));
        newPool(client).runOnce();
        assertThat(events.count(1)).isEqualTo(5);
        Status before = s().status();

        scenario.set("changed_layout");
        clock.advance(Duration.ofHours(7));
        newPool(client).runOnce();
        assertThat(events.count(1)).isEqualTo(5);                        // untouched
        assertThat(s().status()).isEqualTo(before);
        assertThat(s().consecutiveFailures()).isEqualTo(1);
        assertThat(s().lastError()).contains("PARSE_ERROR");
        assertThat(db.str("SELECT outcome FROM fetches ORDER BY id DESC LIMIT 1")).isEqualTo("PARSE_ERROR");
        assertThat(s().nextCheckAt()).isAfter(clock.instant());
        assertThat(s().nextCheckAt()).isBeforeOrEqualTo(clock.instant().plus(Duration.ofMinutes(2))); // retry base 1m (+jitter 0)
        assertThat(Files.exists(dir.resolve("parse-failures"))).isTrue();   // redacted copy saved

        // recovers once the page is parsable again
        scenario.set("in_transit_expected");
        clock.advance(Duration.ofMinutes(5));
        newPool(client).runOnce();
        assertThat(s().consecutiveFailures()).isZero();
        assertThat(events.count(1)).isEqualTo(5);
    }

    @Test
    void noHistoryIsNotAnErrorAndKeepsPriorScans() {
        AtomicReference<String> scenario = new AtomicReference<>("in_transit_expected");
        var client = new ScriptedClient(0, n -> page(scenario.get(), n, TODAY));
        newPool(client).runOnce();
        scenario.set("no_history");
        clock.advance(Duration.ofHours(7));
        newPool(client).runOnce();
        assertThat(events.count(1)).isEqualTo(5);
        assertThat(s().status()).isEqualTo(Status.IN_TRANSIT);          // prior knowledge kept
        assertThat(s().consecutiveFailures()).isZero();
        assertThat(db.str("SELECT outcome FROM fetches ORDER BY id DESC LIMIT 1")).isEqualTo("NO_HISTORY");
        assertThat(s().scheduleReason()).isIn("SIX_HOUR", "START_OF_DELIVERY_DAY");
    }

    @Test
    void freshShipmentWithLabelCreatedPageIsPreTransitScheduledNormally() {
        var client = new ScriptedClient(0, n -> page("no_history", n, TODAY));
        newPool(client).runOnce();
        assertThat(s().status()).isEqualTo(Status.PRE_TRANSIT);
        assertThat(events.count(1)).isZero();
        assertThat(s().nextCheckAt()).isEqualTo(T0.plus(Duration.ofHours(6)));
        assertThat(s().scheduleReason()).isEqualTo("SIX_HOUR");
        assertThat(s().lastSuccessAt()).isEqualTo(T0);
    }

    @Test
    void deliveredIsTerminalSurvivesRestartAndIsNeverRequeued() {
        AtomicReference<String> scenario = new AtomicReference<>("out_for_delivery");
        var client = new ScriptedClient(0, n -> page(scenario.get(), n, TODAY));
        newPool(client).runOnce();
        assertThat(s().status()).isEqualTo(Status.OUT_FOR_DELIVERY);
        assertThat(s().scheduleReason()).isEqualTo("OFD_30_MIN");
        assertThat(s().nextCheckAt()).isEqualTo(T0.plus(Duration.ofMinutes(30)));

        scenario.set("delivered");
        clock.advance(Duration.ofMinutes(30));
        newPool(client).runOnce();
        assertThat(s().terminal()).isTrue();
        assertThat(s().status()).isEqualTo(Status.DELIVERED);
        assertThat(s().nextCheckAt()).isNull();
        assertThat(s().scheduleReason()).isEqualTo("TERMINAL");
        assertThat(db.str("SELECT state FROM jobs WHERE shipment_id=1")).isEqualTo("DONE");
        long ev = events.count(1);
        int calls = client.calls.get();

        // "restart": brand-new Db handle + pool far in the future: nothing is fetched, nothing queued
        db.close();
        db = new Db(dir.resolve("t.db"), Duration.ofSeconds(10));
        shipments = new ShipmentRepo(db);
        events = new EventRepo(db);
        clock.advance(Duration.ofDays(3));
        var pool = newPool(client);
        assertThat(pool.ensureJobs()).isZero();
        pool.runOnce();
        assertThat(client.calls.get()).isEqualTo(calls);
        assertThat(s().status()).isEqualTo(Status.DELIVERED);
        assertThat(events.count(1)).isEqualTo(ev);
        assertThat(db.str("SELECT state FROM jobs WHERE shipment_id=1")).isEqualTo("DONE");
    }

    @Test
    void restartResumesFromPersistedNextCheck() {
        var client = new ScriptedClient(0, n -> page("in_transit_expected", n, TODAY));
        newPool(client).runOnce();
        Instant next = s().nextCheckAt();
        assertThat(next).isEqualTo(T0.plus(Duration.ofHours(6)));
        assertThat(client.calls.get()).isEqualTo(1);

        db.close();
        db = new Db(dir.resolve("t.db"), Duration.ofSeconds(10)); // new process, same file
        shipments = new ShipmentRepo(db);
        clock.set(next.minusSeconds(1));
        newPool(client).runOnce();
        assertThat(client.calls.get()).isEqualTo(1);                // not due yet
        clock.set(next);
        newPool(client).runOnce();
        assertThat(client.calls.get()).isEqualTo(2);                // due exactly at the persisted time
    }

    @Test
    void accessDeniedPausesCarrierKeepsJobsAndResumesAfterCooldown() throws Exception {
        importUsps(db, clock, 4, "America/Chicago"); // adds 2..4 (1 exists)
        var client = new ScriptedClient(0, n -> new FetchResult(Type.ACCESS_DENIED, 403, null, null, "HTTP 403"));
        var pool = pool(db, client, cfg, clock, 1);
        pool.runOnce();
        assertThat(client.calls.get()).isEqualTo(1);               // one request, then every thread stops fetching
        assertThat(new CarrierStateRepo(db).pausedUntil("USPS", clock.instant())).isEqualTo(T0.plus(Duration.ofMinutes(30)));
        assertThat(db.count("SELECT COUNT(*) FROM jobs WHERE state='PENDING'")).isEqualTo(4);  // nothing lost
        assertThat(db.str("SELECT outcome FROM fetches")).isEqualTo("ACCESS_DENIED");

        // still paused 10 min later: nothing fetched even though everything is due
        clock.advance(Duration.ofMinutes(10));
        newPool(client).runOnce();
        assertThat(client.calls.get()).isEqualTo(1);

        // pause persists in the DB (survives restart) and ends after the cool-down
        clock.advance(Duration.ofMinutes(21));
        var ok = new ScriptedClient(0, n -> page("in_transit_expected", n, TODAY));
        newPool(ok).runOnce();
        assertThat(ok.calls.get()).isEqualTo(4);
        assertThat(db.count("SELECT COUNT(*) FROM shipments WHERE last_success_at IS NOT NULL")).isEqualTo(4);
    }

    @Test
    void rateLimitedHonoursRetryAfterAndPausesCarrier() {
        var client = new ScriptedClient(0, n -> FetchResult.of(Type.RATE_LIMITED, 429, Duration.ofMinutes(12), "HTTP 429"));
        newPool(client).runOnce();
        assertThat(s().nextCheckAt()).isEqualTo(T0.plus(Duration.ofMinutes(12)));
        assertThat(s().scheduleReason()).isEqualTo("RETRY_AFTER");
        assertThat(db.str("SELECT outcome FROM fetches")).isEqualTo("RATE_LIMITED");
        assertThat(new CarrierStateRepo(db).pausedUntil("USPS", clock.instant())).isEqualTo(T0.plus(Duration.ofMinutes(12)));
    }

    @Test
    void timeoutIsRecordedReleasesPermitAndRetriesWithBackoff() {
        var gate = new CarrierGate(2, 1000, 1);
        var client = new ScriptedClient(0, n -> FetchResult.of(Type.TIMEOUT, 0, null, "deadline exceeded"));
        pool(db, client, cfg, clock, 1, gate).runOnce();
        assertThat(db.str("SELECT outcome FROM fetches")).isEqualTo("TIMEOUT");
        assertThat(gate.currentInFlight()).isZero();
        assertThat(s().consecutiveFailures()).isEqualTo(1);
        assertThat(s().nextCheckAt()).isEqualTo(T0.plus(Duration.ofMinutes(1)));
        assertThat(db.str("SELECT state FROM jobs")).isEqualTo("PENDING");
        // second failure doubles the delay
        clock.advance(Duration.ofMinutes(1));
        pool(db, client, cfg, clock, 1, gate).runOnce();
        assertThat(s().consecutiveFailures()).isEqualTo(2);
        assertThat(s().nextCheckAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(2)));
        // and a clientthat throws still releases the permit
        var boom = new ScriptedClient(0, n -> { throw new IllegalStateException("boom"); });
        clock.advance(Duration.ofMinutes(2));
        pool(db, boom, cfg, clock, 1, gate).runOnce();
        assertThat(gate.currentInFlight()).isZero();
        assertThat(s().consecutiveFailures()).isEqualTo(3);
    }

    @Test
    void crashedWorkerLeaseIsRecoveredWithoutDuplicatingScans() {
        // worker A claims the job, then "crashes" (never applies anything)
        var claimer = new JobClaimer(db, 4);
        var claimed = claimer.claim("dead-worker/t0", clock.instant(), Duration.ofMinutes(2), java.util.List.of());
        assertThat(claimed).isNotNull();
        assertThat(db.str("SELECT state FROM jobs")).isEqualTo("LEASED");

        var client = new ScriptedClient(0, n -> page("in_transit_expected", n, TODAY));
        newPool(client).runOnce();                                   // lease still valid -> not claimable
        assertThat(client.calls.get()).isZero();

        clock.advance(Duration.ofMinutes(3));                        // lease expired
        newPool(client).runOnce();
        assertThat(client.calls.get()).isEqualTo(1);
        assertThat(events.count(1)).isEqualTo(5);
        assertThat(db.str("SELECT lease_owner FROM jobs")).isNull();

        // the "dead" worker wakes up and tries to apply late: it no longer holds the lease -> ignored
        var late = new com.fenix.tracker.worker.FetchProcessor(db, client, new CarrierGate(1, 1000, 1), claimer, cfg, clock, new java.util.Random(1));
        var res = late.process(claimed, "dead-worker/t0");
        assertThat(res).isIn(com.fenix.tracker.worker.FetchProcessor.Result.LEASE_LOST, com.fenix.tracker.worker.FetchProcessor.Result.DEFERRED);
        assertThat(events.count(1)).isEqualTo(5);
        assertThat(db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id,event_key HAVING COUNT(*)>1)")).isZero();
    }
}
