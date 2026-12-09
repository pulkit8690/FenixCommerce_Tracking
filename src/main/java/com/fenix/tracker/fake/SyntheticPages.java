package com.fenix.tracker.fake;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Builds SYNTHETIC USPS-style tracking pages (no real data) for the fake server, the demo and the test fixtures.
 * The DOM mirrors the structure the parser targets: status banner, expected-delivery block and ".tb-step" history,
 * with extra noise (navigation, footer) so the parser cannot rely on a minimal page.
 */
public final class SyntheticPages {
    public static final String SAMPLE_NUMBER = "9400100000000000000001";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH);

    private SyntheticPages() {}

    public record Step(String description, String date, String time, String location) { }

    public enum Variant { NORMAL, NO_HISTORY, NOT_FOUND, ACCESS_DENIED, CHANGED_LAYOUT }

    public record PageSpec(Variant variant, String number, String banner, String expectedLabel, String expectedValue,
                           List<Step> steps, int visibleSteps, boolean summaryDuplicate) {
        public PageSpec(Variant v, String number, String banner, String expectedLabel, String expectedValue, List<Step> steps) {
            this(v, number, banner, expectedLabel, expectedValue, steps, Integer.MAX_VALUE, false);
        }
    }

    public static final List<String> SCENARIOS = List.of(
            "in_transit_expected", "expected_tomorrow", "expected_today", "out_for_delivery", "delivered", "rescheduled", "delayed",
            "delivery_attempted", "no_history", "not_found", "missing_expected", "missing_time_location", "late_scan_v1",
            "late_scan_v2", "access_denied", "changed_layout", "many_scans", "return_to_sender", "available_for_pickup");

    public static String dateText(LocalDate x) { return x.format(DATE); }

    private static String d(LocalDate today, int offset) { return today.plusDays(offset).format(DATE); }

    /** "Friday, October 10, 2025 by 8:00pm" style value for the expected-delivery block. */
    public static String expectedValue(LocalDate x, String time) {
        return x.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + ", " + x.format(DATE) + (time == null ? "" : " by " + time);
    }

    private static String expected(LocalDate today, int offset, String time) {
        LocalDate x = today.plusDays(offset);
        return x.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + ", " + x.format(DATE) + (time == null ? "" : " by " + time);
    }

    private static Step s(String desc, LocalDate today, int off, String time, String loc) {
        return new Step(desc, d(today, off), time, loc);
    }

    /** Builds a named scenario relative to {@code today} (the local date of the retrieval). */
    public static PageSpec scenario(String name, String number, LocalDate t) {
        final String hub = "CHICAGO IL DISTRIBUTION CENTER";
        final String origin = "MEMPHIS, TN 38118";
        final String dest = "AUSTIN, TX 78701";
        Step label = s("Shipping Label Created, USPS Awaiting Item", t, -3, "3:22 pm", origin);
        Step accepted = s("Accepted at USPS Origin Facility", t, -2, "11:30 am", origin);
        Step possession = s("USPS in possession of item", t, -2, "4:05 pm", origin);
        Step arrivedHub = s("Arrived at USPS Regional Facility", t, -1, "9:12 pm", hub);
        Step departedHub = s("Departed USPS Regional Facility", t, 0, "2:41 am", hub);
        Step arrivedPo = s("Arrived at Post Office", t, 0, "5:48 am", dest);
        Step ofd = s("Out for Delivery, Expected Delivery by 8:00pm", t, 0, "8:03 am", dest);
        switch (name) {
            case "in_transit_expected":
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving On Time", "Expected Delivery by",
                        expected(t, 3, "8:00pm"), List.of(departedHub, arrivedHub, possession, accepted, label));
            case "expected_tomorrow":
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving On Time", "Expected Delivery by",
                        expected(t, 1, "8:00pm"), List.of(departedHub, arrivedHub, possession, accepted, label));
            case "expected_today":
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving On Time", "Expected Delivery by",
                        expected(t, 0, "8:00pm"), List.of(arrivedPo, departedHub, arrivedHub, possession, accepted, label));
            case "out_for_delivery":
                return new PageSpec(Variant.NORMAL, number, "Out for Delivery", "Expected Delivery by",
                        expected(t, 0, "8:00pm"), List.of(ofd, arrivedPo, departedHub, arrivedHub, possession, accepted, label));
            case "delivered": {
                Step del = s("Delivered, Front Door/Porch", t, 0, "1:15 pm", dest);
                return new PageSpec(Variant.NORMAL, number, "Delivered, Front Door/Porch", null, null,
                        List.of(del, ofd, arrivedPo, departedHub, arrivedHub, possession, accepted, label));
            }
            case "rescheduled": {
                Step re = s("Delivery Rescheduled to Next Business Day", t, 0, "6:02 pm", dest);
                return new PageSpec(Variant.NORMAL, number, "Delivery Rescheduled", "Rescheduled Delivery Day",
                        expected(t, 2, null), List.of(re, ofd, arrivedPo, departedHub, arrivedHub, possession, accepted, label));
            }
            case "delayed": {
                Step dl = s("Delivery Delayed, Severe Weather", t, -1, "10:40 pm", hub);
                return new PageSpec(Variant.NORMAL, number, "Delayed", "Delayed: Expected Delivery Day",
                        expected(t, 2, null), List.of(dl, arrivedHub, possession, accepted, label));
            }
            case "delivery_attempted": {
                Step na = s("Notice Left (No Authorized Recipient Available)", t, 0, "2:10 pm", dest);
                return new PageSpec(Variant.NORMAL, number, "Notice Left (No Authorized Recipient Available)", null, null,
                        List.of(na, ofd, arrivedPo, departedHub, arrivedHub, possession, accepted, label));
            }
            case "no_history":
                return new PageSpec(Variant.NO_HISTORY, number, null, null, null, List.of());
            case "not_found":
                return new PageSpec(Variant.NOT_FOUND, number, null, null, null, List.of());
            case "missing_expected":
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving Later than Expected", null, null,
                        List.of(departedHub, arrivedHub, possession, accepted, label));
            case "missing_time_location":
                return new PageSpec(Variant.NORMAL, number, "In Transit", "Expected Delivery by", expected(t, 2, null),
                        List.of(new Step("In Transit to Next Facility", d(t, 0), null, null),
                                new Step("Departed USPS Regional Facility", d(t, -1), "7:15 am", null),
                                new Step("Arrived at USPS Regional Facility", d(t, -2), null, hub),
                                new Step("Accepted at USPS Origin Facility", d(t, -3), "11:30 am", origin)));
            case "late_scan_v1":
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving On Time", "Expected Delivery by",
                        expected(t, 2, "8:00pm"), List.of(departedHub, arrivedHub, possession, accepted, label));
            case "late_scan_v2": {
                // an extra scan that is OLDER than v1's newest (departedHub) but was reported late
                Step late = s("Processed Through Facility", t, -1, "11:30 pm", hub);
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving On Time", "Expected Delivery by",
                        expected(t, 2, "8:00pm"), List.of(departedHub, late, arrivedHub, possession, accepted, label));
            }
            case "many_scans": {
                List<Step> many = new ArrayList<>();
                many.add(departedHub);
                for (int i = 0; i < 22; i++) {
                    many.add(new Step(i % 2 == 0 ? "Arrived at USPS Facility" : "Departed USPS Facility", d(t, -2 - i / 4),
                            (1 + i % 11) + ":" + String.format("%02d", (i * 7) % 60) + (i % 3 == 0 ? " am" : " pm"),
                            i % 5 == 4 ? null : "HUB" + (i % 6) + " DISTRIBUTION CENTER"));
                }
                many.add(label);
                return new PageSpec(Variant.NORMAL, number, "In Transit, Arriving On Time", "Expected Delivery by",
                        expected(t, 4, "8:00pm"), many, 5, true);
            }
            case "return_to_sender": {
                Step rts = s("Return to Sender", t, 0, "9:00 am", dest);
                return new PageSpec(Variant.NORMAL, number, "Return to Sender", null, null, List.of(rts, arrivedPo, departedHub, label));
            }
            case "available_for_pickup": {
                Step ap = s("Available for Pickup", t, 0, "10:30 am", dest);
                return new PageSpec(Variant.NORMAL, number, "Available for Pickup", null, null, List.of(ap, arrivedPo, departedHub, label));
            }
            case "access_denied":
                return new PageSpec(Variant.ACCESS_DENIED, number, null, null, null, List.of());
            case "changed_layout":
                return new PageSpec(Variant.CHANGED_LAYOUT, number, null, null, null, List.of());
            default:
                throw new IllegalArgumentException("Unknown scenario: " + name);
        }
    }

    public static String render(PageSpec p) {
        StringBuilder h = new StringBuilder(4096);
        switch (p.variant()) {
            case ACCESS_DENIED:
                return "<!DOCTYPE html><html><head><title>Access Denied</title></head><body><h1>Access Denied</h1>"
                        + "<p>You don't have permission to access this resource on this server. Reference #18.0000.0000000000.00000000</p>"
                        + "<p>If you are not a robot, please complete the CAPTCHA below.</p><div id=\"px-captcha\"></div></body></html>";
            case CHANGED_LAYOUT:
                return "<!DOCTYPE html><html><head><title>USPS Tracking</title></head><body><div id=\"root\"></div>"
                        + "<noscript>Please enable JavaScript.</noscript><p>Tracking # " + p.number() + "</p>"
                        + "<section class=\"x-card\"><span class=\"x-lbl\">Loading your package details...</span></section></body></html>";
            default:
        }
        h.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\"><title>USPS.com&reg; - USPS Tracking&reg; Results</title></head>\n<body>\n");
        h.append("<header class=\"site-header\"><nav><ul><li><a href=\"/\">Quick Tools</a></li><li><a href=\"/\">Send</a></li><li><a href=\"/\">Receive</a></li></ul></nav></header>\n");
        h.append("<main id=\"main-content\">\n<div class=\"tracking-number-container\"><span class=\"label\">Tracking Number:</span> <span class=\"tracking-number\">")
                .append(p.number()).append("</span></div>\n");
        if (p.variant() == Variant.NO_HISTORY) {
            h.append("<div class=\"tracking-message\"><h3>Status: Label Created, not yet in system</h3>")
                    .append("<p>The sender created a shipping label, but USPS has not yet received the item.</p></div>\n");
        } else if (p.variant() == Variant.NOT_FOUND) {
            h.append("<div class=\"tracking-message\"><h3>Status Not Available</h3>")
                    .append("<p>The Postal Service could not locate the tracking information for your request. Please verify your tracking number and try again later.</p></div>\n");
        } else {
            h.append("<div class=\"tracking-progress-bar-status-container\">\n<div class=\"delivery_status\"><h2 class=\"banner-content\">")
                    .append(esc(p.banner())).append("</h2></div>\n");
            if (p.expectedValue() != null) {
                h.append("<div class=\"expected_delivery\"><div class=\"label\">").append(esc(p.expectedLabel()))
                        .append("</div><div class=\"date\">").append(esc(p.expectedValue())).append("</div></div>\n");
            }
            if (p.summaryDuplicate() && !p.steps().isEmpty()) {
                h.append("<div class=\"latest-update\">").append(step(p.steps().get(0))).append("</div>\n");
            }
            h.append("</div>\n<div id=\"trackingHistory_1\" class=\"track-bar-container tracking-history\">\n<h3>Tracking History</h3>\n");
            int visible = Math.min(p.visibleSteps(), p.steps().size());
            for (int i = 0; i < visible; i++) h.append(step(p.steps().get(i)));
            if (visible < p.steps().size()) {
                h.append("<a class=\"see-all\" href=\"#trackingHistory_2\">See All Tracking History</a>\n")
                        .append("<div id=\"trackingHistory_2\" class=\"collapse hidden-history\" style=\"display:none\">\n");
                for (int i = visible; i < p.steps().size(); i++) h.append(step(p.steps().get(i)));
                h.append("</div>\n");
            }
            h.append("</div>\n");
        }
        h.append("</main>\n<footer><p>Copyright &copy; 2025 USPS. All Rights Reserved.</p></footer>\n</body></html>\n");
        return h.toString();
    }

    private static String step(Step s) {
        StringBuilder b = new StringBuilder("<div class=\"tb-step\"><div class=\"tb-status-detail\">").append(esc(s.description())).append("</div>");
        if (s.location() != null) b.append("<div class=\"tb-location\"><span>").append(esc(s.location())).append("</span></div>");
        else b.append("<div class=\"tb-location\"></div>");
        b.append("<div class=\"tb-date\"><span>").append(esc(s.date())).append(s.time() != null ? ", " + esc(s.time()) : "").append("</span></div></div>\n");
        return b.toString();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
