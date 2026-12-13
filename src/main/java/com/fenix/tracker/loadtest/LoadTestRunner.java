package com.fenix.tracker.loadtest;

import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.fake.FakeUspsServer;
import com.fenix.tracker.ingest.CsvImporter;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.store.Reconciler;
import com.fenix.tracker.util.Log;
import com.fenix.tracker.util.MutableClock;
import com.fenix.tracker.util.Times;
import com.fenix.tracker.worker.CarrierGate;
import com.fenix.tracker.worker.WorkerPool;
import com.fenix.tracker.worker.Wiring;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Generates synthetic shipments, runs the worker against the fake server and measures the result. */
public final class LoadTestRunner {
    public record Params(int count, long serverDelayMs, int maxInFlight, double ratePerSecond, int burst, Path outDir,
                         AppConfig base) { }

    public record Check(String name, boolean pass, String detail) { }

    public record RunResult(String label, int threads, int count, long elapsedMs, double shipmentsPerMinute,
                            long completed, long fetches, long failedFetches, long peakServerConcurrency, int peakClientInFlight,
                            double maxRequestsPerSecond, double p50DelayMs, double p95DelayMs, double maxDelayMs,
                            Map<String, Object> serverStats, List<Check> checks) {
        public boolean pass() { return checks.stream().allMatch(Check::pass); }
    }

    public record ChaosResult(int count, double killAtFraction, long completedAtKill, long leasedAtKill, long pendingNeverFetchedAtKill,
                              long fetchesBeforeKill, long finalCompleted, long failedAttempts, long retriedShipments,
                              long duplicateGroups, long elapsedMs, Map<String, Object> serverStats, Reconciler.Report reconcile,
                              List<String> commands, List<Check> checks) {
        public boolean pass() { return checks.stream().allMatch(Check::pass); }
    }

    private final Params p;

    public LoadTestRunner(Params p) { this.p = p; }

    // ------------------------------------------------------------------ throughput runs

    public RunResult runThroughput(String label, int threads, FakeUspsServer server) throws Exception {
        Files.createDirectories(p.outDir());
        Path dbFile = p.outDir().resolve("run-" + label + ".db");
        deleteDb(dbFile);                                   // fresh database for every run
        AppConfig cfg = runConfig(dbFile);
        server.opt.delayMs = p.serverDelayMs();
        server.opt.error503 = 0;
        server.opt.error500 = 0;
        Log.quiet = true;
        try (Db db = new Db(dbFile, cfg.duration("sqlite.busy_timeout"))) {
            seed(db, p.count());
            server.reset();
            CarrierGate gate = Wiring.gate(cfg);
            var client = Wiring.client(cfg, Clock.systemUTC(), null, server.trackUrl());
            var pool = new WorkerPool(db, client, gate, cfg, Clock.systemUTC(), threads, new Random(1));
            long t0 = System.nanoTime();
            pool.runOnce();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            Map<String, Object> st = server.stats();

            long completed = db.count("SELECT COUNT(*) FROM shipments WHERE last_success_at IS NOT NULL");
            long fetches = db.count("SELECT COUNT(*) FROM fetches");
            long failed = db.count("SELECT COUNT(*) FROM fetches WHERE outcome NOT IN ('OK','NO_HISTORY')");
            List<Double> delays = db.query("SELECT started_at, due_at FROM fetches", rs ->
                    (double) Duration.between(Times.parse(rs.getString(2)), Times.parse(rs.getString(1))).toMillis());
            delays.sort(Double::compare);
            double p50 = pct(delays, 0.50), p95 = pct(delays, 0.95), max = delays.isEmpty() ? 0 : delays.get(delays.size() - 1);
            long peakServer = ((Number) st.get("peakConcurrent")).longValue();
            double maxWin = ((Number) st.get("maxRequestsInAnyOneSecond")).doubleValue();

            List<Check> checks = new ArrayList<>();
            checks.add(new Check("all shipments accounted for (completed == count)", completed == p.count(), completed + "/" + p.count()));
            checks.add(new Check("no failed fetches in the clean run", failed == 0, failed + " failed"));
            checks.add(new Check("peak server concurrency <= max_in_flight cap", peakServer <= p.maxInFlight(), peakServer + " <= " + p.maxInFlight()));
            checks.add(new Check("client-side peak in-flight <= cap", gate.peakInFlight() <= p.maxInFlight(), gate.peakInFlight() + " <= " + p.maxInFlight()));
            double allowed = p.ratePerSecond() * 1.10 + p.burst();
            checks.add(new Check("request rate within configured limit (+10% tolerance +burst)", maxWin <= allowed,
                    "max in any 1 s window = " + (long) maxWin + " <= " + String.format("%.0f", allowed) + " (limit " + p.ratePerSecond() + "/s)"));
            checks.add(new Check("no shipment fetched more than once", ((Number) st.get("numbersRequestedMoreThanOnce")).longValue() == 0
                    && ((Number) st.get("totalRequests")).longValue() == p.count(), st.get("totalRequests") + " requests, " + st.get("numbersRequestedMoreThanOnce") + " repeated numbers"));
            if (threads > 1) checks.add(new Check("requests overlap (peak simultaneous > 1)", peakServer > 1, "peak = " + peakServer));
            return new RunResult(label, threads, p.count(), elapsedMs, completed * 60000.0 / Math.max(1, elapsedMs), completed, fetches,
                    failed, peakServer, gate.peakInFlight(), maxWin, p50, p95, max, st, checks);
        }
    }

