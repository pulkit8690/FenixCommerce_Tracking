package com.fenix.tracker;

import com.fenix.tracker.fake.FakeUspsServer;
import com.fenix.tracker.loadtest.LoadTestRunner;
import com.fenix.tracker.usps.UspsClient;
import com.fenix.tracker.carrier.CarrierClient.Type;
import com.fenix.tracker.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

class FakeServerLoadTest {
    @TempDir Path dir;

    @Test
    void serverRecordsConcurrencyServesPagesAndInjectsErrors() throws Exception {
        try (var server = new FakeUspsServer().start(0)) {
            server.opt.delayMs = 100;
            var client = new UspsClient(server.trackUrl(), "t/1", Duration.ofSeconds(2), Duration.ofSeconds(5), Clock.systemUTC());
            ExecutorService ex = Executors.newFixedThreadPool(6);
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int n = i;
                fs.add(ex.submit(() -> client.fetch(String.format("9400100000000000%06d", n), Duration.ofSeconds(5))));
            }
            for (var f : fs) f.get();
            ex.shutdown();
            var st = server.stats();
            assertThat(((Number) st.get("totalRequests")).intValue()).isEqualTo(12);
            assertThat(((Number) st.get("peakConcurrent")).intValue()).isBetween(2, 6);
            assertThat(((Number) st.get("distinctNumbers")).intValue()).isEqualTo(12);

            var r = client.fetch("9400100000000000999999", Duration.ofSeconds(5));
            assertThat(r.type()).isEqualTo(Type.OK);
            assertThat(r.body()).contains("9400100000000000999999").contains("tb-step");

            server.opt.error503 = 1.0;
            assertThat(client.fetch("x", Duration.ofSeconds(5)).type()).isEqualTo(Type.NETWORK_ERROR);
            server.opt.error503 = 0;
            server.opt.rate429 = 1.0;
            server.opt.retryAfterSec = 3;
            var rl = client.fetch("x", Duration.ofSeconds(5));
            assertThat(rl.type()).isEqualTo(Type.RATE_LIMITED);
            assertThat(rl.retryAfter()).isEqualTo(Duration.ofSeconds(3));
            server.opt.rate429 = 0;

            // /stats, /reset, /admin/scenario over HTTP
            var http = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();
            assertThat(http.send(HttpRequest.newBuilder(URI.create(base + "/stats")).build(), HttpResponse.BodyHandlers.ofString()).body())
                    .contains("peakConcurrent");
            assertThat(http.send(HttpRequest.newBuilder(URI.create(base + "/admin/scenario?name=delivered&number=ABC")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(client.fetch("ABC", Duration.ofSeconds(5)).body()).contains("Delivered, Front Door/Porch");
            assertThat(http.send(HttpRequest.newBuilder(URI.create(base + "/admin/scenario?name=nope")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
            http.send(HttpRequest.newBuilder(URI.create(base + "/reset")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(((Number) server.stats().get("totalRequests")).intValue()).isZero();
        }
    }

    @Test
    void miniLoadTestOneVersusEightThreadsHoldsAllAssertions() throws Exception {
        var params = new LoadTestRunner.Params(120, 30, 8, 500, 1, dir, AppConfig.defaults());
        try (var server = new FakeUspsServer().start(0)) {
            var runner = new LoadTestRunner(params);
            var a = runner.runThroughput("A", 1, server);
            var b = runner.runThroughput("B", 8, server);
            assertThat(a.pass()).as(a.checks().toString()).isTrue();
            assertThat(b.pass()).as(b.checks().toString()).isTrue();
            assertThat(b.completed()).isEqualTo(120);
            assertThat(b.peakServerConcurrency()).isGreaterThan(1).isLessThanOrEqualTo(8);
            assertThat(b.elapsedMs()).isLessThan(a.elapsedMs());
            assertThat(b.p95DelayMs()).isLessThan(a.p95DelayMs());
        }
    }
}
