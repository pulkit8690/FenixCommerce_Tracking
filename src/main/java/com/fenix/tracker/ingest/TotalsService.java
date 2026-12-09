package com.fenix.tracker.ingest;

import com.fenix.tracker.store.Db;
import com.fenix.tracker.util.Mask;

import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Batch totals: every input row is accounted for in exactly one outcome. */
public final class TotalsService {
    public record Line(long batch, int row, String carrier, String tracking, String reason) { }

    public record Totals(Long batchId, long rows, long tracked, long duplicate, long unsupported, long invalid,
                         List<Line> unsupportedRows, List<Line> invalidRows, Map<String, Long> shipmentsByStatus) {
        public boolean accountedFor() { return rows == tracked + duplicate + unsupported + invalid; }
    }

    private final Db db;

    public TotalsService(Db db) { this.db = db; }

    /** batchId == null: all batches combined. */
    public Totals compute(Long batchId) {
        String where = batchId == null ? "" : " WHERE batch_id=" + batchId;
        String and = batchId == null ? " WHERE" : " AND";
        long rows = db.count("SELECT COUNT(*) FROM input_rows" + where);
        long tracked = db.count("SELECT COUNT(*) FROM input_rows" + where + and + " outcome='TRACKED'");
        long dup = db.count("SELECT COUNT(*) FROM input_rows" + where + and + " outcome='DUPLICATE'");
        long uns = db.count("SELECT COUNT(*) FROM input_rows" + where + and + " outcome='UNSUPPORTED'");
        long inv = db.count("SELECT COUNT(*) FROM input_rows" + where + and + " outcome='INVALID'");
        Map<String, Long> byStatus = new LinkedHashMap<>();
        db.query("SELECT COALESCE(current_status,'UNKNOWN') s, COUNT(*) n FROM shipments GROUP BY s ORDER BY s",
                rs -> byStatus.put(rs.getString(1), rs.getLong(2)));
        return new Totals(batchId, rows, tracked, dup, uns, inv,
                lines("UNSUPPORTED", where, and), lines("INVALID", where, and), byStatus);
    }

    private List<Line> lines(String outcome, String where, String and) {
        return db.query("SELECT batch_id,row_number,COALESCE(norm_carrier,raw_carrier),COALESCE(norm_tracking,raw_tracking),reason FROM input_rows"
                        + where + and + " outcome='" + outcome + "' ORDER BY batch_id,row_number",
                rs -> new Line(rs.getLong(1), rs.getInt(2), rs.getString(3), Mask.tracking(rs.getString(4)), rs.getString(5)));
    }

    public Long latestBatch() {
        return db.one("SELECT MAX(id) FROM import_batches", rs -> {
            long v = rs.getLong(1);
            return rs.wasNull() ? null : v;
        });
    }

    public static void print(Totals t, PrintStream out) {
        out.println(t.batchId() == null ? "=== Totals (all batches) ===" : "=== Totals (batch " + t.batchId() + ") ===");
        out.printf("input rows   : %d%n", t.rows());
        out.printf("tracked      : %d%n", t.tracked());
        out.printf("duplicate    : %d%n", t.duplicate());
        out.printf("unsupported  : %d%n", t.unsupported());
        out.printf("invalid      : %d%n", t.invalid());
        out.printf("accounted for: %s (%d of %d rows)%n", t.accountedFor() ? "YES" : "NO",
                t.tracked() + t.duplicate() + t.unsupported() + t.invalid(), t.rows());
        if (!t.unsupportedRows().isEmpty()) {
            out.println("\nUnsupported (carrier, number masked):");
            for (Line l : t.unsupportedRows()) out.printf("  batch %d row %-4d %-8s %s%n", l.batch(), l.row(), l.carrier(), l.tracking());
        }
        if (!t.invalidRows().isEmpty()) {
            out.println("\nInvalid:");
            for (Line l : t.invalidRows()) out.printf("  batch %d row %-4d %-8s %-24s %s%n", l.batch(), l.row(),
                    l.carrier() == null ? "-" : l.carrier(), l.tracking().isEmpty() ? "(empty)" : l.tracking(), l.reason());
        }
        if (!t.shipmentsByStatus().isEmpty()) {
            out.println("\nShipments by status:");
            t.shipmentsByStatus().forEach((k, v) -> out.printf("  %-20s %d%n", k, v));
        }
    }
}
