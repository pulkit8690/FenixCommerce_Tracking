package com.fenix.tracker;

import com.fenix.tracker.domain.ParsedScan;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.domain.TrackingSnapshot;
import com.fenix.tracker.domain.TrackingSnapshot.Kind;
import com.fenix.tracker.usps.UspsPageParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class UspsPageParserTest {
    static final Instant AT = Instant.parse("2025-10-07T15:00:00Z");

    static String fixture(String name) {
        try (InputStream in = UspsPageParserTest.class.getResourceAsStream("/fixtures/" + name + ".html")) {
            assertThat(in).as("fixture " + name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    static TrackingSnapshot parse(String name) { return UspsPageParser.parse(fixture(name), AT); }

    @Test
    void inTransitWithExpectedDate() {
        var s = parse("in_transit_expected");
        assertThat(s.kind()).isEqualTo(Kind.OK);
        assertThat(s.status()).isEqualTo(Status.IN_TRANSIT);
        assertThat(s.statusRaw()).isEqualTo("In Transit, Arriving On Time");
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2025, 10, 10));
        assertThat(s.expectedRaw()).isEqualTo("Expected Delivery by Friday, October 10, 2025 by 8:00pm");
        assertThat(s.scans()).hasSize(5);
        ParsedScan first = s.scans().get(0);
        assertThat(first.description()).isEqualTo("Departed USPS Regional Facility");
        assertThat(first.dateRaw()).isEqualTo("October 7, 2025");
        assertThat(first.timeRaw()).isEqualTo("2:41 am");
        assertThat(first.locationRaw()).isEqualTo("CHICAGO IL DISTRIBUTION CENTER");
        assertThat(first.localDate()).isEqualTo(LocalDate.of(2025, 10, 7));
        assertThat(first.localTime()).isEqualTo(LocalTime.of(2, 41));
        assertThat(s.scans().get(4).description()).isEqualTo("Shipping Label Created, USPS Awaiting Item");
        assertThat(s.scans().get(4).localTime()).isEqualTo(LocalTime.of(15, 22));
        assertThat(s.retrievedAt()).isEqualTo(AT);
    }

    @Test
    void expectedToday() {
        var s = parse("expected_today");
        assertThat(s.status()).isEqualTo(Status.IN_TRANSIT);
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2025, 10, 7));
        assertThat(s.scans()).hasSize(6);
    }

    @Test
    void expectedTomorrow() {
        var s = UspsPageParser.parse(com.fenix.tracker.fake.SyntheticPages.render(
                com.fenix.tracker.fake.SyntheticPages.scenario("expected_tomorrow", "9400100000000000000001", LocalDate.of(2025, 10, 7))), AT);
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2025, 10, 8));
    }

    @Test
    void outForDelivery() {
        var s = parse("out_for_delivery");
        assertThat(s.status()).isEqualTo(Status.OUT_FOR_DELIVERY);
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2025, 10, 7));
        assertThat(s.scans()).hasSize(7);
        assertThat(s.scans().get(0).description()).isEqualTo("Out for Delivery, Expected Delivery by 8:00pm");
        assertThat(s.scans().get(0).locationRaw()).isEqualTo("AUSTIN, TX 78701");
    }

    @Test
    void delivered() {
        var s = parse("delivered");
        assertThat(s.status()).isEqualTo(Status.DELIVERED);
        assertThat(s.statusRaw()).isEqualTo("Delivered, Front Door/Porch");
        assertThat(s.expectedDate()).isNull();
        assertThat(s.expectedRaw()).isNull();
        assertThat(s.scans()).hasSize(8);
        assertThat(s.scans().get(0).description()).isEqualTo("Delivered, Front Door/Porch");
    }

    @Test
    void rescheduledHasRevisedDate() {
        var s = parse("rescheduled");
        assertThat(s.status()).isEqualTo(Status.ALERT);
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2025, 10, 9));
        assertThat(s.expectedRaw()).startsWith("Rescheduled Delivery Day");
        assertThat(s.scans().get(0).description()).isEqualTo("Delivery Rescheduled to Next Business Day");
    }

    @Test
    void delayed() {
        var s = parse("delayed");
        assertThat(s.status()).isEqualTo(Status.ALERT);
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2025, 10, 9));
        assertThat(s.expectedRaw()).startsWith("Delayed: Expected Delivery Day");
    }

    @Test
    void deliveryAttempted() {
        var s = parse("delivery_attempted");
        assertThat(s.status()).isEqualTo(Status.DELIVERY_ATTEMPTED);
        assertThat(s.expectedDate()).isNull();
        assertThat(s.scans().get(0).description()).isEqualTo("Notice Left (No Authorized Recipient Available)");
    }

    @Test
    void labelCreatedNoHistoryIsNotAnError() {
        var s = parse("no_history");
        assertThat(s.kind()).isEqualTo(Kind.NO_HISTORY);
        assertThat(s.status()).isEqualTo(Status.PRE_TRANSIT);
        assertThat(s.scans()).isEmpty();
    }

    @Test
    void notFoundIsNoHistory() {
        var s = parse("not_found");
        assertThat(s.kind()).isEqualTo(Kind.NO_HISTORY);
        assertThat(s.status()).isEqualTo(Status.UNKNOWN);
        assertThat(s.scans()).isEmpty();
    }

    @Test
    void missingExpectedDateStaysNull() {
        var s = parse("missing_expected");
        assertThat(s.kind()).isEqualTo(Kind.OK);
        assertThat(s.expectedDate()).isNull();
        assertThat(s.expectedRaw()).isNull();
        assertThat(s.scans()).hasSize(5);
    }

    @Test
    void missingTimeAndLocationPreservedAsNull() {
        var s = parse("missing_time_location");
        assertThat(s.scans()).hasSize(4);
        ParsedScan a = s.scans().get(0);
        assertThat(a.dateRaw()).isEqualTo("October 7, 2025");
        assertThat(a.timeRaw()).isNull();
        assertThat(a.localTime()).isNull();
        assertThat(a.locationRaw()).isNull();
        assertThat(s.scans().get(1).timeRaw()).isEqualTo("7:15 am");
        assertThat(s.scans().get(1).locationRaw()).isNull();
        assertThat(s.scans().get(2).timeRaw()).isNull();
        assertThat(s.scans().get(2).locationRaw()).isEqualTo("CHICAGO IL DISTRIBUTION CENTER");
    }

    @Test
    void latePairV2ContainsOneMoreOlderScanWithDistinctKey() {
        var v1 = parse("late_scan_v1");
        var v2 = parse("late_scan_v2");
        assertThat(v1.scans()).hasSize(5);
        assertThat(v2.scans()).hasSize(6);
        var k1 = new HashSet<>(v1.scans().stream().map(ParsedScan::eventKey).toList());
        var added = v2.scans().stream().filter(x -> !k1.contains(x.eventKey())).toList();
        assertThat(added).hasSize(1);
        assertThat(added.get(0).description()).isEqualTo("Processed Through Facility");
        // older than v1's newest scan
        assertThat(added.get(0).localDate().atTime(added.get(0).localTime()))
                .isBefore(v1.scans().get(0).localDate().atTime(v1.scans().get(0).localTime()));
    }

    @Test
    void accessDeniedPage() {
        var s = parse("access_denied");
        assertThat(s.kind()).isEqualTo(Kind.ACCESS_DENIED);
        assertThat(UspsPageParser.isAccessDenied(fixture("access_denied"))).isTrue();
        assertThat(UspsPageParser.isAccessDenied(fixture("delivered"))).isFalse();
    }

    @Test
    void akamaiChallengeReturnedAsHttp200IsAccessDenied() {
        String challenge = "<html><script>var originalHeaders=[\"redacted\"]; var ja4=\"redacted\";</script></html>";
        var snapshot = UspsPageParser.parse(challenge, AT);
        assertThat(UspsPageParser.isAccessDenied(challenge)).isTrue();
        assertThat(snapshot.kind()).isEqualTo(Kind.ACCESS_DENIED);
    }

    @Test
    void changedLayoutIsParseErrorNotEmptyHistory() {
        var s = parse("changed_layout");
        assertThat(s.kind()).isEqualTo(Kind.PARSE_ERROR);
        assertThat(s.scans()).isEmpty();
        assertThat(s.detail()).contains("not recognised");
    }

    @Test
    void manyScansIncludesHiddenSectionAndDedupsSummaryCopy() {
        var s = parse("many_scans");
        assertThat(s.kind()).isEqualTo(Kind.OK);
        assertThat(s.scans()).hasSize(24); // 1 + 22 + 1; the "latest update" copy of the first scan counts once
        assertThat(new HashSet<>(s.scans().stream().map(ParsedScan::eventKey).toList())).hasSize(24);
        assertThat(s.scans().get(23).description()).isEqualTo("Shipping Label Created, USPS Awaiting Item");
    }

    @Test
    void returnToSenderAndPickupStatuses() {
        assertThat(parse("return_to_sender").status()).isEqualTo(Status.RETURN_TO_SENDER);
        assertThat(parse("available_for_pickup").status()).isEqualTo(Status.AVAILABLE_FOR_PICKUP);
    }

    @Test
    void neverThrowsOnGarbage() {
        for (String junk : List.of("", "   ", "<html", "<div class='tb-step'></div>", "\u0000\u0001", "<p>Expected Delivery by Octember 99</p>")) {
            var s = UspsPageParser.parse(junk, AT);
            assertThat(s.kind()).isIn(Kind.PARSE_ERROR, Kind.OK, Kind.NO_HISTORY);
        }
    }

    @Test
    void expectedDateWithoutYearUsesNearestYear() {
        String html = "<div class='delivery_status'><h2 class='banner-content'>In Transit</h2></div>"
                + "<div class='expected_delivery'>Expected Delivery by Friday, January 2</div>"
                + "<div class='tb-step'><div class='tb-status-detail'>Arrived</div><div class='tb-date'>December 30, 2025, 1:00 pm</div></div>";
        var s = UspsPageParser.parse(html, Instant.parse("2025-12-30T12:00:00Z"));
        assertThat(s.expectedDate()).isEqualTo(LocalDate.of(2026, 1, 2));
    }

    @Test
    void eventKeyNormalisesCaseAndWhitespace() {
        var a = new ParsedScan("Arrived  at   Facility", "October 1, 2025", "1:00 pm", "AUSTIN, TX", null, null, 0);
        var b = new ParsedScan("arrived at facility", "October 1, 2025", "1:00 pm", "austin,  tx", null, null, 3);
        var c = new ParsedScan("arrived at facility", "October 1, 2025", "1:01 pm", "austin, tx", null, null, 3);
        assertThat(a.eventKey()).isEqualTo(b.eventKey()).isNotEqualTo(c.eventKey());
    }
}
