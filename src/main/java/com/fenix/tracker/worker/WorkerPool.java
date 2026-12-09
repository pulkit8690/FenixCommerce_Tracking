package com.fenix.tracker.worker;

import com.fenix.tracker.carrier.CarrierClient;
import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.store.*;
import com.fenix.tracker.util.Log;
import com.fenix.tracker.util.Times;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.random.RandomGenerator;

/**
 * A pool of worker threads. Each thread loops: claim one due job atomically, fetch under the shared carrier gate,
 * apply the result transactionally. Construct a new pool on the same database after a restart: the schedule resumes
 * from the persisted next_check_at / jobs.
 */
public final class WorkerPool {
    public record Summary(long completed, long failed, long newEvents, long elapsedMillis) { }

    private final Db db;
    private final Clock clock;
    private final int threads;
    private final String name;
    private final Duration lease;
    private final Duration poll;
    private final Duration jobDeadline;
    private final JobClaimer claimer;
    private final CarrierStateRepo carrierState;
    private final FetchProcessor processor;
    private final CarrierGate gate;
    private final AtomicBoolean stopping = new AtomicBoolean();
    private ExecutorService exec;

    public WorkerPool(Db db, CarrierClient client, CarrierGate gate, AppConfig cfg, Clock clock, int threads, RandomGenerator rnd) {
        this.db = db;
        this.clock = clock;
        this.threads = Math.max(1, threads);
        this.name = "w-" + UUID.randomUUID().toString().substring(0, 8);
        this.lease = cfg.duration("worker.lease_duration");
        this.poll = cfg.duration("worker.poll_interval");
        this.jobDeadline = cfg.duration("worker.job_deadline");
        if (lease.compareTo(jobDeadline) <= 0) {
            Log.warn("worker.lease_duration (%s) should be longer than worker.job_deadline (%s)", lease, jobDeadline);
        }
        this.claimer = new JobClaimer(db, cfg.integer("worker.priority_burst"));
        this.carrierState = new CarrierStateRepo(db);
        this.gate = gate;
        this.processor = new FetchProcessor(db, client, gate, claimer, cfg, clock, rnd);
    }

    public String name() { return name; }
    public CarrierGate gate() { return gate; }
    public FetchProcessor processor() { return processor; }

    /**
     * Startup repair: non-terminal shipments without a job get one (due at their persisted next_check_at);
     * terminal shipments never keep an active job. Returns the number of jobs created.
     */
    public int ensureJobs() {
        Instant now = clock.instant();
        return db.tx(c -> {
            int n;
            try (var ps = c.prepareStatement(
                    "INSERT INTO jobs(shipment_id,carrier,due_at,priority,state,attempts,enqueued_at) "
                            + "SELECT id, carrier, COALESCE(next_check_at, ?), 1, 'PENDING', 0, ? FROM shipments "
                            + "WHERE is_terminal=0 AND id NOT IN (SELECT shipment_id FROM jobs)")) {
                Db.bind(ps, Times.fmt(now), Times.fmt(now));
                n = ps.executeUpdate();
            }
            try (var ps = c.prepareStatement(
                    "UPDATE jobs SET state='DONE', lease_owner=NULL, lease_expires_at=NULL WHERE state<>'DONE' "
                            + "AND shipment_id IN (SELECT id FROM shipments WHERE is_terminal=1)")) {
                ps.executeUpdate();
            }
            return n;
        });
    }

    /** Process everything due now, then return. */
    public Summary runOnce() {
        long t0 = System.nanoTime();
        ensureJobs();
        runThreads(true);
        return summary(t0);
    }

    /** Runs until {@link #stop()} is called. */
    public Summary run() {
        long t0 = System.nanoTime();
        ensureJobs();
        runThreads(false);
        return summary(t0);
    }

    private Summary summary(long t0) {
        return new Summary(processor.completed.get(), processor.failed.get(), processor.newEvents.get(),
                (System.nanoTime() - t0) / 1_000_000);
    }

    private void runThreads(boolean once) {
        exec = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r);
            t.setName("worker-" + t.threadId());
            return t;
        });
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            fs.add(exec.submit(() -> loop(idx, once)));
        }
        for (Future<?> f : fs) {
            try { f.get(); } catch (Exception e) { Log.error("worker thread died: %s", e); }
        }
        exec.shutdown();
    }

    private void loop(int idx, boolean once) {
        String owner = name + "/t" + idx;
        while (!stopping.get()) {
            Job job = null;
            try {
                Instant now = clock.instant();
                job = claimer.claim(owner, now, lease, carrierState.pausedCarriers(now));
                if (job == null) {
                    if (once) return;
                    TimeUnit.MILLISECONDS.sleep(poll.toMillis());
                    continue;
                }
                processor.process(job, owner);
            } catch (InterruptedException e) {
                if (job != null) claimer.release(job, owner);
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                Log.error("job processing crashed: %s", t);
                if (job != null) {
                    try { claimer.release(job, owner); } catch (Throwable ignore) { /* lease will expire */ }
                }
                if (once) return;
            }
        }
    }

    /** Graceful: stop claiming, let in-flight jobs finish (bounded), release any leases still held. */
    public void stop() {
        stopping.set(true);
        ExecutorService e = exec;
        if (e != null) {
            e.shutdown();
            try {
                if (!e.awaitTermination(jobDeadline.toMillis() + 5000, TimeUnit.MILLISECONDS)) e.shutdownNow();
            } catch (InterruptedException ie) {
                e.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        int released = claimer.releaseAll(name);
        if (released > 0) Log.info("released %d leased job(s) on shutdown", released);
    }
}
