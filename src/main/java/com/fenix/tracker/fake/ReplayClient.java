package com.fenix.tracker.fake;

import com.fenix.tracker.carrier.CarrierClient;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** In-process carrier client whose current page can be swapped at any time (demo "replay" of pages). */
public final class ReplayClient implements CarrierClient {
    private final AtomicReference<String> html = new AtomicReference<>("");
    public final AtomicInteger requests = new AtomicInteger();

    public void setPage(String page) { html.set(page); }

    @Override public String carrier() { return "USPS"; }

    @Override
    public FetchResult fetch(String trackingNumber, Duration deadline) {
        requests.incrementAndGet();
        return FetchResult.ok(200, html.get());
    }
}
