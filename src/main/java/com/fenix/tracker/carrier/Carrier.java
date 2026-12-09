package com.fenix.tracker.carrier;

import java.util.Locale;

/** Carriers we recognise by name. Only USPS is implemented end to end. */
public enum Carrier {
    USPS(true), UPS(false), FEDEX(false), DHL(false), ONTRAC(false), OTHER(false);

    private final boolean supported;

    Carrier(boolean supported) { this.supported = supported; }

    public boolean supported() { return supported; }

    /**
     * Normalises a free-text carrier name. Returns null for blank input; OTHER for unrecognised names.
     * "U.S.P.S.", "usps", "United States Postal Service", "USPS Priority Mail" all map to USPS.
     */
    public static Carrier fromName(String raw) {
        if (raw == null) return null;
        String k = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (k.isEmpty()) return null;
        if (k.contains("usps") || k.contains("postalservice") || k.equals("usmail") || k.equals("uspostal")) return USPS;
        if (k.equals("ups") || k.contains("unitedparcel") || k.startsWith("upsground") || k.equals("upsmi")) return UPS;
        if (k.contains("fedex") || k.contains("federalexpress")) return FEDEX;
        if (k.contains("dhl")) return DHL;
        if (k.contains("ontrac")) return ONTRAC;
        return OTHER;
    }
}
