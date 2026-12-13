package com.fenix.tracker.cli;

import com.fenix.tracker.fake.FakeUspsServer;
import com.fenix.tracker.util.Durations;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;

@Command(name = "fake-server", description = "Run the local fake USPS server (synthetic pages, fixed delay, concurrency stats, error injection).")
class FakeServerCmd implements Callable<Integer> {
    @Option(names = "--port", description = "Port (default 8099).") int port = 8099;
    @Option(names = "--delay", description = "Fixed response delay, e.g. 200ms (default 200ms).") String delay = "200ms";
    @Option(names = "--scenario", description = "Default page scenario (default in_transit_expected). See /admin/scenario.") String scenario = "in_transit_expected";
    @Option(names = "--error-503", description = "Fraction of requests answered 503 (e.g. 0.1).") double e503;
    @Option(names = "--error-500", description = "Fraction of requests answered 500.") double e500;
    @Option(names = "--rate-429", description = "Fraction of requests answered 429 with Retry-After.") double r429;
    @Option(names = "--retry-after", description = "Retry-After seconds for injected 429 (default 1).") int retryAfter = 1;
    @Option(names = "--spike-rate", description = "Fraction of requests delayed by --spike-ms extra (simulated timeouts).") double spikeRate;
    @Option(names = "--spike-ms", description = "Extra delay for spikes (default 3000).") long spikeMs = 3000;
    @Option(names = "--zone", description = "Zone defining 'today' in page dates (default America/Chicago).") String zone = "America/Chicago";

    @Override
    public Integer call() throws Exception {
        try (var server = new FakeUspsServer()) {
            server.opt.delayMs = Durations.parse(delay).toMillis();
            server.opt.scenario = scenario;
            server.opt.error503 = e503;
            server.opt.error500 = e500;
            server.opt.rate429 = r429;
            server.opt.retryAfterSec = retryAfter;
            server.opt.spikeRate = spikeRate;
            server.opt.spikeMs = spikeMs;
            server.opt.zone = java.time.ZoneId.of(zone);
            server.start(port);
            System.out.println("Fake USPS server listening: " + server.trackUrl());
            System.out.println("  stats:    http://127.0.0.1:" + server.port() + "/stats   reset: /reset");
            System.out.println("  scenario: /admin/scenario?name=delivered[&number=<n>]   options: /admin/options?delay=100&error503=0.1");
            System.out.println("Ctrl+C to stop.");
            new CountDownLatch(1).await();
        }
        return 0;
    }
}
