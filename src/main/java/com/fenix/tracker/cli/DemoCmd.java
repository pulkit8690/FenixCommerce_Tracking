package com.fenix.tracker.cli;

import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.domain.Shipment;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.fake.ReplayClient;
import com.fenix.tracker.fake.SyntheticPages;
import com.fenix.tracker.fake.SyntheticPages.PageSpec;
import com.fenix.tracker.fake.SyntheticPages.Step;
import com.fenix.tracker.fake.SyntheticPages.Variant;
import com.fenix.tracker.ingest.CsvImporter;
import com.fenix.tracker.ingest.TotalsService;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.store.EventRepo;
import com.fenix.tracker.store.ShipmentRepo;
import com.fenix.tracker.util.Log;
import com.fenix.tracker.util.MutableClock;
import com.fenix.tracker.worker.WorkerPool;
import com.fenix.tracker.worker.Wiring;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;

/**
 * Deterministic demo of the PDF scenario using a controllable clock, replayed synthetic pages and a temporary database.
 * Every step prints the `show` view and self-checks the expected outcome (exit code 1 if any check fails).
 */
@Command(name = "demo", description = "Deterministic demo: expected tomorrow -> 10 p.m. next=midnight -> 12:30 a.m. -> replay -> restart -> Delivered -> restart -> totals.")
class DemoCmd implements Callable<Integer> {
    static final String NUMBER = "9400100000000000000001"; // synthetic

    @ParentCommand Root root;
    @Option(names = "--date", description = "Local 'today' of the demo clock (default 2025-10-07).") String date = "2025-10-07";
    @Option(names = "--zone", description = "Destination time zone (default America/Chicago).") String zoneId = "America/Chicago";
    @Option(names = "--sample", description = "CSV for the totals step (default: sample-data/sample.csv, else bundled copy).") Path sample;
    @Option(names = "--keep", description = "Keep the temporary demo database folder.") boolean keep;

    private int failures = 0;
    private int step = 0;

