package com.fenix.tracker;

import com.fenix.tracker.carrier.CarrierClient.Type;
import com.fenix.tracker.usps.Redactor;
import com.fenix.tracker.usps.RetryAfter;
import com.fenix.tracker.usps.UspsClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class UspsClientTest {
    HttpServer server;
    String base;
    final Clock clock = Clock.fixed(Instant.parse("2025-10-07T12:00:00Z"), ZoneOffset.UTC);

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> {
            byte[] b = "<html><body>ok</body></html>".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/gzip", ex -> {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (var g = new GZIPOutputStream(bo)) { g.write("<html>zipped</html>".getBytes(StandardCharsets.UTF_8)); }
            ex.getResponseHeaders().add("Content-Encoding", "gzip");
            ex.sendResponseHeaders(200, bo.size());
            ex.getResponseBody().write(bo.toByteArray());
            ex.close();
        });
        server.createContext("/403", ex -> { ex.sendResponseHeaders(403, -1); ex.close(); });
        server.createContext("/captcha", ex -> {
            byte[] b = "<html><title>Access Denied</title><div id='px-captcha'></div></html>".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/429", ex -> { ex.getResponseHeaders().add("Retry-After", "120"); ex.sendResponseHeaders(429, -1); ex.close(); });
        server.createContext("/429date", ex -> {
            ex.getResponseHeaders().add("Retry-After", "Tue, 07 Oct 2025 12:05:00 GMT");
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });
        server.createContext("/503", ex -> { ex.getResponseHeaders().add("Retry-After", "7"); ex.sendResponseHeaders(503, -1); ex.close(); });
        server.createContext("/slow", ex -> {
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
            try { ex.sendResponseHeaders(200, -1); } catch (Exception ignored) { }
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() { server.stop(0); }

    UspsClient client(String path) {
        return new UspsClient(base + path, "test-agent/1.0", Duration.ofSeconds(2), Duration.ofMillis(600), clock);
    }

    @Test
    void okAndGzip() {
        var r = client("/ok").fetch("9400100000000000000001", Duration.ofSeconds(5));
        assertThat(r.type()).isEqualTo(Type.OK);
        assertThat(r.body()).contains("ok");
        assertThat(client("/gzip").fetch("x", Duration.ofSeconds(5)).body()).isEqualTo("<html>zipped</html>");
    }

    @Test
    void accessDeniedBy403AndByCaptchaBody() {
        assertThat(client("/403").fetch("x", Duration.ofSeconds(5)).type()).isEqualTo(Type.ACCESS_DENIED);
        assertThat(client("/captcha").fetch("x", Duration.ofSeconds(5)).type()).isEqualTo(Type.ACCESS_DENIED);
    }

    @Test
    void rateLimitedHonoursRetryAfterSecondsAndHttpDate() {
        var a = client("/429").fetch("x", Duration.ofSeconds(5));
        assertThat(a.type()).isEqualTo(Type.RATE_LIMITED);
        assertThat(a.retryAfter()).isEqualTo(Duration.ofSeconds(120));
        var b = client("/429date").fetch("x", Duration.ofSeconds(5));
        assertThat(b.retryAfter()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void serverErrorIsTransient() {
        var r = client("/503").fetch("x", Duration.ofSeconds(5));
        assertThat(r.type()).isEqualTo(Type.NETWORK_ERROR);
        assertThat(r.httpStatus()).isEqualTo(503);
        assertThat(r.retryAfter()).isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void timeoutAndConnectionRefused() {
        long t0 = System.nanoTime();
        var r = client("/slow").fetch("x", Duration.ofSeconds(5));
        assertThat(r.type()).isEqualTo(Type.TIMEOUT);
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(2500);
        var dead = new UspsClient("http://127.0.0.1:1/x", "ua", Duration.ofSeconds(1), Duration.ofSeconds(1), clock);
        assertThat(dead.fetch("x", Duration.ofSeconds(2)).type()).isEqualTo(Type.NETWORK_ERROR);
    }

    @Test
    void retryAfterParsing() {
        Instant now = clock.instant();
        assertThat(RetryAfter.parse("30", now)).isEqualTo(Duration.ofSeconds(30));
        assertThat(RetryAfter.parse("Tue, 07 Oct 2025 11:00:00 GMT", now)).isEqualTo(Duration.ZERO);
        assertThat(RetryAfter.parse("garbage", now)).isNull();
        assertThat(RetryAfter.parse(null, now)).isNull();
    }

    @Test
    void redactorRemovesScriptsAndMasksNumbers() {
        String html = "<html><head><script>track('9400100000000000000001')</script></head><body><img src='x.gif'>"
                + "<p>9400100000000000000001 / 9400 1000 0000 0000 0000 01</p></body></html>";
        String out = Redactor.redact(html, "9400100000000000000001");
        assertThat(out).doesNotContain("9400100000000000000001").doesNotContain("<script").doesNotContain("<img");
        assertThat(out).contains("9400**************0001");
    }
}
