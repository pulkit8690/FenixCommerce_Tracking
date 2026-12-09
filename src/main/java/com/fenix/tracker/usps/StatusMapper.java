package com.fenix.tracker.usps;

import com.fenix.tracker.domain.Status;

import java.util.Locale;

/** Maps USPS status wording to the normalised enum. Order matters (most specific first). */
public final class StatusMapper {
    private StatusMapper() {}

    public static Status map(String raw) {
        if (raw == null) return Status.UNKNOWN;
        String t = raw.toLowerCase(Locale.ROOT);
        if (t.contains("out for delivery")) return Status.OUT_FOR_DELIVERY;
        if (t.contains("return to sender") || t.contains("returned to sender") || t.contains("return to sender")) return Status.RETURN_TO_SENDER;
        if (t.contains("available for pickup") || t.contains("ready for pickup") || t.contains("pickup at usps")) return Status.AVAILABLE_FOR_PICKUP;
        if (t.contains("delivery attempted") || t.contains("attempted delivery") || t.contains("notice left")
                || t.contains("no authorized recipient available") || t.contains("unable to deliver")) return Status.DELIVERY_ATTEMPTED;
        if (t.contains("delivered") && !t.contains("undelivered") && !t.contains("not delivered")) return Status.DELIVERED;
        if (t.contains("alert") || t.contains("delayed") || t.contains("rescheduled") || t.contains("exception")
                || t.contains("undeliverable") || t.contains("held at") || t.contains("emergency") || t.contains("weather")) return Status.ALERT;
        if (t.contains("label created") || t.contains("pre-shipment") || t.contains("awaiting item")
                || t.contains("not yet in system") || t.contains("not yet in our system")) return Status.PRE_TRANSIT;
        if (t.contains("in transit") || t.contains("arrived") || t.contains("departed") || t.contains("accepted")
                || t.contains("processed") || t.contains("moving through") || t.contains("picked up") || t.contains("in-transit")
                || t.contains("arriving") || t.contains("depart") || t.contains("received") || t.contains("forwarded")) return Status.IN_TRANSIT;
        return Status.UNKNOWN;
    }
}