    @Override
    public Integer call() throws Exception {
        ZoneId zone = ZoneId.of(zoneId);
        LocalDate today = LocalDate.parse(date);
        AppConfig cfg = root.config().copy();
        Path tmp = Files.createTempDirectory("tracker-demo");
        Path dbFile = tmp.resolve("demo.db");
        cfg.with("db.path", dbFile.toString()).with("logs.parse_failure_dir", tmp.resolve("parse-failures").toString());
        Log.quiet = true;
        System.out.println("Demo database: " + dbFile + "   (zone " + zone + ", clock starts " + today + " 22:00 local)");
        System.out.println("Pages are SYNTHETIC; the tracking number is a fake 9400 1000 0000 0000 0000 01.");

        MutableClock clock = new MutableClock(today.atTime(22, 0).atZone(zone).toInstant());
        ReplayClient pages = new ReplayClient();
        Db db = new Db(dbFile, cfg.duration("sqlite.busy_timeout"));
        try {
            // ---- 1. import
            header("Import a shipment whose page says expected delivery = TOMORROW (" + today.plusDays(1) + ")");
            Path csv = tmp.resolve("demo.csv");
            Files.writeString(csv, "carrier,tracking_number,destination_timezone\nUSPS," + NUMBER + "," + zone + "\n");
            new CsvImporter(db, clock).importFile(csv, false);
            pages.setPage(SyntheticPages.render(inTransit(today)));
            show(db, cfg, clock);
            check("job queued, due now", db.count("SELECT COUNT(*) FROM jobs WHERE state='PENDING'") == 1);

            // ---- 2. first fetch at 10 p.m.
            header("10:00 p.m. local: worker fetches the page -> next check must be MIDNIGHT (00:00 local)");
            runWorker(db, cfg, clock, pages);
            Shipment s = shipment(db);
            show(db, cfg, clock);
            Instant midnight = today.plusDays(1).atStartOfDay(zone).toInstant();
            check("status IN_TRANSIT, expected " + today.plusDays(1), s.status() == Status.IN_TRANSIT && today.plusDays(1).equals(s.expectedDeliveryDate()));
            check("next check == 00:00 local (" + midnight + ")", midnight.equals(s.nextCheckAt()));
            check("5 scans stored", new EventRepo(db).count(1) == 5);

            // ---- 3. midnight
            header("Midnight: the check runs; expected date is now TODAY -> next check must be 12:30 a.m.");
            clock.set(midnight);
            runWorker(db, cfg, clock, pages);
            s = shipment(db);
            show(db, cfg, clock);
            Instant half = midnight.plus(Duration.ofMinutes(30));
            check("next check == 00:30 local (" + half + ")", half.equals(s.nextCheckAt()) && "EXPECTED_TODAY_30_MIN".equals(s.scheduleReason()));

            // ---- 4. replay same page
            header("12:30 a.m.: REPLAY the same page -> zero new events");
            clock.set(half);
            long before = new EventRepo(db).count(1);
            runWorker(db, cfg, clock, pages);
            long after = new EventRepo(db).count(1);
            show(db, cfg, clock);
            check("new events from replay == 0 (" + before + " -> " + after + ")", before == after
                    && db.count("SELECT new_events_count FROM fetches ORDER BY id DESC LIMIT 1") == 0);

            // ---- 5. restart worker
            header("RESTART the worker (close DB, new connection, new WorkerPool): schedule resumes from the stored next_check_at");
            Instant stored = shipment(db).nextCheckAt();
            db.close();
            db = new Db(dbFile, cfg.duration("sqlite.busy_timeout"));
            int reqBefore = pages.requests.get();
            runWorker(db, cfg, clock, pages); // clock unchanged (00:30): nothing is due yet
            check("after restart nothing is fetched before the stored time (" + stored + ")", pages.requests.get() == reqBefore);
            check("next check preserved across restart", stored.equals(shipment(db).nextCheckAt()));
            clock.set(stored);
            runWorker(db, cfg, clock, pages);
            check("worker fetched exactly when the persisted schedule said so", pages.requests.get() == reqBefore + 1);
            show(db, cfg, clock);

            // ---- 6. delivered
            Instant deliveredAt = today.plusDays(1).atTime(13, 20).atZone(zone).toInstant();
            header("13:20 local: the page now shows a DELIVERED scan -> final scan stored, status DELIVERED, no further check");
            pages.setPage(SyntheticPages.render(delivered(today)));
            clock.set(deliveredAt);
            runWorker(db, cfg, clock, pages);
            s = shipment(db);
            show(db, cfg, clock);
            check("status DELIVERED, terminal", s.status() == Status.DELIVERED && s.terminal());
            check("no next check, job DONE", s.nextCheckAt() == null && "DONE".equals(db.str("SELECT state FROM jobs")));
            check("history has 7 distinct scans (5 + out-for-delivery + delivered)", new EventRepo(db).count(1) == 7);

            // ---- 7. restart again
            header("RESTART again, two days later: final status survives, no job, no request, each scan once");
            db.close();
            db = new Db(dbFile, cfg.duration("sqlite.busy_timeout"));
            clock.set(deliveredAt.plus(Duration.ofDays(2)));
            int req = pages.requests.get();
            runWorker(db, cfg, clock, pages);
            s = shipment(db);
            show(db, cfg, clock);
            check("still DELIVERED, no check scheduled", s.status() == Status.DELIVERED && s.nextCheckAt() == null);
            check("no request was made after restart", pages.requests.get() == req);
            check("each distinct scan appears exactly once",
                    db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id,event_key HAVING COUNT(*)>1)") == 0
                            && new EventRepo(db).count(1) == 7);
        } finally {
            db.close();
        }

