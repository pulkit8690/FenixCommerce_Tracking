package com.fenix.tracker.cli;

import com.fenix.tracker.fake.FakeUspsServer;
import com.fenix.tracker.loadtest.LoadTestRunner;
import com.fenix.tracker.loadtest.ReportWriter;
import com.fenix.tracker.util.Durations;
import com.fenix.tracker.util.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(name = "loadtest", description = "Generate synthetic USPS numbers, run 1 vs N threads against the fake server and report; --chaos kills a worker process mid-batch.")
class LoadTestCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Option(names = "--count", description = "Synthetic shipments, all due at once (default 5000).") int count = 5000;
    @Option(names = "--server-delay", description = "Fixed fake-server response delay (default 50ms).") String delay = "50ms";
    @Option(names = "--threads-a", description = "Threads of Run A (default 1).") int threadsA = 1;
    @Option(names = "--threads-b", description = "Threads of Run B (default 16).") int threadsB = 16;
    @Option(names = "--max-in-flight", description = "Per-carrier in-flight cap (default 16).") int maxInFlight = 16;
    @Option(names = "--rate", description = "Per-carrier rate cap, requests/second (default 400).") double rate = 400;
    @Option(names = "--burst", description = "Token bucket burst (default 1).") int burst = 1;
    @Option(names = "--chaos", description = "Run the failure/recovery scenario (separate worker process, forced kill, 503s) instead of A/B.") boolean chaos;
    @Option(names = "--all", description = "Run A, B and the chaos scenario.") boolean all;
    @Option(names = "--error-rate", description = "Chaos: fraction of HTTP 503 responses (default 0.10).") double errorRate = 0.10;
    @Option(names = "--kill-at", description = "Chaos: kill worker #1 at this completion fraction (default 0.4).") double killAt = 0.4;
    @Option(names = "--jar", description = "Chaos: path of tracker.jar used to start worker processes (default: this jar or target/tracker.jar).") Path jar;
    @Option(names = "--out", description = "Output directory (git-ignored; default loadtest-output).") Path out = Path.of("loadtest-output");

    @Override
    public Integer call() throws Exception {
        var params = new LoadTestRunner.Params(count, Durations.parse(delay).toMillis(), maxInFlight, rate, burst, out, root.config());
        var runner = new LoadTestRunner(params);
        boolean runAB = all || !chaos;
        boolean runChaos = all || chaos;
        List<LoadTestRunner.RunResult> runs = new ArrayList<>();
        LoadTestRunner.ChaosResult cr = null;
        boolean ok = true;
        try (var server = new FakeUspsServer().start(0)) {
            System.out.println("Fake server: " + server.trackUrl() + "  delay=" + params.serverDelayMs() + " ms");
            System.out.println("Machine: " + LoadTestRunner.machine());
            if (runAB) {
                for (int[] spec : new int[][]{{threadsA, 'A'}, {threadsB, 'B'}}) {
                    String label = String.valueOf((char) spec[1]);
                    System.out.printf("Run %s: %d shipments, %d thread(s) ... %n", label, count, spec[0]);
                    var r = runner.runThroughput(label, spec[0], server);
                    runs.add(r);
                    System.out.printf("  -> %s, %.0f shipments/min, peak simultaneous=%d, p95 delay=%.1f s, completed %d/%d%n",
                            fmt(r.elapsedMs()), r.shipmentsPerMinute(), r.peakServerConcurrency(), r.p95DelayMs() / 1000, r.completed(), r.count());
                    r.checks().forEach(c -> System.out.println("     " + (c.pass() ? "PASS " : "FAIL ") + c.name() + ": " + c.detail()));
                    ok &= r.pass();
                }
            }
            if (runChaos) {
                Path j = jar != null ? jar : detectJar();
                if (!Files.isRegularFile(j)) {
                    System.err.println("tracker.jar not found at " + j + " (build with mvnw package, or pass --jar)");
                    return 2;
                }
                System.out.printf("Chaos run: %d shipments, %.0f%% HTTP 503, kill worker process at %.0f%% ... %n", count, errorRate * 100, killAt * 100);
                cr = runner.runChaos(server, j, threadsB, errorRate, killAt);
                cr.commands().forEach(c -> System.out.println("  $ " + c));
                cr.checks().forEach(c -> System.out.println("     " + (c.pass() ? "PASS " : "FAIL ") + c.name() + ": " + c.detail()));
                ok &= cr.pass();
            }
        }
        Files.createDirectories(out);
        String cmdline = "tracker loadtest" + (all ? " --all" : chaos ? " --chaos" : "") + " --count " + count + " --server-delay " + delay
                + " --max-in-flight " + maxInFlight + " --rate " + rate;
        String md = ReportWriter.markdown(params, threadsB, runs, cr, cmdline);
        String stem = all ? "all" : chaos ? "chaos" : "throughput";
        Files.writeString(out.resolve("report-" + stem + ".md"), md);
        Files.writeString(out.resolve("report-" + stem + ".json"), Json.pretty(Map.of("machine", LoadTestRunner.machine(), "runs", runs,
                "chaos", cr == null ? "none" : cr)));
        System.out.println("Report written to " + out.resolve("report-" + stem + ".md"));
        System.out.println(ok ? "LOAD TEST RESULT: ALL ASSERTIONS PASSED" : "LOAD TEST RESULT: SOME ASSERTIONS FAILED");
        return ok ? 0 : 1;
    }

    private static Path detectJar() {
        try {
            Path p = Path.of(LoadTestCmd.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (p.toString().endsWith(".jar")) return p;
        } catch (URISyntaxException | RuntimeException ignore) { /* fall through */ }
        return Path.of("target", "tracker.jar");
    }

    private static String fmt(long ms) { return ms < 120_000 ? String.format("%.1f s", ms / 1000.0) : String.format("%d min %02d s", ms / 60000, (ms / 1000) % 60); }
}
