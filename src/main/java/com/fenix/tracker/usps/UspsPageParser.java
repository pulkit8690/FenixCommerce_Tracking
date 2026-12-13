package com.fenix.tracker.usps;

import com.fenix.tracker.domain.ParsedScan;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.domain.TrackingSnapshot;
import com.fenix.tracker.domain.TrackingSnapshot.Kind;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneOffset;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure parser: HTML string + retrieval time -> {@link TrackingSnapshot}. Never throws on missing optional fields.
 *
 * <p>Strategy: several selectors per datum, then text fallbacks. Selectors are modelled on the public USPS results page
 * (".delivery_status .banner-content", ".expected_delivery", ".tb-step" with ".tb-status-detail" / ".tb-location" /
 * ".tb-date") and must be re-confirmed against a live page (see docs/ASSUMPTIONS.md).
 * All ".tb-step" elements anywhere in the document are read, including collapsed / "see all" sections
 * that are present in the HTML but hidden by CSS.
 */
public final class UspsPageParser {
    private static final String[] STATUS_SELECTORS = {
            ".delivery_status .banner-content", ".delivery_status h2", ".status_feed .banner-content",
            ".tracking-progress-bar-status-container .tb-status", ".banner-content", "[data-testid=tracking-status]"};
    private static final String[] EXPECTED_SELECTORS = {
            ".expected_delivery", ".expected-delivery", ".delivery_date", ".date-delivery", "[class*=expected_delivery]"};
    private static final String[] STEP_SELECTORS = {".tb-step", ".tracking-history-item", "li.history-event"};