        // ---- 8. batch totals
        header("Batch totals for the sample CSV (tracked / unsupported / invalid)");
        Path csvPath = sample != null ? sample : Path.of("sample-data", "sample.csv");
        Path totalsDb = tmp.resolve("totals.db");
        try (Db tdb = new Db(totalsDb, cfg.duration("sqlite.busy_timeout"))) {
            var importer = new CsvImporter(tdb, clock);
            CsvImporter.ImportResult res;
            if (Files.isReadable(csvPath)) {
                res = importer.importFile(csvPath, false);
            } else {
                try (InputStream in = DemoCmd.class.getResourceAsStream("/sample.csv")) {
                    if (in == null) throw new IllegalStateException("sample CSV not found");
                    res = importer.importText(new String(in.readAllBytes(), StandardCharsets.UTF_8), "sample.csv", "bundled", true);
                }
            }
            var t = new TotalsService(tdb).compute(res.batchId());
            TotalsService.print(t, System.out);
            check("every input row accounted for (" + t.rows() + " rows)", t.accountedFor());
        }
        if (!keep) deleteQuietly(tmp);
        System.out.println();
        System.out.println(failures == 0 ? "DEMO RESULT: ALL CHECKS PASSED" : "DEMO RESULT: " + failures + " CHECK(S) FAILED");
        return failures == 0 ? 0 : 1;
    }

    // ------------------------------------------------------------------ pages

    private static List<Step> base(LocalDate a) {
        String hub = "CHICAGO IL DISTRIBUTION CENTER", origin = "MEMPHIS, TN 38118";
        return List.of(
                new Step("Departed USPS Regional Facility", SyntheticPages.dateText(a), "2:41 am", hub),
                new Step("Arrived at USPS Regional Facility", SyntheticPages.dateText(a.minusDays(1)), "9:12 pm", hub),
                new Step("USPS in possession of item", SyntheticPages.dateText(a.minusDays(2)), "4:05 pm", origin),
                new Step("Accepted at USPS Origin Facility", SyntheticPages.dateText(a.minusDays(2)), "11:30 am", origin),
                new Step("Shipping Label Created, USPS Awaiting Item", SyntheticPages.dateText(a.minusDays(3)), "3:22 pm", origin));
    }

    private static PageSpec inTransit(LocalDate a) {
        return new PageSpec(Variant.NORMAL, NUMBER, "In Transit, Arriving On Time", "Expected Delivery by",
                SyntheticPages.expectedValue(a.plusDays(1), "8:00pm"), base(a));
    }

    private static PageSpec delivered(LocalDate a) {
        String dest = "AUSTIN, TX 78701";
        List<Step> steps = new java.util.ArrayList<>();
        steps.add(new Step("Delivered, Front Door/Porch", SyntheticPages.dateText(a.plusDays(1)), "1:15 pm", dest));
        steps.add(new Step("Out for Delivery, Expected Delivery by 8:00pm", SyntheticPages.dateText(a.plusDays(1)), "8:03 am", dest));
        steps.addAll(base(a));
        return new PageSpec(Variant.NORMAL, NUMBER, "Delivered, Front Door/Porch", null, null, steps);
    }

    // ------------------------------------------------------------------ helpers

    private void runWorker(Db db, AppConfig cfg, MutableClock clock, ReplayClient pages) {
        var pool = new WorkerPool(db, pages, Wiring.gate(cfg), cfg, clock, 2, new Random(1));
        pool.runOnce();
    }

    private Shipment shipment(Db db) { return new ShipmentRepo(db).byId(1); }

    private void show(Db db, AppConfig cfg, MutableClock clock) {
        System.out.println("  clock (UTC): " + clock.instant());
        ShowReport.print(db, shipment(db), cfg, System.out, false);
    }

    private void header(String text) {
        step++;
        System.out.println();
        System.out.println("##### STEP " + step + ": " + text);
    }

    private void check(String what, boolean ok) {
        if (!ok) failures++;
        System.out.println("  [" + (ok ? "OK" : "!!") + "] " + what);
    }

    private static void deleteQuietly(Path dir) {
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (Exception ignore) { /* best effort */ }
    }
}