    // ------------------------------------------------------------------ chaos run (separate OS processes)

    public ChaosResult runChaos(FakeUspsServer server, Path jar, int threads, double errorRate, double killAt) throws Exception {
        Files.createDirectories(p.outDir());
        Path dbFile = p.outDir().resolve("run-chaos.db");
        deleteDb(dbFile);
        AppConfig cfg = runConfig(dbFile);
        server.opt.delayMs = p.serverDelayMs();
        server.opt.error503 = errorRate;
        Log.quiet = true;
        List<String> cmd = workerCommand(jar, dbFile, server.trackUrl(), threads);
        List<String> printed = new ArrayList<>();
        long t0 = System.nanoTime();
        try (Db db = new Db(dbFile, cfg.duration("sqlite.busy_timeout"))) {
            seed(db, p.count());
            server.reset();
            printed.add("worker #1: " + String.join(" ", cmd));
            Process w1 = start(cmd, p.outDir().resolve("chaos-worker-1.log"));
            long target = (long) (p.count() * killAt);
            long deadline = System.nanoTime() + Duration.ofMinutes(15).toNanos();
            while (done(db) < target) {
                if (System.nanoTime() > deadline) { w1.destroyForcibly(); throw new IllegalStateException("worker #1 did not reach kill point"); }
                if (!w1.isAlive()) throw new IllegalStateException("worker #1 exited early; see chaos-worker-1.log");
                Thread.sleep(100);
            }
            w1.destroyForcibly();                              // hard kill: no shutdown hook, leases stay LEASED
            w1.waitFor();
            long completedAtKill = done(db);
            long leased = db.count("SELECT COUNT(*) FROM jobs WHERE state='LEASED'");
            long never = db.count("SELECT COUNT(*) FROM shipments WHERE last_success_at IS NULL");
            long fetchesBefore = db.count("SELECT COUNT(*) FROM fetches");
            printed.add("worker #1 killed forcibly (Process.destroyForcibly) with " + completedAtKill + " done, " + leased + " jobs still LEASED");

            printed.add("worker #2: " + String.join(" ", cmd));
            Process w2 = start(cmd, p.outDir().resolve("chaos-worker-2.log"));
            deadline = System.nanoTime() + Duration.ofMinutes(20).toNanos();
            while (done(db) < p.count()) {
                if (System.nanoTime() > deadline) { w2.destroyForcibly(); throw new IllegalStateException("worker #2 did not finish"); }
                if (!w2.isAlive()) throw new IllegalStateException("worker #2 exited early; see chaos-worker-2.log");
                Thread.sleep(250);
            }
            w2.destroyForcibly();
            w2.waitFor();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            printed.add("reconcile: java -jar tracker.jar --db " + dbFile + " reconcile");
            Reconciler.Report rep = new Reconciler(db).run(Instant.now());
            long dup = db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id,event_key HAVING COUNT(*)>1)");
            long failedAttempts = db.count("SELECT COUNT(*) FROM fetches WHERE outcome NOT IN ('OK','NO_HISTORY')");
            long failedShipments = db.count("SELECT COUNT(DISTINCT shipment_id) FROM fetches WHERE outcome NOT IN ('OK','NO_HISTORY')");
            long failedNeverRecovered = db.count("SELECT COUNT(*) FROM (SELECT DISTINCT shipment_id FROM fetches WHERE outcome NOT IN ('OK','NO_HISTORY')) f "
                    + "WHERE NOT EXISTS (SELECT 1 FROM fetches o WHERE o.shipment_id=f.shipment_id AND o.outcome='OK')");
            long events = db.count("SELECT COUNT(*) FROM scan_events");
            long finalDone = done(db);
            Map<String, Object> st = server.stats();

            List<Check> checks = new ArrayList<>();
            checks.add(new Check("worker #1 was killed mid-batch (not finished)", completedAtKill >= target && completedAtKill < p.count(),
                    completedAtKill + " of " + p.count() + " done at kill"));
            checks.add(new Check("killed worker left leased jobs that another worker recovered", leased > 0, leased + " leased at kill"));
            checks.add(new Check("all inputs accounted for after recovery (completed == count)", finalDone == p.count(), finalDone + "/" + p.count()));
            checks.add(new Check("server really injected temporary errors", ((Number) st.get("injected503")).longValue() > 0, st.get("injected503") + " x HTTP 503"));
            checks.add(new Check("failed attempts were retried to success", failedAttempts > 0 && failedNeverRecovered == 0,
                    failedAttempts + " failed attempts on " + failedShipments + " shipments; " + failedNeverRecovered + " never recovered"));
            checks.add(new Check("zero duplicate scan events", dup == 0, dup + " duplicate groups, " + events + " events (expected " + 5L * p.count() + ")"));
            checks.add(new Check("events == 5 per shipment (no loss)", events == 5L * p.count(), events + ""));
            checks.add(new Check("reconcile PASS", rep.pass(), rep.checks().stream().filter(Reconciler.Check::failed).map(Reconciler.Check::name).toList().toString()));
            return new ChaosResult(p.count(), killAt, completedAtKill, leased, never, fetchesBefore, finalDone, failedAttempts, failedShipments,
                    dup, elapsedMs, st, rep, printed, checks);
        }
    }

    private List<String> workerCommand(Path jar, Path dbFile, String url, int threads) {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> c = new ArrayList<>(List.of(java, "-jar", jar.toAbsolutePath().toString(), "-q", "--db", dbFile.toAbsolutePath().toString(),
                "--set", "worker.lease_duration=15s", "--set", "worker.job_deadline=8s", "--set", "retry.base=1s", "--set", "retry.max=5s",
                "--set", "usps.request_timeout=6s",
                "worker", "--threads", String.valueOf(threads), "--base-url", url,
                "--max-in-flight", String.valueOf(p.maxInFlight()), "--rate", String.valueOf(p.ratePerSecond())));
        return c;
    }

    private static Process start(List<String> cmd, Path log) throws IOException {
        File f = log.toFile();
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(f).start();
    }

    private static long done(Db db) { return db.count("SELECT COUNT(*) FROM shipments WHERE last_success_at IS NOT NULL"); }

    // ------------------------------------------------------------------ helpers

    private AppConfig runConfig(Path dbFile) {
        return p.base().copy().with("db.path", dbFile.toString())
                .with("carrier.usps.max_in_flight", String.valueOf(p.maxInFlight()))
                .with("carrier.usps.rate_per_second", String.valueOf(p.ratePerSecond()))
                .with("carrier.usps.burst", String.valueOf(p.burst()))
                .with("logs.parse_failure_dir", p.outDir().resolve("parse-failures").toString());
    }

    /** Creates N distinct SYNTHETIC USPS numbers (9400100000000000 + 6-digit counter) all due at the same instant. */
    static void seed(Db db, int count) throws Exception {
        StringBuilder sb = new StringBuilder("carrier,tracking_number,destination_timezone\n");
        for (int i = 1; i <= count; i++) sb.append("USPS,").append(String.format("9400100000000000%06d", i)).append(",America/Chicago\n");
        new CsvImporter(db, new MutableClock(Instant.now())).importText(sb.toString(), "loadtest.csv", "loadtest-" + System.nanoTime(), true);
    }

    static void deleteDb(Path db) throws IOException {
        for (String suffix : List.of("", "-wal", "-shm")) Files.deleteIfExists(Path.of(db.toString() + suffix));
    }

    static double pct(List<Double> sorted, double q) {
        if (sorted.isEmpty()) return 0;
        int idx = (int) Math.ceil(q * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
    }

    public static Map<String, Object> machine() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " (" + System.getProperty("os.arch") + ")");
        m.put("cpu", cpuModel());
        m.put("logicalCores", Runtime.getRuntime().availableProcessors());
        long ram = -1;
        try {
            var os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            ram = os.getTotalMemorySize();
        } catch (Throwable ignore) { /* not available */ }
        m.put("ramGiB", ram < 0 ? "unknown" : String.format("%.1f", ram / 1024.0 / 1024 / 1024));
        m.put("java", System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")");
        return m;
    }

    private static String cpuModel() {
        String env = System.getenv("PROCESSOR_IDENTIFIER");
        try {
            Path cpu = Path.of("/proc/cpuinfo");
            if (Files.exists(cpu)) {
                for (String l : Files.readAllLines(cpu)) if (l.startsWith("model name")) return l.substring(l.indexOf(':') + 1).trim();
            }
        } catch (IOException ignore) { /* fall through */ }
        return env != null ? env : System.getProperty("os.arch");
    }
}
