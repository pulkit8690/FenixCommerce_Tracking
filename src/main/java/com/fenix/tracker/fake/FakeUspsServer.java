package com.fenix.tracker.fake;

import com.fenix.tracker.util.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Local stand-in for the USPS tracking page, built on com.sun.net.httpserver. Serves SYNTHETIC pages for any number
 * after a fixed delay, records current/peak simultaneous requests and request start times, and can inject errors.
 * Endpoints: GET /go/TrackConfirmAction?tLabels=N, GET /stats, POST|GET /reset,
 * GET /admin/scenario?name=S[&number=N], GET /admin/options?delay=..&error503=..&error500=..&rate429=..&retryAfter=..
 */
public final class FakeUspsServer implements AutoCloseable {
    /** Mutable behaviour (all fields volatile so /admin/options can change them at runtime). */
    public static final class Options {
        public volatile long delayMs = 200;
        public volatile double error503 = 0;
        public volatile double error500 = 0;
        public volatile double rate429 = 0;
        public volatile int retryAfterSec = 1;
        public volatile double spikeRate = 0;
        public volatile long spikeMs = 3000;
        public volatile String scenario = "in_transit_expected";
        public volatile ZoneId zone = ZoneId.of("America/Chicago");
    }

    public final Options opt = new Options();
    private final Map<String, String> overrides = new ConcurrentHashMap<>();
    private final Map<String, String> pageCache = new ConcurrentHashMap<>();
    private final Random rnd = new Random(42);

    private final AtomicInteger current = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong e503 = new AtomicLong(), e500 = new AtomicLong(), e429 = new AtomicLong(), spikes = new AtomicLong();
    private final ConcurrentLinkedQueue<Long> starts = new ConcurrentLinkedQueue<>();
    private final Map<String, AtomicInteger> perNumber = new ConcurrentHashMap<>();
    private HttpServer server;

    public FakeUspsServer start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 2048);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-usps");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/go/TrackConfirmAction", this::track);
        server.createContext("/stats", ex -> respond(ex, 200, "application/json", Json.pretty(stats())));
        server.createContext("/reset", ex -> { reset(); respond(ex, 200, "text/plain", "reset\n"); });
        server.createContext("/admin/scenario", this::adminScenario);
        server.createContext("/admin/options", this::adminOptions);
        server.start();
        return this;
    }

    public int port() { return server.getAddress().getPort(); }

    public String trackUrl() { return "http://127.0.0.1:" + port() + "/go/TrackConfirmAction"; }

    public void setScenario(String number, String scenario) {
        if (number == null) opt.scenario = scenario; else overrides.put(number, scenario);
    }

    public void reset() {
        total.set(0); peak.set(0); e503.set(0); e500.set(0); e429.set(0); spikes.set(0);
        starts.clear();
        perNumber.clear();
    }

    private void track(HttpExchange ex) throws IOException {
        String number = param(ex, "tLabels");
        long t0 = System.nanoTime();
        starts.add(t0);
        total.incrementAndGet();
        perNumber.computeIfAbsent(number == null ? "" : number, k -> new AtomicInteger()).incrementAndGet();
        int c = current.incrementAndGet();
        peak.accumulateAndGet(c, Math::max);
        try {
            long delay = opt.delayMs;
            double r1, r2, r3;
            boolean spike;
            synchronized (rnd) {
                spike = opt.spikeRate > 0 && rnd.nextDouble() < opt.spikeRate;
                r1 = rnd.nextDouble(); r2 = rnd.nextDouble(); r3 = rnd.nextDouble();
            }
            if (spike) { delay += opt.spikeMs; spikes.incrementAndGet(); }
            if (delay > 0) {
                try { Thread.sleep(delay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (r1 < opt.rate429) {
                e429.incrementAndGet();
                ex.getResponseHeaders().add("Retry-After", String.valueOf(opt.retryAfterSec));
                respond(ex, 429, "text/plain", "slow down");
            } else if (r2 < opt.error503) {
                e503.incrementAndGet();
                respond(ex, 503, "text/plain", "temporarily unavailable");
            } else if (r3 < opt.error500) {
                e500.incrementAndGet();
                respond(ex, 500, "text/plain", "internal error");
            } else {
                respond(ex, 200, "text/html; charset=utf-8", page(number));
            }
        } finally {
            current.decrementAndGet();
        }
    }

    private String page(String number) {
        String scenario = overrides.getOrDefault(number == null ? "" : number, opt.scenario);
        LocalDate today = LocalDate.now(opt.zone);
        String key = scenario + "|" + today;
        String tmpl = pageCache.computeIfAbsent(key, k -> SyntheticPages.render(
                SyntheticPages.scenario(scenario, SyntheticPages.SAMPLE_NUMBER, today)));
        return number == null ? tmpl : tmpl.replace(SyntheticPages.SAMPLE_NUMBER, number);
    }

    private void adminScenario(HttpExchange ex) throws IOException {
        String name = param(ex, "name");
        try {
            SyntheticPages.scenario(name, SyntheticPages.SAMPLE_NUMBER, LocalDate.now(opt.zone));
        } catch (RuntimeException e) {
            respond(ex, 400, "text/plain", "unknown scenario; known: " + SyntheticPages.SCENARIOS + "\n");
            return;
        }
        setScenario(param(ex, "number"), name);
        respond(ex, 200, "text/plain", "ok\n");
    }

    private void adminOptions(HttpExchange ex) throws IOException {
        try {
            if (param(ex, "delay") != null) opt.delayMs = Long.parseLong(param(ex, "delay"));
            if (param(ex, "error503") != null) opt.error503 = Double.parseDouble(param(ex, "error503"));
            if (param(ex, "error500") != null) opt.error500 = Double.parseDouble(param(ex, "error500"));
            if (param(ex, "rate429") != null) opt.rate429 = Double.parseDouble(param(ex, "rate429"));
            if (param(ex, "retryAfter") != null) opt.retryAfterSec = Integer.parseInt(param(ex, "retryAfter"));
            respond(ex, 200, "text/plain", "ok\n");
        } catch (NumberFormatException e) {
            respond(ex, 400, "text/plain", "bad number\n");
        }
    }

    public Map<String, Object> stats() {
        List<Long> s = new ArrayList<>(starts);
        Collections.sort(s);
        int maxWindow = 0;
        for (int i = 0, j = 0; i < s.size(); i++) {
            while (s.get(i) - s.get(j) >= 1_000_000_000L) j++;
            maxWindow = Math.max(maxWindow, i - j + 1);
        }
        long repeated = perNumber.values().stream().filter(a -> a.get() > 1).count();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalRequests", total.get());
        m.put("currentConcurrent", current.get());
        m.put("peakConcurrent", peak.get());
        m.put("maxRequestsInAnyOneSecond", maxWindow);
        m.put("distinctNumbers", perNumber.size());
        m.put("numbersRequestedMoreThanOnce", repeated);
        m.put("injected503", e503.get());
        m.put("injected500", e500.get());
        m.put("injected429", e429.get());
        m.put("delaySpikes", spikes.get());
        m.put("delayMs", opt.delayMs);
        if (s.size() > 1) m.put("spanSeconds", (s.get(s.size() - 1) - s.get(0)) / 1e9);
        return m;
    }

    private static String param(HttpExchange ex, String name) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return null;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0 && kv.substring(0, i).equals(name)) return URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
        }
        return null;
    }

    private static void respond(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, b.length);
        try (var os = ex.getResponseBody()) { os.write(b); }
    }

    @Override
    public void close() {
        if (server != null) server.stop(0);
    }
}
