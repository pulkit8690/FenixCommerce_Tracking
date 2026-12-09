package com.fenix.tracker.util;

import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses ISO-8601 durations (PT6H) and short forms (500ms, 20s, 2m, 6h, 1d). */
public final class Durations {
    private static final Pattern SHORT = Pattern.compile("^(\\d+(?:\\.\\d+)?)\\s*(ms|s|m|h|d)$", Pattern.CASE_INSENSITIVE);

    private Durations() {}

    public static Duration parse(String text) {
        String t = text.trim();
        if (t.regionMatches(true, 0, "P", 0, 1)) {
            return Duration.parse(t.toUpperCase());
        }
        Matcher m = SHORT.matcher(t);
        if (!m.matches()) throw new IllegalArgumentException("Bad duration: '" + text + "'");
        double v = Double.parseDouble(m.group(1));
        return switch (m.group(2).toLowerCase()) {
            case "ms" -> Duration.ofMillis((long) v);
            case "s" -> Duration.ofMillis((long) (v * 1000));
            case "m" -> Duration.ofMillis((long) (v * 60_000));
            case "h" -> Duration.ofMillis((long) (v * 3_600_000));
            default -> Duration.ofMillis((long) (v * 86_400_000));
        };
    }
}
