package com.fenix.tracker.schedule;

import java.time.Instant;

/** Result of scheduling: when to check next (null when terminal), why, and the queue priority (0 = delivery day). */
public record Decision(Instant nextCheckAt, String reason, int priority, boolean terminal) {
    public static final String TERMINAL = "TERMINAL";
    public static final String OFD_30_MIN = "OFD_30_MIN";
    public static final String EXPECTED_TODAY_30_MIN = "EXPECTED_TODAY_30_MIN";
    public static final String START_OF_DELIVERY_DAY = "START_OF_DELIVERY_DAY";
    public static final String SIX_HOUR = "SIX_HOUR";
    public static final String SIX_HOUR_EXPECTED_PASSED = "SIX_HOUR_EXPECTED_PASSED";
    public static final String RETRY_BACKOFF = "RETRY_BACKOFF";
    public static final String RETRY_AFTER = "RETRY_AFTER";
}
