package com.fenix.tracker.worker;

import com.fenix.tracker.store.Db;
import com.fenix.tracker.store.Job;
import com.fenix.tracker.util.Times;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Atomic job claiming. One short BEGIN IMMEDIATE transaction runs a single
 * {@code UPDATE ... WHERE id=(SELECT ... LIMIT 1) RETURNING *}, so two threads (or processes) can never claim the same
 * job. Expired leases (crashed workers) are claimable again.
 *
 * <p>Fairness: delivery-day jobs (priority 0) are preferred, but after {@code priorityBurst} consecutive priority-0
 * claims by this claimer, the next claim prefers a normal (priority 1) job if one is due. Six-hour checks therefore get at
 * least 1 of every (burst+1) claims while there is a backlog of both.
 */
public final class JobClaimer {
    private final Db db;
    private final int priorityBurst;
    private final AtomicInteger consecutivePriority0 = new AtomicInteger();

    public JobClaimer(Db db, int priorityBurst) {
        this.db = db;
        this.priorityBurst = Math.max(1, priorityBurst);
    }

    public Job claim(String owner, Instant now, Duration lease, List<String> excludedCarriers) {
        boolean preferNormal = consecutivePriority0.get() >= priorityBurst;
        Job j = claimOne(owner, now, lease, excludedCarriers, preferNormal);
        if (j == null) return null;
        if (j.priority() == 0) consecutivePriority0.incrementAndGet();
        else consecutivePriority0.set(0);
        return j;
    }

    private Job claimOne(String owner, Instant now, Duration lease, List<String> excluded, boolean preferNormal) {
        String order = preferNormal ? "priority DESC, due_at ASC, id ASC" : "priority ASC, due_at ASC, id ASC";
        StringBuilder sql = new StringBuilder(
                "UPDATE jobs SET state='LEASED', lease_owner=?, lease_expires_at=?, claimed_at=?, attempts=attempts+1 "
                        + "WHERE id = (SELECT id FROM jobs WHERE ((state='PENDING' AND due_at<=?) OR (state='LEASED' AND lease_expires_at<?))");
        List<Object> args = new ArrayList<>();
        args.add(owner);
        args.add(Times.fmt(now.plus(lease)));
        args.add(Times.fmt(now));
        args.add(Times.fmt(now));
        args.add(Times.fmt(now));
        if (!excluded.isEmpty()) {
            sql.append(" AND carrier NOT IN (").append("?,".repeat(excluded.size()), 0, excluded.size() * 2 - 1).append(")");
            args.addAll(excluded);
        }
        sql.append(" ORDER BY ").append(order).append(" LIMIT 1) RETURNING *");
        return db.tx(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                Db.bind(ps, args.toArray());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Job.map(rs) : null;
                }
            }
        });
    }

    /** Gives a leased job back without penalty (same due time). Guarded by lease owner. */
    public void release(Job job, String owner) {
        db.update("UPDATE jobs SET state='PENDING', lease_owner=NULL, lease_expires_at=NULL WHERE id=? AND lease_owner=? AND state='LEASED'",
                job.id(), owner);
    }

    /** Releases every job still leased by the given owner prefix (graceful shutdown). */
    public int releaseAll(String ownerPrefix) {
        return db.update("UPDATE jobs SET state='PENDING', lease_owner=NULL, lease_expires_at=NULL WHERE state='LEASED' AND lease_owner LIKE ?",
                ownerPrefix + "%");
    }
}
