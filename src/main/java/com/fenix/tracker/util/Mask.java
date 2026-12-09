package com.fenix.tracker.util;

/** Masks tracking numbers for logs and CLI output: keeps first 4 and last 4 characters. */
public final class Mask {
    private Mask() {}

    public static String tracking(String n) {
        if (n == null) return "";
        if (n.length() <= 8) return "*".repeat(n.length());
        return n.substring(0, 4) + "*".repeat(n.length() - 8) + n.substring(n.length() - 4);
    }
}
