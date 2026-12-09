package com.fenix.tracker.util;

import java.io.PrintStream;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;

/** Minimal stderr logger. Callers must mask tracking numbers via {@link Mask}. */
public final class Log {
    public static volatile boolean debug = false;
    public static volatile boolean quiet = false;
    private static final PrintStream OUT = System.err;

    private Log() {}

    public static void info(String fmt, Object... a) { emit("INFO ", fmt, a); }
    public static void warn(String fmt, Object... a) { emit("WARN ", fmt, a); }
    public static void error(String fmt, Object... a) { emit("ERROR", fmt, a); }
    public static void debug(String fmt, Object... a) { if (debug) emit("DEBUG", fmt, a); }

    private static void emit(String lvl, String fmt, Object[] a) {
        if (quiet && !lvl.startsWith("ERROR")) return;
        String msg = a.length == 0 ? fmt : String.format(fmt, a);
        OUT.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + " " + lvl + " [" + Thread.currentThread().getName() + "] " + msg);
    }
}
