package com.fenix.tracker.carrier;

import java.time.Duration;

/** Fetches the raw tracking page for one number. Implementations must be thread-safe. */
public interface CarrierClient {
    String carrier();

    /** Never throws for network problems: they are reported in the result. {@code deadline} bounds the whole call. */
    FetchResult fetch(String trackingNumber, Duration deadline);

    enum Type {
        /** HTTP 200 with a body to parse. */
        OK,
        /** 403 / captcha / "access denied": the carrier must be paused. */
        ACCESS_DENIED,
        /** 429. {@code retryAfter} may be set. */
        RATE_LIMITED,
        /** Request timed out or deadline exceeded. */
        TIMEOUT,
        /** I/O failure, 5xx or other transient HTTP errors. */
        NETWORK_ERROR
    }

    record FetchResult(Type type, int httpStatus, String body, Duration retryAfter, String detail) {
        public static FetchResult ok(int status, String body) { return new FetchResult(Type.OK, status, body, null, null); }
        public static FetchResult of(Type t, int status, Duration retryAfter, String detail) {
            return new FetchResult(t, status, null, retryAfter, detail);
        }
    }
}
