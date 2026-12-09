package com.fenix.tracker.cli;

import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.domain.Shipment;
import com.fenix.tracker.schedule.ScheduleConfig;
import com.fenix.tracker.schedule.TimezoneResolver;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.store.EventRepo;
import com.fenix.tracker.store.Job;
import com.fenix.tracker.store.ShipmentRepo;
import com.fenix.tracker.util.Times;

import java.io.PrintStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Renders one shipment: status, schedule, full event history. The only place that prints a full tracking number. */
public final class ShowReport {
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss zzz (xxx)");

    private ShowReport() {}

    public static Shipment find(Db db, String tracking) {
        String n = com.fenix.tracker.carrier.TrackingNumberValidator.normalize(tracking);
        return db.one("SELECT * FROM shipments WHERE tracking_number=? ORDER BY id LIMIT 1", ShipmentRepo::map, n);
    }

    public static Map<String, Object> data(Db db, Shipment s, AppConfig cfg) {
        ScheduleConfig sc = ScheduleConfig.from(cfg);
        var tz = TimezoneResolver.resolve(s, sc);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id());
        m.put("carrier", s.carrier());
        m.put("trackingNumber", s.trackingNumber());
        m.put("status", s.status().name());
        m.put("statusRaw", s.statusRawText());
        m.put("expectedDeliveryDate", s.expectedDeliveryDate() == null ? null : s.expectedDeliveryDate().toString());
        m.put("expectedDeliveryRaw", s.expectedDeliveryRawText());
        m.put("destinationTimezone", tz.zone().getId());
        m.put("timezoneSource", tz.source());
        m.put("terminal", s.terminal());
        m.put("lastCheckAt", Times.fmt(s.lastCheckAt()));
        m.put("lastSuccessAt", Times.fmt(s.lastSuccessAt()));
        m.put("lastError", s.lastError());
        m.put("lastErrorAt", Times.fmt(s.lastErrorAt()));
        m.put("consecutiveFailures", s.consecutiveFailures());
        m.put("nextCheckAtUtc", Times.fmt(s.nextCheckAt()));
        m.put("nextCheckAtLocal", s.nextCheckAt() == null ? null : s.nextCheckAt().atZone(tz.zone()).format(LOCAL));
        m.put("scheduleReason", s.scheduleReason());
        Job job = db.one("SELECT * FROM jobs WHERE shipment_id=?", Job::map, s.id());
        m.put("job", job == null ? null : job.state() + (job.dueAt() == null ? "" : " due " + Times.fmt(job.dueAt())));
        List<Map<String, Object>> evs = new ArrayList<>();
        for (var e : new EventRepo(db).history(s.id())) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("description", e.description());
            x.put("date", e.dateRaw());
            x.put("time", e.timeRaw());
            x.put("location", e.locationRaw());
            x.put("scanLocalDateTime", e.localDateTime());
            x.put("scanTimezone", e.timezone());
            x.put("scanTzStatus", e.tzStatus());
            x.put("firstSeenAtUtc", Times.fmt(e.firstSeenAt()));
            evs.add(x);
        }
        m.put("events", evs);
        return m;
    }

    @SuppressWarnings("unchecked")
    public static void print(Db db, Shipment s, AppConfig cfg, PrintStream out, boolean withFetches) {
        Map<String, Object> d = data(db, s, cfg);
        out.println("============================================================");
        out.printf("Shipment #%d  %s  %s%n", s.id(), s.carrier(), s.trackingNumber());
        out.println("============================================================");
        out.printf("Status             : %s%s%n", d.get("status"), s.statusRawText() == null ? "" : "  (\"" + s.statusRawText() + "\")");
        out.printf("Expected delivery  : %s%n", s.expectedDeliveryDate() == null ? "- (none shown)"
                : s.expectedDeliveryDate() + (s.expectedDeliveryRawText() == null ? "" : "  (\"" + s.expectedDeliveryRawText() + "\")"));
        out.printf("Destination zone   : %s  [source: %s]%n", d.get("destinationTimezone"), d.get("timezoneSource"));
        out.printf("Terminal           : %s%n", s.terminal() ? "YES (delivered, polling stopped)" : "no");
        out.printf("Last attempt       : %s%n", orDash(d.get("lastCheckAt")));
        out.printf("Last success       : %s%n", orDash(d.get("lastSuccessAt")));
        out.printf("Last error         : %s%s%n", orDash(s.lastError()), s.lastErrorAt() == null ? "" : "  @ " + Times.fmt(s.lastErrorAt()));
        out.printf("Consecutive fails  : %d%n", s.consecutiveFailures());
        if (s.nextCheckAt() == null) {
            out.printf("Next check         : none%s%n", s.terminal() ? " (terminal)" : "");
        } else {
            out.printf("Next check (UTC)   : %s%n", d.get("nextCheckAtUtc"));
            out.printf("Next check (local) : %s%n", d.get("nextCheckAtLocal"));
        }
        out.printf("Schedule reason    : %s%n", orDash(s.scheduleReason()));
        out.printf("Job                : %s%n", orDash(d.get("job")));
        List<Map<String, Object>> evs = (List<Map<String, Object>>) d.get("events");
        out.printf("%nScan history (%d events, oldest first; times are the carrier's local wall-clock, zone not stated -> tz UNKNOWN):%n", evs.size());
        out.printf("  %-3s %-18s %-9s %-34s %-28s %-8s %s%n", "#", "date", "time", "description", "location", "tz", "first seen (UTC, retrieval)");
        int i = 1;
        for (var e : evs) {
            out.printf("  %-3d %-18s %-9s %-34s %-28s %-8s %s%n", i++, orDash(e.get("date")), orDash(e.get("time")),
                    clip(String.valueOf(e.get("description")), 34), clip(String.valueOf(orDash(e.get("location"))), 28),
                    e.get("scanTzStatus"), e.get("firstSeenAtUtc"));
        }
        if (withFetches) {
            out.printf("%nRecent fetches:%n");
            var rows = db.query("SELECT started_at,outcome,http_status,new_events_count,error_detail FROM fetches WHERE shipment_id=? "
                    + "ORDER BY id DESC LIMIT 8", rs -> String.format("  %s  %-14s http=%-4s new=%d %s", rs.getString(1), rs.getString(2),
                    rs.getString(3) == null ? "-" : rs.getString(3), rs.getInt(4), rs.getString(5) == null ? "" : clip(rs.getString(5), 60)), s.id());
            rows.forEach(out::println);
        }
        out.println();
    }

    private static Object orDash(Object o) { return o == null || String.valueOf(o).isEmpty() ? "-" : o; }

    private static String clip(String s, int n) { return s.length() <= n ? s : s.substring(0, n - 1) + "~"; }

    static ZoneId zone(Shipment s, AppConfig cfg) { return TimezoneResolver.resolve(s, ScheduleConfig.from(cfg)).zone(); }

    static Instant never() { return null; }
}
