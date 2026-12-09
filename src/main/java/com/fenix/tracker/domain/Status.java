package com.fenix.tracker.domain;

public enum Status {
    PRE_TRANSIT, IN_TRANSIT, OUT_FOR_DELIVERY, DELIVERED, DELIVERY_ATTEMPTED, ALERT,
    RETURN_TO_SENDER, AVAILABLE_FOR_PICKUP, UNKNOWN;

    public boolean terminal() { return this == DELIVERED; }

    public static Status parse(String s) {
        if (s == null) return UNKNOWN;
        try { return valueOf(s); } catch (IllegalArgumentException e) { return UNKNOWN; }
    }
}
