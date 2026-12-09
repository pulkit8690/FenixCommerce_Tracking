package com.fenix.tracker.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HexFormat;
import java.util.Locale;

/**
 * One scan as shown by the carrier. Raw strings are kept exactly (whitespace-trimmed); missing values are null.
 * {@code seq} is the position on the page (0 = first/newest listed) and is only used to order scans
 * that cannot be ordered by date/time (e.g. missing times).
 */
public record ParsedScan(String description, String dateRaw, String timeRaw, String locationRaw,
                         LocalDate localDate, LocalTime localTime, int seq) {

    /**
     * Event identity: SHA-256 of normalised (lower-cased, whitespace-collapsed) description + date raw + time raw
     * + location raw. Timestamps are never compared with "the latest scan", so a late-reported older scan is a new event.
     */
    public String eventKey() {
        String s = norm(description) + "|" + norm(dateRaw) + "|" + norm(timeRaw) + "|" + norm(locationRaw);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }
}
