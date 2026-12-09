package com.fenix.tracker.worker;

import com.fenix.tracker.carrier.CarrierClient;
import com.fenix.tracker.carrier.CarrierClient.FetchResult;
import com.fenix.tracker.carrier.CarrierClient.Type;
import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.domain.Shipment;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.domain.TrackingSnapshot;
import com.fenix.tracker.schedule.*;
import com.fenix.tracker.store.*;
import com.fenix.tracker.usps.Redactor;
import com.fenix.tracker.usps.UspsPageParser;
import com.fenix.tracker.util.Log;
import com.fenix.tracker.util.Mask;
import com.fenix.tracker.util.Times;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;

/**
 * Processes one claimed job: fetch (under the carrier gate) -> parse -> apply the result in ONE transaction
 * (events INSERT OR IGNORE, shipment update, next_check_at, job completion). Because events are idempotent and the
 * apply is atomic, a crash before commit leaves the job leased (recovered after the lease expires) and a repeat
 * never duplicates scans.
 */
public final class FetchProcessor {
    public enum Result { COMPLETED, FAILED_RETRY, ACCESS_DENIED, TERMINAL_SKIPPED, DEFERRED, LEASE_LOST }

    private final Db db;
    private final CarrierClient client;
    private final CarrierGate gate;
    private final ShipmentRepo shipments;
    private final CarrierStateRepo carrierState;
    private final JobClaimer claimer;
    private final ScheduleConfig sched;
    private final Clock clock;
    private final RandomGenerator rnd;
    private final Duration jobDeadline;
    private final Duration pauseCooldown;
    private final int maxFailures;
    private final Path parseFailureDir;

    public final AtomicLong completed = new AtomicLong();
    public final AtomicLong failed = new AtomicLong();
    public final AtomicLong newEvents = new AtomicLong();

    public FetchProcessor(Db db, CarrierClient client, CarrierGate gate, JobClaimer claimer, AppConfig cfg, Clock clock,
                          RandomGenerator rnd) {
        this.db = db;
        this.client = client;
        this.gate = gate;
        this.claimer = claimer;
        this.shipments = new ShipmentRepo(db);
        this.carrierState = new CarrierStateRepo(db);
        this.sched = ScheduleConfig.from(cfg);
        this.clock = clock;
        this.rnd = rnd;
        this.jobDeadline = cfg.duration("worker.job_deadline");
        this.pauseCooldown = cfg.duration("carrier.usps.pause");
        this.maxFailures = cfg.integer("worker.max_consecutive_failures");
        this.parseFailureDir = cfg.path("logs.parse_failure_dir");
    }

