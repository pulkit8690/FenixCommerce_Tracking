package com.fenix.tracker.cli;

import com.fenix.tracker.store.Db;
import com.fenix.tracker.util.Json;
import com.fenix.tracker.util.Mask;
import com.fenix.tracker.util.Times;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(name = "list", description = "List shipments (tracking numbers masked) with optional filters.")
class ListCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Option(names = "--status", description = "Filter by status, e.g. DELIVERED, OUT_FOR_DELIVERY.") String status;
    @Option(names = "--due", description = "Only shipments whose next check is due now (per the clock).") boolean due;
    @Option(names = "--failed", description = "Only shipments with failed attempts or a FAILED job.") boolean failed;
    @Option(names = "--terminal", description = "Only terminal (delivered) shipments.") boolean terminal;
    @Option(names = "--limit", description = "Max rows (default 50).") int limit = 50;
    @Option(names = "--json", description = "JSON output.") boolean json;

    @Override
    public Integer call() {
        StringBuilder sql = new StringBuilder("SELECT s.id,s.carrier,s.tracking_number,s.current_status,s.expected_delivery_date,"
                + "s.next_check_at,s.schedule_reason,s.consecutive_failures,s.is_terminal,COALESCE(j.state,'-') FROM shipments s "
                + "LEFT JOIN jobs j ON j.shipment_id=s.id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (status != null) { sql.append(" AND s.current_status=?"); args.add(status.toUpperCase()); }
        if (due) { sql.append(" AND s.is_terminal=0 AND s.next_check_at<=?"); args.add(Times.fmt(root.clock().instant())); }
        if (failed) sql.append(" AND (s.consecutive_failures>0 OR j.state='FAILED')");
        if (terminal) sql.append(" AND s.is_terminal=1");
        sql.append(" ORDER BY s.id LIMIT ").append(Math.max(1, limit));
        Db db = root.db();
        List<Map<String, Object>> rows = db.query(sql.toString(), rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong(1));
            m.put("carrier", rs.getString(2));
            m.put("tracking", Mask.tracking(rs.getString(3)));
            m.put("status", rs.getString(4));
            m.put("expected", rs.getString(5));
            m.put("nextCheckUtc", rs.getString(6));
            m.put("reason", rs.getString(7));
            m.put("failures", rs.getInt(8));
            m.put("terminal", rs.getInt(9) == 1);
            m.put("job", rs.getString(10));
            return m;
        }, args.toArray());
        if (json) {
            System.out.println(Json.pretty(rows));
            return 0;
        }
        System.out.printf("%-5s %-6s %-24s %-20s %-11s %-25s %-24s %-5s %s%n", "id", "carr", "tracking", "status", "expected",
                "next check (UTC)", "reason", "fails", "job");
        for (var m : rows) {
            System.out.printf("%-5s %-6s %-24s %-20s %-11s %-25s %-24s %-5s %s%n", m.get("id"), m.get("carrier"), m.get("tracking"),
                    m.get("status"), orDash(m.get("expected")), orDash(m.get("nextCheckUtc")), orDash(m.get("reason")), m.get("failures"), m.get("job"));
        }
        System.out.println(rows.size() + " row(s)" + (rows.size() == limit ? " (limit reached; use --limit)" : ""));
        return 0;
    }

    private static Object orDash(Object o) { return o == null ? "-" : o; }
}
