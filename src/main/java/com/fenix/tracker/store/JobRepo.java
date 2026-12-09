package com.fenix.tracker.store;

import com.fenix.tracker.util.Times;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;

/** Durable queue operations (claiming lives in {@code worker.JobClaimer}). */
public final class JobRepo {
    private final Db db;

    public JobRepo(Db db) { this.db = db; }

    /** Creates or resets the single job of a shipment to PENDING at dueAt (on an existing connection). */
    public static void upsertPending(Connection c, long shipmentId, String carrier, Instant dueAt, int priority, Instant now)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO jobs(shipment_id,carrier,due_at,priority,state,attempts,enqueued_at) VALUES (?,?,?,?, 'PENDING',0,?) "
                        + "ON CONFLICT(shipment_id) DO UPDATE SET due_at=excluded.due_at, priority=excluded.priority, "
                        + "state='PENDING', lease_owner=NULL, lease_expires_at=NULL, attempts=0, enqueued_at=excluded.enqueued_at")) {
            Db.bind(ps, shipmentId, carrier, Times.fmt(dueAt), priority, Times.fmt(now));
            ps.executeUpdate();
        }
    }

    public long countByState(String state) { return db.count("SELECT COUNT(*) FROM jobs WHERE state=?", state); }
}
