package com.fenix.tracker.store;

import com.fenix.tracker.domain.ParsedScan;
import com.fenix.tracker.schedule.ScanView;
import com.fenix.tracker.util.Times;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Scan storage. Identity is (shipment_id, event_key) with INSERT OR IGNORE: a repeated page adds nothing, and a scan
 * whose timestamp is older than the newest stored scan is still inserted because timestamps are never compared.
 */
public final class EventRepo {
    private final Db db;

    public EventRepo(Db db) { this.db = db; }

    public record EventRow(long id, String description, String dateRaw, String timeRaw, String locationRaw,
                           String localDateTime, String timezone, String tzStatus, Instant firstSeenAt, Long sourceFetchId) { }

    /** Inserts the scans of one page; returns how many were new. Must run inside the caller's transaction. */
    public static int insertAll(Connection c, long shipmentId, List<ParsedScan> scans, Instant seenAt, long fetchId) throws SQLException {
        int added = 0;
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT OR IGNORE INTO scan_events(shipment_id,event_key,description_raw,event_date_raw,event_time_raw,location_raw,"
                        + "scan_local_date,scan_local_datetime,scan_timezone,scan_tz_status,page_seq,first_seen_at,source_fetch_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,NULL,'UNKNOWN',?,?,?)")) {
            for (ParsedScan s : scans) {
                String ldt = (s.localDate() != null && s.localTime() != null) ? s.localDate().atTime(s.localTime()).toString() : null;
                Db.bind(ps, shipmentId, s.eventKey(), s.description(), s.dateRaw(), s.timeRaw(), s.locationRaw(),
                        s.localDate() == null ? null : s.localDate().toString(), ldt, s.seq(), Times.fmt(seenAt), fetchId);
                added += ps.executeUpdate();
            }
        }
        return added;
    }

    /** Scheduler's view of all stored scans of a shipment (read on the caller's connection). */
    public static List<ScanView> views(Connection c, long shipmentId) throws SQLException {
        List<ScanView> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT description_raw, scan_local_date, scan_local_datetime, first_seen_at, source_fetch_id, page_seq "
                        + "FROM scan_events WHERE shipment_id=?")) {
            ps.setLong(1, shipmentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String d = rs.getString(2);
                    String dt = rs.getString(3);
                    long fid = rs.getLong(5);
                    boolean fidNull = rs.wasNull();
                    int seq = rs.getInt(6);
                    boolean seqNull = rs.wasNull();
                    out.add(new ScanView(rs.getString(1), d == null ? null : LocalDate.parse(d),
                            dt == null ? null : java.time.LocalDateTime.parse(dt).toLocalTime(), Times.parse(rs.getString(4)),
                            fidNull ? null : fid, seqNull ? null : seq));
                }
            }
        }
        return out;
    }

    public List<EventRow> history(long shipmentId) {
        return db.query("SELECT id,description_raw,event_date_raw,event_time_raw,location_raw,scan_local_datetime,scan_timezone,"
                        + "scan_tz_status,first_seen_at,source_fetch_id FROM scan_events WHERE shipment_id=? "
                        + "ORDER BY scan_local_date IS NULL, scan_local_date, COALESCE(substr(scan_local_datetime,12),'00:00'), page_seq DESC, id",
                rs -> {
                    long f = rs.getLong(10);
                    return new EventRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                            rs.getString(6), rs.getString(7), rs.getString(8), Times.parse(rs.getString(9)), rs.wasNull() ? null : f);
                }, shipmentId);
    }

    public long count(long shipmentId) { return db.count("SELECT COUNT(*) FROM scan_events WHERE shipment_id=?", shipmentId); }
}
