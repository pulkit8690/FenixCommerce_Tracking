package com.fenix.tracker.carrier;

import java.util.regex.Pattern;

/**
 * Normalisation and format validation of tracking numbers. Tracking numbers are always Strings:
 * leading zeros are significant and values mangled by spreadsheets (scientific notation) are rejected.
 */
public final class TrackingNumberValidator {
    private static final Pattern SCI = Pattern.compile("^[+-]?\\d+(\\.\\d+)?[eE][+-]?\\d+$");
    private static final Pattern DIGITS = Pattern.compile("^\\d+$");
    private static final Pattern S10 = Pattern.compile("^[A-Z]{2}\\d{9}[A-Z]{2}$");
    private static final Pattern UPS = Pattern.compile("^1Z[0-9A-Z]{16}$");

    private TrackingNumberValidator() {}

    public record Result(boolean valid, String reason) {
        static Result ok() { return new Result(true, null); }
        static Result bad(String r) { return new Result(false, r); }
    }

    /** Trim, drop an Excel text-prefix apostrophe, remove all internal whitespace, upper-case letters. */
    public static String normalize(String raw) {
        if (raw == null) return "";
        String s = raw.replace((char) 160, (char) 32).trim();
        if (s.startsWith("'")) s = s.substring(1);
        return s.replaceAll("\\s+", "").toUpperCase();
    }

    /** True when the (normalised) value looks like a number a spreadsheet converted to floating point. */
    public static boolean looksLikeScientificNotation(String normalized) {
        return SCI.matcher(normalized).matches();
    }

    /** Validates USPS formats: 20-22 digit IMpb (also 26/30 digit with 420+ZIP prefix), 13-char S10 ending US, 10-digit. */
    public static Result validateUsps(String n) {
        if (n.isEmpty()) return Result.bad("empty tracking number");
        if (looksLikeScientificNotation(n)) return Result.bad("scientific notation (spreadsheet-mangled number)");
        if (S10.matcher(n).matches()) {
            return n.endsWith("US") ? Result.ok() : Result.bad("S10 number is not a US-origin (US suffix) number");
        }
        if (!DIGITS.matcher(n).matches()) return Result.bad("not a USPS format (unexpected characters)");
        int len = n.length();
        if (len >= 20 && len <= 22) return Result.ok();
        if ((len == 26 || len == 30) && n.startsWith("420")) return Result.ok();
        if (len == 10) return Result.ok();
        return Result.bad("not a USPS format (" + len + " digits)");
    }

    /** Best-effort carrier detection when the CSV carrier is blank. Returns null if ambiguous or unknown. */
    public static Carrier detectCarrier(String n) {
        if (n.isEmpty() || looksLikeScientificNotation(n)) return null;
        if (S10.matcher(n).matches() && n.endsWith("US")) return Carrier.USPS;
        if (UPS.matcher(n).matches()) return Carrier.UPS;
        if (DIGITS.matcher(n).matches()) {
            int len = n.length();
            if (n.startsWith("9") && len >= 20 && len <= 22) return Carrier.USPS;
            if (n.startsWith("420") && (len == 26 || len == 30)) return Carrier.USPS;
            if (len == 12 || len == 15) return Carrier.FEDEX;
        }
        return null; // e.g. 10-digit numbers are ambiguous (USPS vs DHL)
    }
}
