package com.fenix.tracker.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** A tracked shipment row. Nullable fields are null in the database (never invented). */
public record Shipment(
        long id, String carrier, String trackingNumber, String destTimezone, String timezoneSource,
        Status status, String statusRawText, LocalDate expectedDeliveryDate, String expectedDeliveryRawText,
        boolean terminal, Instant lastCheckAt, Instant lastSuccessAt, String lastError, Instant lastErrorAt,
        int consecutiveFailures, Instant nextCheckAt, String scheduleReason, Instant createdAt, Instant updatedAt) {

    /** Destination zone, or the fallback zone when none is stored. */
    public ZoneId zone(ZoneId fallback) {
        return destTimezone == null ? fallback : ZoneId.of(destTimezone);
    }
}
