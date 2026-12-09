package com.fenix.tracker.schedule;

import com.fenix.tracker.domain.Shipment;

import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * Destination zone for "today". Missing/invalid zone -> configured fallback (default America/New_York: the earliest
 * contiguous-US zone, so start-of-delivery-day checks are never late for continental shipments; cost: up to 3 h
 * early for Pacific destinations, which only means a few extra checks). The source is exposed so it can be shown.
 */
public final class TimezoneResolver {
    private TimezoneResolver() {}

    public record Resolved(ZoneId zone, String source) { }

    public static Resolved resolve(Shipment s, ScheduleConfig cfg) {
        if (s.destTimezone() != null) {
            try { return new Resolved(ZoneId.of(s.destTimezone()), "CSV"); }
            catch (DateTimeException ignored) { /* fall through to fallback */ }
        }
        return new Resolved(cfg.fallbackZone(), "FALLBACK");
    }
}
