package com.fenix.tracker.util;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Instants are stored as fixed-width UTC strings so they sort lexicographically in SQL. */
public final class Times {
    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private Times() {}

    public static String fmt(Instant i) { return i == null ? null : FMT.format(i); }

    public static Instant parse(String s) { return s == null ? null : Instant.parse(s); }
}