    private static final Pattern MONTH_DATE = Pattern.compile(
            "(?i)\\b(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?(?:,?\\s+(\\d{4}))?");
    private static final Pattern NUMERIC_DATE = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})/(\\d{4})\\b");
    private static final Pattern TIME = Pattern.compile("(?i)\\b(\\d{1,2}):(\\d{2})\\s*([ap])\\.?m\\.?");
    private static final Pattern EXPECTED_TEXT = Pattern.compile(
            "(?i)((?:Expected|Scheduled|Rescheduled|Updated|New)\\s+Delivery(?:\\s+Day)?(?:\\s+by)?|Delivery\\s+(?:Rescheduled|Delayed)|Delayed)[^|\\n]{0,90}");

    private static final String[] NO_HISTORY_MARKERS = {
            "label created, not yet in system", "status not available", "could not locate the tracking information",
            "not yet in our system", "no tracking history", "tracking information is not available", "shipping label created",
            "pre-shipment", "tracking number is not valid", "no record of that item", "we could not find"};
    private static final String[] DENIED_MARKERS = {
            "access denied", "captcha", "unusual traffic", "request blocked", "px-captcha", "are you a robot",
            "verify you are human", "automated access", "your request was blocked", "errors.edgesuite.net"};
    // Observed in an Akamai challenge returned as HTTP 200 by the USPS public endpoint. Either string alone is too
    // broad, so require both and never classify a page that already has tracking structure as blocked.
    private static final String[] AKAMAI_CHALLENGE_MARKERS = {"originalheaders", "ja4"};

    private UspsPageParser() {}

    public static boolean isAccessDenied(String html) {
        if (html == null) return false;
        String low = html.length() > 60_000 ? html.substring(0, 60_000).toLowerCase(Locale.ROOT) : html.toLowerCase(Locale.ROOT);
        // a real tracking page never contains these; the page title/body of a block page does
        boolean looksLikeTracking = low.contains("tb-step") || low.contains("delivery_status");
        if (looksLikeTracking) return false;
        for (String m : DENIED_MARKERS) if (low.contains(m)) return true;
        for (String m : AKAMAI_CHALLENGE_MARKERS) if (!low.contains(m)) return false;
        return true;
    }

    public static TrackingSnapshot parse(String html, Instant retrievedAt) {
        if (html == null || html.isBlank()) return TrackingSnapshot.of(Kind.PARSE_ERROR, retrievedAt, "empty body");
        if (isAccessDenied(html)) return TrackingSnapshot.of(Kind.ACCESS_DENIED, retrievedAt, "access-denied / bot-protection page");
        Document doc;
        try { doc = Jsoup.parse(html); } catch (RuntimeException e) {
            return TrackingSnapshot.of(Kind.PARSE_ERROR, retrievedAt, "unparseable HTML: " + e.getMessage());
        }
        List<ParsedScan> scans = extractScans(doc);
        String statusRaw = extractStatus(doc);
        String bodyText = norm(doc.body() == null ? doc.text() : doc.body().text());
        String low = bodyText.toLowerCase(Locale.ROOT);

        Status status = statusRaw == null ? Status.UNKNOWN : StatusMapper.map(statusRaw);
        if (status == Status.UNKNOWN && statusRaw == null && !scans.isEmpty()) {
            status = StatusMapper.map(scans.get(0).description());
        }

        Expected exp = extractExpected(doc, bodyText, retrievedAt);

        boolean structure = statusRaw != null || !scans.isEmpty();
        if (!structure) {
            for (String m : NO_HISTORY_MARKERS) {
                if (low.contains(m)) {
                    boolean label = low.contains("label created") || low.contains("pre-shipment") || low.contains("shipping label created");
                    String raw = label ? "Label Created, not yet in system" : "Status Not Available";
                    return new TrackingSnapshot(Kind.NO_HISTORY, label ? Status.PRE_TRANSIT : Status.UNKNOWN, raw,
                            exp.date, exp.raw, List.of(), retrievedAt, "no tracking history yet: '" + m + "'");
                }
            }
            return TrackingSnapshot.of(Kind.PARSE_ERROR, retrievedAt,
                    "page structure not recognised (no status banner, no scan steps, no known no-history message)");
        }
        // Valid page with only a pre-shipment status and no scans = no history yet (not an error).
        if (scans.isEmpty() && (status == Status.PRE_TRANSIT || status == Status.UNKNOWN)) {
            return new TrackingSnapshot(Kind.NO_HISTORY, status, statusRaw, exp.date, exp.raw, List.of(), retrievedAt,
                    "status present but no scan history yet");
        }
        return new TrackingSnapshot(Kind.OK, status, statusRaw, exp.date, exp.raw, scans, retrievedAt, null);
    }

    // ------------------------------------------------------------------ status

    private static String extractStatus(Document doc) {
        for (String sel : STATUS_SELECTORS) {
            Element e = doc.selectFirst(sel);
            if (e != null) {
                String t = norm(e.text());
                if (!t.isEmpty()) return t;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ scans

    private static List<ParsedScan> extractScans(Document doc) {
        Elements steps = new Elements();
        for (String sel : STEP_SELECTORS) {
            steps = doc.select(sel);
            if (!steps.isEmpty()) break;
        }
        List<ParsedScan> out = new ArrayList<>();
        Set<String> seen = new HashSet<>(); // identical scan listed twice on one page counts once
        for (Element step : steps) {
            if (step.select(".tb-step").size() > 1) continue; // wrapper containing steps
            String desc = firstText(step, ".tb-status-detail", ".tb-status", ".status-detail", ".description");
            if (desc == null) continue;
            String dateText = firstText(step, ".tb-date", ".scan-date", ".date-time", "time");
            String loc = firstText(step, ".tb-location", ".scan-location", ".location");
            String dateRaw = null, timeRaw = null;
            LocalDate ld = null;
            LocalTime lt = null;
            if (dateText != null) {
                Matcher dm = MONTH_DATE.matcher(dateText);
                Matcher nm = NUMERIC_DATE.matcher(dateText);
                if (dm.find()) {
                    dateRaw = dm.group().trim();
                    ld = toDate(dm.group(1), dm.group(2), dm.group(3), null);
                } else if (nm.find()) {
                    dateRaw = nm.group();
                    try { ld = LocalDate.of(Integer.parseInt(nm.group(3)), Integer.parseInt(nm.group(1)), Integer.parseInt(nm.group(2))); }
                    catch (RuntimeException ignored) { }
                }
                Matcher tm = TIME.matcher(dateText);
                if (tm.find()) {
                    timeRaw = tm.group().trim();
                    try {
                        int h = Integer.parseInt(tm.group(1)) % 12;
                        if (tm.group(3).equalsIgnoreCase("p")) h += 12;
                        lt = LocalTime.of(h, Integer.parseInt(tm.group(2)));
                    } catch (RuntimeException ignored) { }
                }
                if (dateRaw == null && timeRaw == null) dateRaw = dateText; // keep unparseable wording rather than lose it
            }
            ParsedScan scan = new ParsedScan(desc, dateRaw, timeRaw, loc, ld, lt, out.size());
            if (seen.add(scan.eventKey())) out.add(scan);
        }
        return out;
    }

    private static String firstText(Element root, String... selectors) {
        for (String s : selectors) {
            Element e = root.selectFirst(s);
            if (e != null) {
                String t = norm(e.text());
                if (!t.isEmpty()) return t;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ expected delivery

    private record Expected(LocalDate date, String raw) { }

    private static Expected extractExpected(Document doc, String bodyText, Instant retrievedAt) {
        String raw = null;
        for (String sel : EXPECTED_SELECTORS) {
            Element e = doc.selectFirst(sel);
            if (e != null) {
                String t = norm(e.text());
                if (!t.isEmpty()) { raw = t; break; }
            }
        }
        if (raw == null) {
            // text fallback limited to the headline area before the scan history, if we can identify it
            Element banner = doc.selectFirst(".delivery_status, .tracking-progress-bar-status-container, .status_feed");
            String scope = banner != null ? norm(banner.text()) : bodyText;
            Matcher m = EXPECTED_TEXT.matcher(scope);
            if (m.find()) raw = norm(m.group());
        }
        if (raw == null) return new Expected(null, null);
        return new Expected(parseDateText(raw, retrievedAt), raw);
    }

    /** First date in the text; a missing year is resolved to the year that places it closest to the retrieval time. */
    static LocalDate parseDateText(String text, Instant retrievedAt) {
        Matcher m = MONTH_DATE.matcher(text);
        if (m.find()) return toDate(m.group(1), m.group(2), m.group(3), retrievedAt);
        Matcher n = NUMERIC_DATE.matcher(text);
        if (n.find()) {
            try { return LocalDate.of(Integer.parseInt(n.group(3)), Integer.parseInt(n.group(1)), Integer.parseInt(n.group(2))); }
            catch (RuntimeException e) { return null; }
        }
        return null;
    }

    private static LocalDate toDate(String mon, String day, String year, Instant retrievedAt) {
        try {
            Month month = monthOf(mon);
            int d = Integer.parseInt(day);
            if (year != null) return LocalDate.of(Integer.parseInt(year), month, d);
            if (retrievedAt == null) return null;
            LocalDate ref = retrievedAt.atZone(ZoneOffset.UTC).toLocalDate();
            LocalDate best = null;
            for (int y = ref.getYear() - 1; y <= ref.getYear() + 1; y++) {
                LocalDate cand;
                try { cand = LocalDate.of(y, month, d); } catch (RuntimeException e) { continue; }
                if (best == null || Math.abs(cand.toEpochDay() - ref.toEpochDay()) < Math.abs(best.toEpochDay() - ref.toEpochDay())) best = cand;
            }
            return best;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Month monthOf(String s) {
        String p = s.toLowerCase(Locale.ROOT).substring(0, 3);
        for (Month m : Month.values()) {
            if (m.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).toLowerCase(Locale.ROOT).equals(p)) return m;
        }
        throw new IllegalArgumentException(s);
    }

    private static String norm(String s) {
        return s == null ? "" : s.replace((char) 160, (char) 32).replaceAll("\\s+", " ").trim();
    }
}
