package com.fenix.tracker.store;

import com.fenix.tracker.domain.Shipment;
import com.fenix.tracker.domain.Status;
import com.fenix.tracker.util.Times;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public final class ShipmentRepo {
    private final Db db;

    public ShipmentRepo(Db db) { this.db = db; }

    public static Shipment map(ResultSet rs) throws SQLException {
        String exp = rs.getString("expected_delivery_date");
        return new Shipment(
                rs.getLong("id"), rs.getString("carrier"), rs.getString("tracking_number"),
                rs.getString("dest_timezone"), rs.getString("timezone_source"),
                Status.parse(rs.getString("current_status")), rs.getString("status_raw_text"),
                exp == null ? null : LocalDate.parse(exp), rs.getString("expected_delivery_raw_text"),
                rs.getInt("is_terminal") == 1,
                Times.parse(rs.getString("last_check_at")), Times.parse(rs.getString("last_success_at")),
                rs.getString("last_error"), Times.parse(rs.getString("last_error_at")),
                rs.getInt("consecutive_failures"), Times.parse(rs.getString("next_check_at")),
                rs.getString("schedule_reason"), Times.parse(rs.getString("created_at")), Times.parse(rs.getString("updated_at")));
    }

    public Shipment byId(long id) {
        return db.one("SELECT * FROM shipments WHERE id=?", ShipmentRepo::map, id);
    }

    public Shipment find(String carrier, String tracking) {
        return db.one("SELECT * FROM shipments WHERE carrier=? AND tracking_number=?", ShipmentRepo::map, carrier, tracking);
    }

    public List<Shipment> all() {
        return db.query("SELECT * FROM shipments ORDER BY id", ShipmentRepo::map);
    }

    /** Inserts a new shipment (due immediately) on the given connection; returns its id. Caller creates the job. */
    public static long insertNew(Connection c, String carrier, String tracking, String tz, String tzSource, Instant now)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO shipments(carrier,tracking_number,dest_timezone,timezone_source,current_status,is_terminal,"
                        + "next_check_at,schedule_reason,created_at,updated_at) VALUES (?,?,?,?,?,0,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            Db.bind(ps, carrier, tracking, tz, tzSource, Status.UNKNOWN.name(), Times.fmt(now), "INITIAL_CHECK",
                    Times.fmt(now), Times.fmt(now));
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) { rs.next(); return rs.getLong(1); }
        }
    }
}
