package com.fenix.tracker.store;

import com.fenix.tracker.util.Times;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

/** Carrier-wide pause state shared by all threads and processes (persisted: survives restarts). */
public final class CarrierStateRepo {
    private final Db db;

    public CarrierStateRepo(Db db) { this.db = db; }

    public List<String> pausedCarriers(Instant now) {
        return db.query("SELECT carrier FROM carrier_state WHERE paused_until IS NOT NULL AND paused_until > ?",
                rs -> rs.getString(1), Times.fmt(now));
    }

    public Instant pausedUntil(String carrier, Instant now) {
        String v = db.str("SELECT paused_until FROM carrier_state WHERE carrier=?", carrier);
        Instant i = Times.parse(v);
        return i != null && i.isAfter(now) ? i : null;
    }

    public static void pause(Connection c, String carrier, Instant until, String reason) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO carrier_state(carrier,paused_until,pause_reason) VALUES (?,?,?) "
                        + "ON CONFLICT(carrier) DO UPDATE SET "
                        + "paused_until = CASE WHEN carrier_state.paused_until IS NULL OR carrier_state.paused_until < excluded.paused_until "
                        + "THEN excluded.paused_until ELSE carrier_state.paused_until END, pause_reason=excluded.pause_reason")) {
            Db.bind(ps, carrier, Times.fmt(until), reason);
            ps.executeUpdate();
        }
    }

    public void clear(String carrier) {
        db.update("UPDATE carrier_state SET paused_until=NULL, pause_reason=NULL WHERE carrier=?", carrier);
    }
}
