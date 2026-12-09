package com.fenix.tracker.store;

import com.fenix.tracker.util.Times;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

public record Job(long id, long shipmentId, String carrier, Instant dueAt, int priority, String state, String leaseOwner,
                  Instant leaseExpiresAt, int attempts, String lastError, Instant enqueuedAt, Instant claimedAt,
                  Instant requestStartedAt) {

    public static Job map(ResultSet rs) throws SQLException {
        return new Job(rs.getLong("id"), rs.getLong("shipment_id"), rs.getString("carrier"), Times.parse(rs.getString("due_at")),
                rs.getInt("priority"), rs.getString("state"), rs.getString("lease_owner"),
                Times.parse(rs.getString("lease_expires_at")), rs.getInt("attempts"), rs.getString("last_error"),
                Times.parse(rs.getString("enqueued_at")), Times.parse(rs.getString("claimed_at")),
                Times.parse(rs.getString("request_started_at")));
    }
}
