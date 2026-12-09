package com.fenix.tracker.schedule;

import com.fenix.tracker.domain.Status;
import com.fenix.tracker.usps.StatusMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * The scheduler's view of a stored scan. {@code fetchId} identifies the page the scan came from and {@code pageSeq}
 * its position there (0 = newest listed); they order scans that cannot be ordered by date/time.
 */
public record ScanView(String description, LocalDate localDate, LocalTime localTime, Instant firstSeenAt,
                       Long fetchId, Integer pageSeq) {

    public boolean isOutForDelivery() {
        return StatusMapper.map(description) == Status.OUT_FOR_DELIVERY;
    }

    /** True when this scan is definitely later than {@code o}; false when it is earlier, equal or cannot be ordered. */
    public boolean isLaterThan(ScanView o) {
        if (localDate != null && o.localDate != null) {
            int c = localDate.compareTo(o.localDate);
            if (c != 0) return c > 0;
            if (localTime != null && o.localTime != null) {
                int t = localTime.compareTo(o.localTime);
                if (t != 0) return t > 0;
            }
        }
        if (fetchId != null && fetchId.equals(o.fetchId) && pageSeq != null && o.pageSeq != null) {
            return pageSeq < o.pageSeq; // lower sequence = listed earlier = newer
        }
        return false;
    }
}
