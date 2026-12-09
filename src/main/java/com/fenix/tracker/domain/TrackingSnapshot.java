package com.fenix.tracker.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Result of parsing one carrier page. {@code retrievedAt} is the fetch time, never a scan time. */
public record TrackingSnapshot(Kind kind, Status status, String statusRaw, LocalDate expectedDate, String expectedRaw,
                               List<ParsedScan> scans, Instant retrievedAt, String detail) {

    public enum Kind {
        /** Page recognised and parsed (status and/or scans present). */
        OK,
        /** Valid page but no tracking history yet ("Label Created", "Status Not Available", not found). Not an error. */
        NO_HISTORY,
        /** Bot protection / access denied page. */
        ACCESS_DENIED,
        /** Page structure not recognised: expected elements missing. */
        PARSE_ERROR
    }

    public static TrackingSnapshot of(Kind k, Instant at, String detail) {
        return new TrackingSnapshot(k, Status.UNKNOWN, null, null, null, List.of(), at, detail);
    }
}
