package com.fenix.tracker.schedule;

import com.fenix.tracker.domain.Status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * Pure function implementing the PDF schedule table:
 * <ol>
 *   <li>Delivered: terminal, no further check.</li>
 *   <li>Expected date is today (destination zone) or a current Out for Delivery scan: every 30 minutes.</li>
 *   <li>Active, date unknown or in the future: min(now + 6h, start of the expected delivery day in the destination zone).</li>
 *   <li>Rescheduled: falls out of 2/3 once the revised date is stored.</li>
 *   <li>Expected date passed and no current OFD: six-hour checks again.</li>
 * </ol>
 * "Start of day" is {@code LocalDate.atStartOfDay(zone)}, i.e. the first valid instant of that date (handles DST gaps).
 */
public final class NextCheckCalculator {
    private NextCheckCalculator() {}

    public record Input(Status status, LocalDate expectedDate, List<ScanView> scans, Instant lastRetrievedAt, ZoneId zone) { }

    public static Decision compute(Input in, Instant now, ScheduleConfig cfg) {
        if (in.status() == Status.DELIVERED) {
            return new Decision(null, Decision.TERMINAL, 1, true);
        }
        ZoneId zone = in.zone();
        LocalDate today = now.atZone(zone).toLocalDate();

        if (StaleOfdPolicy.isCurrent(in.status(), in.scans(), in.lastRetrievedAt(), now, zone, cfg.ofdMaxAge())) {
            return new Decision(now.plus(cfg.thirtyMin()), Decision.OFD_30_MIN, 0, false);
        }
        LocalDate expected = in.expectedDate();
        if (expected != null && expected.equals(today)) {
            return new Decision(now.plus(cfg.thirtyMin()), Decision.EXPECTED_TODAY_30_MIN, 0, false);
        }
        Instant six = now.plus(cfg.sixHour());
        if (expected == null) {
            return new Decision(six, Decision.SIX_HOUR, 1, false);
        }
        if (expected.isAfter(today)) {
            Instant startOfDay = expected.atStartOfDay(zone).toInstant();
            if (startOfDay.isBefore(six)) {
                return new Decision(startOfDay, Decision.START_OF_DELIVERY_DAY, 0, false);
            }
            return new Decision(six, Decision.SIX_HOUR, 1, false);
        }
        return new Decision(six, Decision.SIX_HOUR_EXPECTED_PASSED, 1, false);
    }
}
