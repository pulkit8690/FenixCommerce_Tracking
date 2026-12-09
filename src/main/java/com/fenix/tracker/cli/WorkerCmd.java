package com.fenix.tracker.cli;

import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.util.Log;
import com.fenix.tracker.worker.CarrierGate;
import com.fenix.tracker.worker.WorkerPool;
import com.fenix.tracker.worker.Wiring;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.random.RandomGenerator;

@Command(name = "worker", description = "Run the tracking worker (thread pool + durable queue). Use --once to drain what is due and exit.")
class WorkerCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Option(names = "--threads", description = "Worker threads (default: worker.threads).") Integer threads;
    @Option(names = "--once", description = "Process everything due now, then exit.") boolean once;
    @Option(names = "--fixture-dir", description = "Serve pages from this folder (<number>.html or default.html) instead of USPS.") Path fixtureDir;
    @Option(names = "--base-url", description = "Use this URL instead of the USPS tracking URL (e.g. the fake server).") String baseUrl;
    @Option(names = "--max-in-flight", description = "Per-carrier cap on simultaneous requests.") Integer maxInFlight;
    @Option(names = "--rate", description = "Per-carrier request rate cap (requests/second).") Double rate;

    @Override
    public Integer call() {
        AppConfig cfg = root.config().copy();
        if (maxInFlight != null) cfg.with("carrier.usps.max_in_flight", String.valueOf(maxInFlight));
        if (rate != null) cfg.with("carrier.usps.rate_per_second", String.valueOf(rate));
        if (fixtureDir != null && !Files.isDirectory(fixtureDir)) {
            System.err.println("Fixture directory not found: " + fixtureDir);
            return 2;
        }
        int n = threads != null ? threads : cfg.integer("worker.threads");
        CarrierGate gate = Wiring.gate(cfg);
        var client = Wiring.client(cfg, root.clock(), fixtureDir, baseUrl);
        var pool = new WorkerPool(root.db(), client, gate, cfg, root.clock(), n, RandomGenerator.getDefault());
        Log.info("worker %s starting: threads=%d max_in_flight=%s rate=%s/s source=%s", pool.name(), n,
                cfg.str("carrier.usps.max_in_flight"), cfg.str("carrier.usps.rate_per_second"),
                fixtureDir != null ? "fixtures:" + fixtureDir : (baseUrl != null ? baseUrl : "USPS (live)"));
        if (once) {
            var s = pool.runOnce();
            System.out.printf("worker --once finished in %d ms: fetched ok=%d, failed=%d, new events=%d, peak in-flight=%d%n",
                    s.elapsedMillis(), s.completed(), s.failed(), s.newEvents(), gate.peakInFlight());
            return 0;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Log.info("shutdown requested: finishing in-flight jobs...");
            pool.stop();
        }, "shutdown-hook"));
        var s = pool.run();
        System.out.printf("worker stopped: ok=%d failed=%d new events=%d%n", s.completed(), s.failed(), s.newEvents());
        return 0;
    }
}
