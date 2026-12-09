package com.fenix.tracker;

import com.fenix.tracker.domain.Shipment;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.schedule.*;
import com.fenix.tracker.schedule.NextCheckCalculator.Input;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class ScheduleTest {
    static final ScheduleConfig CFG = ScheduleConfig.defaults(); // 6h / 30m / 14h / New_York
    static final ZoneId CHI = ZoneId.of("America/Chicago");
    static final ZoneId NY = ZoneId.of("America/New_York");

    static Instant local(ZoneId z, String iso) { return LocalDateTime.parse(iso).atZone(z).toInstant(); }

    static ScanView scan(String desc, String date, String time, Instant seen, long fetch, int seq) {
        return new ScanView(desc, date == null ? null : LocalDate.parse(date), time == null ? null : LocalTime.parse(time), seen, fetch, seq);
    }

    static Decision calc(Status st, String expected, List<ScanView> scans, ZoneId z, Instant now) {
        return NextCheckCalculator.compute(new Input(st, expected == null ? null : LocalDate.parse(expected), scans, now, z), now, CFG);
    }

    // ---- PDF table rows ----

    @Test
    void row5_deliveredIsTerminalAndStopsPolling() {
        var d = calc(Status.DELIVERED, null, List.of(), CHI, local(CHI, "2025-10-07T13:00"));
        assertThat(d.terminal()).isTrue();
        assertThat(d.nextCheckAt()).isNull();
        assertThat(d.reason()).isEqualTo("TERMINAL");
    }

    @Test
    void row2_expectedToday_every30Minutes() {
        Instant now = local(CHI, "2025-10-07T09:00");
        var d = calc(Status.IN_TRANSIT, "2025-10-07", List.of(), CHI, now);
        assertThat(d.nextCheckAt()).isEqualTo(now.plus(Duration.ofMinutes(30)));
        assertThat(d.reason()).isEqualTo("EXPECTED_TODAY_30_MIN");
        assertThat(d.priority()).isZero();
    }

    @Test
    void row2_outForDeliveryCurrent_every30Minutes() {
        Instant now = local(CHI, "2025-10-07T12:00");
        var ofd = scan("Out for Delivery, Expected Delivery by 8:00pm", "2025-10-07", "08:03", now, 1, 0);
        var d = calc(Status.OUT_FOR_DELIVERY, null, List.of(ofd), CHI, now);
        assertThat(d.nextCheckAt()).isEqualTo(now.plus(Duration.ofMinutes(30)));
        assertThat(d.reason()).isEqualTo("OFD_30_MIN");
    }

    @Test
    void row1_unknownDate_sixHours() {
        Instant now = local(CHI, "2025-10-07T09:00");
        var d = calc(Status.IN_TRANSIT, null, List.of(), CHI, now);
        assertThat(d.nextCheckAt()).isEqualTo(now.plus(Duration.ofHours(6)));
        assertThat(d.reason()).isEqualTo("SIX_HOUR");
        assertThat(d.priority()).isEqualTo(1);
    }

    @Test
    void row1_futureDateFarAway_sixHours() {
        Instant now = local(CHI, "2025-10-07T09:00");
        var d = calc(Status.IN_TRANSIT, "2025-10-10", List.of(), CHI, now);
        assertThat(d.nextCheckAt()).isEqualTo(now.plus(Duration.ofHours(6)));
    }

    @Test
    void row1_startOfExpectedLocalDayWhenSooner() {
        // 7 p.m. local, expected tomorrow: midnight is 5 h away (< 6 h)
        var d = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), CHI, local(CHI, "2025-10-07T19:00"));
        assertThat(d.nextCheckAt()).isEqualTo(local(CHI, "2025-10-08T00:00"));
        assertThat(d.reason()).isEqualTo("START_OF_DELIVERY_DAY");
        assertThat(d.priority()).isZero();
        // exactly 6 h before midnight: tie goes to the plain six-hour rule
        var e = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), CHI, local(CHI, "2025-10-07T18:00"));
        assertThat(e.reason()).isEqualTo("SIX_HOUR");
        // 3 p.m.: midnight is 9 h away -> six hours
        var f = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), CHI, local(CHI, "2025-10-07T15:00"));
        assertThat(f.nextCheckAt()).isEqualTo(local(CHI, "2025-10-07T21:00"));
    }

    @Test
    void row3_rescheduledRecalculatesFromRevisedDate() {
        Instant now = local(CHI, "2025-10-07T18:02");
        var re = scan("Delivery Rescheduled to Next Business Day", "2025-10-07", "18:02", now, 2, 0);
        var ofd = scan("Out for Delivery", "2025-10-07", "08:03", now, 2, 1);
        // still shows the old expected date (today) -> 30 min; revised date two days out -> six hours
        var before = calc(Status.ALERT, "2025-10-07", List.of(re, ofd), CHI, now);
        assertThat(before.reason()).isEqualTo("EXPECTED_TODAY_30_MIN");
        var after = calc(Status.ALERT, "2025-10-09", List.of(re, ofd), CHI, now);
        assertThat(after.nextCheckAt()).isEqualTo(now.plus(Duration.ofHours(6)));
        assertThat(after.reason()).isEqualTo("SIX_HOUR");
        // revised to tomorrow late in the evening -> start of that day
        var near = calc(Status.ALERT, "2025-10-08", List.of(re, ofd), CHI, local(CHI, "2025-10-07T20:00"));
        assertThat(near.nextCheckAt()).isEqualTo(local(CHI, "2025-10-08T00:00"));
    }

    @Test
    void row4_expectedDatePassedWithoutOfd_resumesSixHours() {
        Instant now = local(CHI, "2025-10-09T10:00");
        var d = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), CHI, now);
        assertThat(d.nextCheckAt()).isEqualTo(now.plus(Duration.ofHours(6)));
        assertThat(d.reason()).isEqualTo("SIX_HOUR_EXPECTED_PASSED");
    }

    // ---- demo scenario: 10 p.m. -> midnight -> 12:30 a.m. ----

    @Test
    void demoScenario_10pm_midnight_1230am() {
        Instant tenPm = local(CHI, "2025-10-07T22:00");
        var d1 = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), CHI, tenPm);
        assertThat(d1.nextCheckAt()).isEqualTo(local(CHI, "2025-10-08T00:00"));
        Instant midnight = d1.nextCheckAt();
        var d2 = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), CHI, midnight);
        assertThat(d2.nextCheckAt()).isEqualTo(local(CHI, "2025-10-08T00:30"));
        assertThat(d2.nextCheckAt().atZone(CHI).toLocalTime()).isEqualTo(LocalTime.of(0, 30));
    }

    // ---- stale OFD rule ----

    @Test
    void staleOfd_fromYesterdayFallsBackToSixHours() {
        Instant now = local(CHI, "2025-10-07T09:00");
        var ofd = scan("Out for Delivery", "2025-10-06", "08:03", now.minusSeconds(90000), 1, 0);
        var d = calc(Status.OUT_FOR_DELIVERY, null, List.of(ofd), CHI, now);
        assertThat(d.reason()).isEqualTo("SIX_HOUR");
    }

    @Test
    void staleOfd_olderThanMaxAgeSameDay() {
        var ofd = scan("Out for Delivery", "2025-10-07", "06:00", local(CHI, "2025-10-07T06:10"), 1, 0);
        assertThat(calc(Status.OUT_FOR_DELIVERY, null, List.of(ofd), CHI, local(CHI, "2025-10-07T19:59")).reason()).isEqualTo("OFD_30_MIN"); // 13h59
        assertThat(calc(Status.OUT_FOR_DELIVERY, null, List.of(ofd), CHI, local(CHI, "2025-10-07T20:01")).reason()).isEqualTo("SIX_HOUR");   // 14h01
    }

    @Test
    void staleOfd_supersededByDeliveryAttempted() {
        Instant now = local(CHI, "2025-10-07T15:00");
        var na = scan("Notice Left (No Authorized Recipient Available)", "2025-10-07", "14:10", now, 3, 0);
        var ofd = scan("Out for Delivery", "2025-10-07", "08:03", now, 3, 1);
        var d = calc(Status.DELIVERY_ATTEMPTED, null, List.of(na, ofd), CHI, now);
        assertThat(d.reason()).isEqualTo("SIX_HOUR");
        // and even if only the scans are known (status unknown), the later scan supersedes
        assertThat(calc(Status.UNKNOWN, null, List.of(na, ofd), CHI, now).reason()).isEqualTo("SIX_HOUR");
    }

    @Test
    void staleOfd_missingTimeUsesRetrievalTime() {
        Instant seen = local(CHI, "2025-10-07T08:00");
        var ofd = scan("Out for Delivery", "2025-10-07", null, seen, 1, 0);
        assertThat(calc(Status.OUT_FOR_DELIVERY, null, List.of(ofd), CHI, local(CHI, "2025-10-07T20:00")).reason()).isEqualTo("OFD_30_MIN"); // 12h
        assertThat(calc(Status.OUT_FOR_DELIVERY, null, List.of(ofd), CHI, local(CHI, "2025-10-07T22:30")).reason()).isEqualTo("SIX_HOUR");   // 14.5h
    }

    @Test
    void ofdWithPassedExpectedDateStillThirtyMinutesWhileCurrent() {
        Instant now = local(CHI, "2025-10-07T11:00");
        var ofd = scan("Out for Delivery", "2025-10-07", "08:03", now, 1, 0);
        var d = calc(Status.OUT_FOR_DELIVERY, "2025-10-06", List.of(ofd), CHI, now);
        assertThat(d.reason()).isEqualTo("OFD_30_MIN");
    }

    // ---- zones, DST ----

    @Test
    void sameInstantDifferentZonesGiveDifferentLocalToday() {
        Instant now = Instant.parse("2025-10-08T05:30:00Z"); // Oct 8 01:30 NY, Oct 7 22:30 LA/Honolulu 19:30
        assertThat(calc(Status.IN_TRANSIT, "2025-10-08", List.of(), NY, now).reason()).isEqualTo("EXPECTED_TODAY_30_MIN");
        assertThat(calc(Status.IN_TRANSIT, "2025-10-08", List.of(), ZoneId.of("America/Los_Angeles"), now).reason()).isEqualTo("START_OF_DELIVERY_DAY");
        assertThat(calc(Status.IN_TRANSIT, "2025-10-08", List.of(), ZoneId.of("America/Los_Angeles"), now).nextCheckAt())
                .isEqualTo(Instant.parse("2025-10-08T07:00:00Z"));
        var hon = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), ZoneId.of("Pacific/Honolulu"), now); // 19:30 local
        assertThat(hon.nextCheckAt()).isEqualTo(Instant.parse("2025-10-08T10:00:00Z")); // midnight HST = 10:00Z
        var anc = calc(Status.IN_TRANSIT, "2025-10-08", List.of(), ZoneId.of("America/Anchorage"), now); // 21:30 local AKDT
        assertThat(anc.nextCheckAt()).isEqualTo(Instant.parse("2025-10-08T08:00:00Z"));
    }

    @Test
    void dstSpringForwardDay_newYork() {
        // 2025-03-09: clocks jump 02:00 -> 03:00; midnight still exists (EST, UTC-5)
        Instant now = local(NY, "2025-03-08T20:00");
        var d = calc(Status.IN_TRANSIT, "2025-03-09", List.of(), NY, now);
        assertThat(d.nextCheckAt()).isEqualTo(Instant.parse("2025-03-09T05:00:00Z"));
        // and on that day "30 min" arithmetic is absolute time, not wall-clock
        Instant before = Instant.parse("2025-03-09T06:45:00Z"); // 01:45 EST
        assertThat(calc(Status.IN_TRANSIT, "2025-03-09", List.of(), NY, before).nextCheckAt()).isEqualTo(Instant.parse("2025-03-09T07:15:00Z")); // 03:15 EDT
    }

    @Test
    void dstFallBackDay_newYork() {
        // 2025-11-02: 02:00 EDT -> 01:00 EST; midnight is EDT (UTC-4)
        var d = calc(Status.IN_TRANSIT, "2025-11-02", List.of(), NY, local(NY, "2025-11-01T20:00"));
        assertThat(d.nextCheckAt()).isEqualTo(Instant.parse("2025-11-02T04:00:00Z"));
        // six-hour rule across the repeated hour is absolute: 00:30 EDT + 6h = 05:30 EST
        Instant now = Instant.parse("2025-11-02T04:30:00Z");
        assertThat(calc(Status.IN_TRANSIT, null, List.of(), NY, now).nextCheckAt()).isEqualTo(Instant.parse("2025-11-02T10:30:00Z"));
    }

    @Test
    void midnightThatDoesNotExistUsesFirstValidInstant() {
        // America/Sao_Paulo 2018-11-04: 00:00 did not exist, day started at 01:00 (-02:00)
        ZoneId sp = ZoneId.of("America/Sao_Paulo");
        Instant now = Instant.parse("2018-11-04T01:00:00Z"); // 2018-11-03 22:00 local (-03:00)
        var d = calc(Status.IN_TRANSIT, "2018-11-04", List.of(), sp, now);
        assertThat(d.reason()).isEqualTo("START_OF_DELIVERY_DAY");
        assertThat(d.nextCheckAt()).isEqualTo(Instant.parse("2018-11-04T03:00:00Z"));
        assertThat(d.nextCheckAt().atZone(sp).toLocalTime()).isEqualTo(LocalTime.of(1, 0));
    }

    // ---- timezone fallback ----

    @Test
    void missingTimezoneFallsBackToConfiguredZone() {
        Shipment missing = shipment(null);
        var r = TimezoneResolver.resolve(missing, CFG);
        assertThat(r.zone()).isEqualTo(NY);
        assertThat(r.source()).isEqualTo("FALLBACK");
        var csv = TimezoneResolver.resolve(shipment("America/Denver"), CFG);
        assertThat(csv.zone()).isEqualTo(ZoneId.of("America/Denver"));
        assertThat(csv.source()).isEqualTo("CSV");
        assertThat(TimezoneResolver.resolve(shipment("Not/AZone"), CFG).source()).isEqualTo("FALLBACK");
    }

    static Shipment shipment(String tz) {
        Instant t = Instant.parse("2025-10-07T00:00:00Z");
        return new Shipment(1, "USPS", "x", tz, tz == null ? "FALLBACK" : "CSV", Status.UNKNOWN, null, null, null, false,
                null, null, null, null, 0, null, null, t, t);
    }

    // ---- failure scheduling ----

    @Test
    void backoffDoublesAndCapsWithDeterministicJitter() {
        ScheduleConfig cfg = new ScheduleConfig(Duration.ofHours(6), Duration.ofMinutes(30), Duration.ofHours(14), NY,
                Duration.ofMinutes(1), Duration.ofMinutes(10), 0.0);
        var r = new Random(1);
        assertThat(RetryPolicy.backoff(1, cfg, r)).isEqualTo(Duration.ofMinutes(1));
        assertThat(RetryPolicy.backoff(2, cfg, r)).isEqualTo(Duration.ofMinutes(2));
        assertThat(RetryPolicy.backoff(3, cfg, r)).isEqualTo(Duration.ofMinutes(4));
        assertThat(RetryPolicy.backoff(10, cfg, r)).isEqualTo(Duration.ofMinutes(10));
        assertThat(RetryPolicy.backoff(500, cfg, r)).isEqualTo(Duration.ofMinutes(10));
        ScheduleConfig j = new ScheduleConfig(Duration.ofHours(6), Duration.ofMinutes(30), Duration.ofHours(14), NY,
                Duration.ofMinutes(1), Duration.ofMinutes(10), 0.2);
        for (int i = 0; i < 100; i++) {
            long ms = RetryPolicy.backoff(2, j, new Random(i)).toMillis();
            assertThat(ms).isBetween(96_000L, 144_000L);
        }
    }

    @Test
    void retryNeverLaterThanNormalCheckButRetryAfterIsHonoured() {
        ScheduleConfig cfg = new ScheduleConfig(Duration.ofHours(6), Duration.ofMinutes(30), Duration.ofHours(14), NY,
                Duration.ofMinutes(10), Duration.ofHours(1), 0.0);
        Instant now = Instant.parse("2025-10-07T12:00:00Z");
        Instant normal = now.plus(Duration.ofMinutes(5)); // e.g. a 30-min cycle about to fire
        var r = RetryPolicy.retryAt(now, 3, null, normal, cfg, new Random(1));
        assertThat(r.at()).isEqualTo(normal);
        // no normal check (e.g. terminal unknown): pure backoff
        assertThat(RetryPolicy.retryAt(now, 1, null, null, cfg, new Random(1)).at()).isEqualTo(now.plus(Duration.ofMinutes(10)));
        // Retry-After longer than both: honoured
        var ra = RetryPolicy.retryAt(now, 1, Duration.ofMinutes(45), normal, cfg, new Random(1));
        assertThat(ra.at()).isEqualTo(now.plus(Duration.ofMinutes(45)));
        assertThat(ra.reason()).isEqualTo("RETRY_AFTER");
        // Retry-After shorter than backoff: backoff wins
        assertThat(RetryPolicy.retryAt(now, 2, Duration.ofSeconds(5), null, cfg, new Random(1)).at()).isEqualTo(now.plus(Duration.ofMinutes(20)));
    }

    @Test
    void configurableIntervalsForDemo() {
        ScheduleConfig demo = new ScheduleConfig(Duration.ofMinutes(2), Duration.ofSeconds(20), Duration.ofMinutes(10), NY,
                Duration.ofSeconds(5), Duration.ofSeconds(30), 0);
        Instant now = Instant.parse("2025-10-07T12:00:00Z");
        var six = NextCheckCalculator.compute(new Input(Status.IN_TRANSIT, null, List.of(), now, NY), now, demo);
        assertThat(six.nextCheckAt()).isEqualTo(now.plusSeconds(120));
        var thirty = NextCheckCalculator.compute(new Input(Status.IN_TRANSIT, LocalDate.of(2025, 10, 7), List.of(), now, NY), now, demo);
        assertThat(thirty.nextCheckAt()).isEqualTo(now.plusSeconds(20));
    }
}
