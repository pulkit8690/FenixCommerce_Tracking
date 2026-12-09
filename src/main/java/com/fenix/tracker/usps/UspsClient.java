package com.fenix.tracker.usps;

import com.fenix.tracker.carrier.CarrierClient;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPInputStream;

/**
 * HTTP client for the public USPS tracking results page. Honest User-Agent, timeouts, gzip. It never tries to evade
 * bot protection: 403 / captcha / "access denied" is reported as ACCESS_DENIED so the worker pauses the carrier.
 */
public final class UspsClient implements CarrierClient {
    private final HttpClient http;
    private final String baseUrl;
    private final String userAgent;
    private final Duration requestTimeout;
    private final Clock clock;

    public UspsClient(String baseUrl, String userAgent, Duration connectTimeout, Duration requestTimeout, Clock clock) {
        this.baseUrl = baseUrl;
        this.userAgent = userAgent;
        this.requestTimeout = requestTimeout;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    @Override
    public String carrier() { return "USPS"; }

    @Override
    public FetchResult fetch(String trackingNumber, Duration deadline) {
        String sep = baseUrl.contains("?") ? "&" : "?";
        URI uri = URI.create(baseUrl + sep + "tLabels=" + URLEncoder.encode(trackingNumber, StandardCharsets.UTF_8));
        Duration timeout = deadline == null || deadline.compareTo(requestTimeout) > 0 ? requestTimeout : deadline;
        HttpRequest req = HttpRequest.newBuilder(uri).timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "en-US,en;q=0.8")
                .header("Accept-Encoding", "gzip")
                .GET().build();
        CompletableFuture<HttpResponse<byte[]>> f = http.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray());
        try {
            // hard deadline on top of the HTTP timeout so a stuck call can never hold a worker thread or permit
            HttpResponse<byte[]> resp = f.get(timeout.toMillis() + 500, TimeUnit.MILLISECONDS);
            return map(resp);
        } catch (TimeoutException e) {
            f.cancel(true);
            return FetchResult.of(Type.TIMEOUT, 0, null, "deadline exceeded after " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            return FetchResult.of(Type.NETWORK_ERROR, 0, null, "interrupted");
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof HttpTimeoutException) return FetchResult.of(Type.TIMEOUT, 0, null, "request timed out");
            return FetchResult.of(Type.NETWORK_ERROR, 0, null, c.getClass().getSimpleName() + ": " + c.getMessage());
        }
    }

    private FetchResult map(HttpResponse<byte[]> resp) {
        int code = resp.statusCode();
        var ra = RetryAfter.parse(resp.headers().firstValue("Retry-After").orElse(null), clock.instant());
        if (code == 403) return FetchResult.of(Type.ACCESS_DENIED, code, ra, "HTTP 403 access denied");
        if (code == 429) return FetchResult.of(Type.RATE_LIMITED, code, ra, "HTTP 429 too many requests");
        if (code >= 500) return FetchResult.of(Type.NETWORK_ERROR, code, ra, "HTTP " + code);
        if (code == 200 || code == 404) {
            String body = decode(resp);
            if (UspsPageParser.isAccessDenied(body)) return new FetchResult(Type.ACCESS_DENIED, code, body, ra, "access-denied page");
            return FetchResult.ok(code, body);
        }
        return FetchResult.of(Type.NETWORK_ERROR, code, ra, "unexpected HTTP " + code);
    }

    private static String decode(HttpResponse<byte[]> resp) {
        byte[] b = resp.body();
        try {
            if ("gzip".equalsIgnoreCase(resp.headers().firstValue("Content-Encoding").orElse(""))) {
                try (var in = new GZIPInputStream(new ByteArrayInputStream(b))) { b = in.readAllBytes(); }
            }
        } catch (IOException e) {
            // fall through with raw bytes
        }
        return new String(b, StandardCharsets.UTF_8);
    }
}
