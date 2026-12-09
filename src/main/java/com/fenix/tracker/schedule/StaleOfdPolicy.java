package com.fenix.tracker.schedule;

import com.fenix.tracker.domain.Status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * Decides whether the shipment currently counts as "out for delivery". An OFD scan is CURRENT only if
 * (a) its local date equals today in the destination zone, AND
 * (b) no later scan supersedes it (any later non-OFD scan: Delivery Attempted, Rescheduled, Notice Left, Available for
 *     Pickup, Delayed, In Transit, ...) and the carrier's current status is still Out for Delivery, AND
 * (c) it is not older than {@code ofdMaxAge} (measured from the scan time, or from first retrieval when the scan has no time).
 * Otherwise it is stale and normal rules apply.
 */
public final class StaleOfdPolicy {
    private StaleOfdPolicy() {}

    public static boolean isCurrent(Status status, List<ScanView> scans, Instant lastRetrievedAt, Instant now,
                                    ZoneId zone, Duration maxAge) {
        if (status == Status.DELIVERED) return false;
        // The carrier's banner is authoritative about the latest state: a known non-OFD status supersedes any OFD scan.
        if (status != Status.OUT_FOR_DELIVERY && status != Status.UNKNOWN) return false;
        LocalDate today = now.atZone(zone).toLocalDate();

        ScanView ofd = null;
        for (ScanView s : scans) {
            if (s.isOutForDelivery() && (ofd == null || s.isLaterThan(ofd))) ofd = s;
        }
        if (ofd == null) {
            // banner says OFD but no OFD scan was parsed: anchor on the retrieval time
            if (status != Status.OUT_FOR_DELIVERY || lastRetrievedAt == null) return false;
            return lastRetrievedAt.atZone(zone).toLocalDate().equals(today) && within(lastRetrievedAt, now, maxAge);
        }
        for (ScanView s : scans) {
            if (!s.isOutForDelivery() && s.isLaterThan(ofd)) return false; // (b) superseded
        }
        LocalDate scanDate = ofd.localDate() != null ? ofd.localDate()
                : (ofd.firstSeenAt() == null ? null : ofd.firstSeenAt().atZone(zone).toLocalDate());
        if (scanDate == null || !scanDate.equals(today)) return false;      // (a)
        Instant anchor = (ofd.localDate() != null && ofd.localTime() != null)
                ? ofd.localDate().atTime(ofd.localTime()).atZone(zone).toInstant()
                : ofd.firstSeenAt();
        return within(anchor, now, maxAge);                                  // (c)
    }

    private static boolean within(Instant anchor, Instant now, Duration maxAge) {
        if (anchor == null) return false;
        Duration age = Duration.between(anchor, now);
        return age.compareTo(maxAge) <= 0; // a scan slightly in the future (clock skew) is not stale
    }
}