    public Result process(Job job, String owner) {
        Shipment s = shipments.byId(job.shipmentId());
        if (s == null || s.terminal()) {
            db.update("UPDATE jobs SET state='DONE', lease_owner=NULL, lease_expires_at=NULL WHERE id=? AND lease_owner=?", job.id(), owner);
            return Result.TERMINAL_SKIPPED;
        }
        if (carrierState.pausedUntil(job.carrier(), clock.instant()) != null) {
            claimer.release(job, owner);
            return Result.DEFERRED;
        }
        long t0 = System.nanoTime();
        FetchResult fr;
        Instant started;
        if (!gate.acquire(jobDeadline)) {
            claimer.release(job, owner);
            return Result.DEFERRED;
        }
        try {
            started = clock.instant();
            Duration remaining = jobDeadline.minus(Duration.ofNanos(System.nanoTime() - t0));
            if (remaining.compareTo(Duration.ofMillis(200)) < 0) remaining = Duration.ofMillis(200);
            fr = client.fetch(s.trackingNumber(), remaining);
        } catch (RuntimeException e) {
            started = clock.instant();
            fr = FetchResult.of(Type.NETWORK_ERROR, 0, null, e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            gate.release(); // always: a timed-out/failed request must free its permit and the worker
        }
        Instant finished = clock.instant();
        if (Thread.currentThread().isInterrupted()) {
            claimer.release(job, owner);
            return Result.DEFERRED;
        }

        switch (fr.type()) {
            case OK: {
                TrackingSnapshot snap = UspsPageParser.parse(fr.body(), finished);
                switch (snap.kind()) {
                    case OK:
                    case NO_HISTORY:
                        return applySuccess(job, owner, s, snap, fr.httpStatus(), started, finished);
                    case ACCESS_DENIED:
                        return applyDenied(job, owner, s, fr.httpStatus(), started, finished, snap.detail());
                    default: {
                        Path saved = Redactor.saveParseFailure(parseFailureDir, fr.body(), s.trackingNumber(), finished);
                        String d = snap.detail() + (saved != null ? " (redacted copy: " + saved + ")" : "");
                        Log.warn("PARSE_ERROR for %s: %s", Mask.tracking(s.trackingNumber()), snap.detail());
                        return applyFailure(job, owner, s, "PARSE_ERROR", fr.httpStatus(), null, started, finished, d);
                    }
                }
            }
            case ACCESS_DENIED:
                return applyDenied(job, owner, s, fr.httpStatus(), started, finished, fr.detail());
            case RATE_LIMITED:
                return applyFailure(job, owner, s, "RATE_LIMITED", fr.httpStatus(), fr.retryAfter(), started, finished, fr.detail());
            case TIMEOUT:
                return applyFailure(job, owner, s, "TIMEOUT", fr.httpStatus(), fr.retryAfter(), started, finished, fr.detail());
            default:
                return applyFailure(job, owner, s, "NETWORK_ERROR", fr.httpStatus(), fr.retryAfter(), started, finished, fr.detail());
        }
    }

    // ------------------------------------------------------------------ success

    private Result applySuccess(Job job, String owner, Shipment s, TrackingSnapshot snap, int http, Instant started, Instant finished) {
        return db.tx(c -> {
            if (!holdsLease(c, job.id(), owner)) return Result.LEASE_LOST;
            String outcome = snap.kind() == TrackingSnapshot.Kind.OK ? "OK" : "NO_HISTORY";
            long fetchId = insertFetch(c, s.id(), job.dueAt(), started, finished, http, outcome, 0, snap.detail(), owner);
            int added = EventRepo.insertAll(c, s.id(), snap.scans(), finished, fetchId);
            try (PreparedStatement ps = c.prepareStatement("UPDATE fetches SET new_events_count=? WHERE id=?")) {
                Db.bind(ps, added, fetchId);
                ps.executeUpdate();
            }
            List<ScanView> views = EventRepo.views(c, s.id());
            boolean hadEvents = views.size() > added; // some events were stored before this page
            Status status;
            String statusRaw;
            java.time.LocalDate expected;
            String expectedRaw;
            if (snap.kind() == TrackingSnapshot.Kind.NO_HISTORY && (hadEvents || s.status() != Status.UNKNOWN)) {
                // a page without history never overwrites what we already know
                status = s.status();
                statusRaw = s.statusRawText();
                expected = s.expectedDeliveryDate();
                expectedRaw = s.expectedDeliveryRawText();
            } else {
                status = snap.status();
                statusRaw = snap.statusRaw();
                expected = snap.expectedDate();
                expectedRaw = snap.expectedRaw();
            }
            var zone = TimezoneResolver.resolve(s, sched).zone();
            Decision d = NextCheckCalculator.compute(
                    new NextCheckCalculator.Input(status, expected, views, finished, zone), finished, sched);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE shipments SET current_status=?, status_raw_text=?, expected_delivery_date=?, expected_delivery_raw_text=?, "
                            + "is_terminal=?, last_check_at=?, last_success_at=?, consecutive_failures=0, next_check_at=?, schedule_reason=?, "
                            + "updated_at=? WHERE id=?")) {
                Db.bind(ps, status.name(), statusRaw, expected == null ? null : expected.toString(), expectedRaw, d.terminal(),
                        Times.fmt(finished), Times.fmt(finished), Times.fmt(d.nextCheckAt()), d.reason(), Times.fmt(finished), s.id());
                ps.executeUpdate();
            }
            if (d.terminal()) {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE jobs SET state='DONE', lease_owner=NULL, lease_expires_at=NULL, request_started_at=?, last_error=NULL WHERE id=?")) {
                    Db.bind(ps, Times.fmt(started), job.id());
                    ps.executeUpdate();
                }
            } else {
                completeJob(c, job, d.nextCheckAt(), d.priority(), started, finished);
            }
            completed.incrementAndGet();
            newEvents.addAndGet(added);
            Log.debug("shipment %d (%s) %s: +%d events, next=%s (%s)", s.id(), Mask.tracking(s.trackingNumber()), status, added,
                    Times.fmt(d.nextCheckAt()), d.reason());
            return Result.COMPLETED;
        });
    }

    // ------------------------------------------------------------------ failure

    private Result applyFailure(Job job, String owner, Shipment s, String outcome, int http, Duration retryAfter, Instant started,
                                Instant finished, String detail) {
        return db.tx(c -> {
            if (!holdsLease(c, job.id(), owner)) return Result.LEASE_LOST;
            insertFetch(c, s.id(), job.dueAt(), started, finished, http, outcome, 0, detail, owner);
            int failures = s.consecutiveFailures() + 1;
            // the "normal" cadence computed from the last good state; retries are never later than it
            var zone = TimezoneResolver.resolve(s, sched).zone();
            List<ScanView> views = EventRepo.views(c, s.id());
            Decision normal = NextCheckCalculator.compute(
                    new NextCheckCalculator.Input(s.status(), s.expectedDeliveryDate(), views, s.lastSuccessAt(), zone), finished, sched);
            RetryPolicy.Retry r = RetryPolicy.retryAt(finished, failures, retryAfter, normal.nextCheckAt(), sched, rnd);
            boolean giveUp = failures >= maxFailures;
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE shipments SET last_check_at=?, last_error=?, last_error_at=?, consecutive_failures=?, next_check_at=?, "
                            + "schedule_reason=?, updated_at=? WHERE id=?")) {
                Db.bind(ps, Times.fmt(finished), outcome + (detail == null ? "" : ": " + detail), Times.fmt(finished), failures,
                        giveUp ? null : Times.fmt(r.at()), giveUp ? "GAVE_UP_AFTER_" + failures + "_FAILURES" : r.reason(),
                        Times.fmt(finished), s.id());
                ps.executeUpdate();
            }
            if (giveUp) {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE jobs SET state='FAILED', lease_owner=NULL, lease_expires_at=NULL, last_error=?, request_started_at=? WHERE id=?")) {
                    Db.bind(ps, outcome + ": " + detail, Times.fmt(started), job.id());
                    ps.executeUpdate();
                }
            } else {
                completeJob(c, job, r.at(), normal.priority(), started, finished);
                try (PreparedStatement ps = c.prepareStatement("UPDATE jobs SET last_error=? WHERE id=?")) {
                    Db.bind(ps, outcome + (detail == null ? "" : ": " + detail), job.id());
                    ps.executeUpdate();
                }
            }
            if ("RATE_LIMITED".equals(outcome) && retryAfter != null) {
                Duration p = retryAfter.compareTo(pauseCooldown) > 0 ? pauseCooldown : retryAfter;
                CarrierStateRepo.pause(c, job.carrier(), finished.plus(p), "HTTP 429 Retry-After " + retryAfter.toSeconds() + "s");
            }
            failed.incrementAndGet();
            Log.warn("fetch failed for %s: %s (%s); retry at %s [%s]", Mask.tracking(s.trackingNumber()), outcome, detail,
                    giveUp ? "never (gave up)" : Times.fmt(r.at()), r.reason());
            return Result.FAILED_RETRY;
        });
    }

    private Result applyDenied(Job job, String owner, Shipment s, int http, Instant started, Instant finished, String detail) {
        return db.tx(c -> {
            if (!holdsLease(c, job.id(), owner)) return Result.LEASE_LOST;
            insertFetch(c, s.id(), job.dueAt(), started, finished, http, "ACCESS_DENIED", 0, detail, owner);
            Instant until = finished.plus(pauseCooldown);
            CarrierStateRepo.pause(c, job.carrier(), until, "ACCESS_DENIED: " + detail);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE shipments SET last_check_at=?, last_error=?, last_error_at=?, updated_at=? WHERE id=?")) {
                Db.bind(ps, Times.fmt(finished), "ACCESS_DENIED: " + detail, Times.fmt(finished), Times.fmt(finished), s.id());
                ps.executeUpdate();
            }
            // not lost: back to PENDING with the same due time; the pause keeps every thread away until `until`
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE jobs SET state='PENDING', lease_owner=NULL, lease_expires_at=NULL, last_error=? WHERE id=?")) {
                Db.bind(ps, "ACCESS_DENIED: " + detail, job.id());
                ps.executeUpdate();
            }
            Log.warn("ACCESS DENIED by %s (%s): pausing carrier until %s; job kept", job.carrier(), detail, Times.fmt(until));
            return Result.ACCESS_DENIED;
        });
    }

    // ------------------------------------------------------------------ helpers

    private static boolean holdsLease(Connection c, long jobId, String owner) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM jobs WHERE id=? AND state='LEASED' AND lease_owner=?")) {
            Db.bind(ps, jobId, owner);
            try (var rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    private static long insertFetch(Connection c, long shipmentId, Instant due, Instant started, Instant finished, int http,
                                    String outcome, int newEvents, String detail, String worker) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO fetches(shipment_id,due_at,started_at,finished_at,http_status,outcome,new_events_count,error_detail,worker_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            Db.bind(ps, shipmentId, Times.fmt(due), Times.fmt(started), Times.fmt(finished), http == 0 ? null : http, outcome,
                    newEvents, detail, worker);
            ps.executeUpdate();
            try (var rs = ps.getGeneratedKeys()) { rs.next(); return rs.getLong(1); }
        }
    }

    private static void completeJob(Connection c, Job job, Instant dueAt, int priority, Instant started, Instant now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE jobs SET state='PENDING', due_at=?, priority=?, lease_owner=NULL, lease_expires_at=NULL, attempts=0, "
                        + "enqueued_at=?, request_started_at=?, last_error=NULL WHERE id=?")) {
            Db.bind(ps, Times.fmt(dueAt), priority, Times.fmt(now), Times.fmt(started), job.id());
            ps.executeUpdate();
        }
    }
}
