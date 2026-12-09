package com.fenix.tracker.ingest;

import com.fenix.tracker.carrier.Carrier;
import com.fenix.tracker.carrier.TrackingNumberValidator;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.store.JobRepo;
import com.fenix.tracker.store.ShipmentRepo;
import com.fenix.tracker.util.Times;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads a CSV of tracking numbers and accounts for every row (TRACKED / DUPLICATE / UNSUPPORTED / INVALID).
 * Tracking numbers are read as strings. The import is idempotent: a file with the same SHA-256 as an earlier
 * batch is not re-imported (unless forced), and an already tracked (carrier, number) is never duplicated.
 */
public final class CsvImporter {
    static final List<String> TRACKING_ALIASES = List.of("tracking_number", "tracking", "trackingnumber", "tracking_no",
            "tracking_id", "trackingid", "tracking_num", "number");
    static final List<String> CARRIER_ALIASES = List.of("carrier", "carrier_name", "carriername", "shipping_carrier", "courier");
    static final List<String> TZ_ALIASES = List.of("timezone", "tz", "destination_timezone", "dest_timezone",
            "destination_tz", "time_zone", "destinationtimezone");

    private final Db db;
    private final Clock clock;

    public CsvImporter(Db db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public ImportResult importFile(Path file, boolean force) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        String sha = sha256(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '﻿') text = text.substring(1);
        return importText(text, file.getFileName().toString(), sha, force);
    }

    public ImportResult importText(String csv, String name, String sha, boolean force) throws IOException {
        if (!force) {
            Long prior = db.one("SELECT id FROM import_batches WHERE file_sha256=? ORDER BY id LIMIT 1", rs -> rs.getLong(1), sha);
            if (prior != null) return new ImportResult(prior, true);
        }
        Instant now = clock.instant();
        try (Reader r = new StringReader(csv);
             CSVParser parser = CSVFormat.DEFAULT.builder().setIgnoreEmptyLines(false).setTrim(false).build().parse(r)) {
            List<CSVRecord> records = parser.getRecords();
            int headerIdx = -1;
            for (int i = 0; i < records.size(); i++) {
                if (!isBlank(records.get(i))) { headerIdx = i; break; }
            }
            if (headerIdx < 0) throw new IllegalArgumentException("CSV is empty");
            final int hdr = headerIdx;
            CSVRecord header = records.get(headerIdx);
            int trackCol = find(header, TRACKING_ALIASES);
            int carrierCol = find(header, CARRIER_ALIASES);
            int tzCol = find(header, TZ_ALIASES);
            if (trackCol < 0) {
                throw new IllegalArgumentException("No tracking-number column found. Accepted header names: " + TRACKING_ALIASES);
            }
            return db.tx(c -> {
                long batchId;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO import_batches(file_name,file_sha256,imported_at) VALUES (?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                    Db.bind(ps, name, sha, Times.fmt(now));
                    ps.executeUpdate();
                    try (var rs = ps.getGeneratedKeys()) { rs.next(); batchId = rs.getLong(1); }
                }
                int rowNo = 0;
                for (int i = hdr + 1; i < records.size(); i++) {
                    CSVRecord rec = records.get(i);
                    rowNo++;
                    String rawCarrier = get(rec, carrierCol);
                    String rawTracking = get(rec, trackCol);
                    String rawTz = get(rec, tzCol);
                    processRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, isBlank(rec), now);
                }
                return new ImportResult(batchId, false);
            });
        }
    }

    private void processRow(java.sql.Connection c, long batchId, int rowNo, String rawCarrier, String rawTracking,
                            String rawTz, boolean blankRow, Instant now) throws SQLException {
        String num = TrackingNumberValidator.normalize(rawTracking);
        Carrier carrier = Carrier.fromName(rawCarrier);
        String outcome;
        String reason = null;
        String normCarrier = carrier == null ? null : (carrier == Carrier.OTHER ? rawCarrier.trim().toUpperCase(Locale.ROOT) : carrier.name());
        Long shipmentId = null;

        if (blankRow) {
            outcome = "INVALID"; reason = "blank row";
        } else if (num.isEmpty()) {
            outcome = "INVALID"; reason = "empty tracking number";
        } else if (TrackingNumberValidator.looksLikeScientificNotation(num)) {
            outcome = "INVALID"; reason = "scientific notation (spreadsheet-mangled number; re-export tracking column as text)";
        } else {
            if (carrier == null) {
                Carrier detected = TrackingNumberValidator.detectCarrier(num);
                if (detected == null) {
                    outcome = "INVALID"; reason = "carrier missing and format not recognisable";
                    insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, null, num, outcome, reason, null);
                    return;
                }
                carrier = detected;
                normCarrier = detected.name();
                reason = "carrier detected from number format";
            }
            if (carrier == Carrier.USPS) {
                var v = TrackingNumberValidator.validateUsps(num);
                if (!v.valid()) {
                    insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, normCarrier, num, "INVALID", v.reason(), null);
                    return;
                }
                Long existing = queryLong(c, "SELECT id FROM shipments WHERE carrier=? AND tracking_number=?", normCarrier, num);
                if (existing != null) {
                    insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, normCarrier, num, "DUPLICATE",
                            "already tracked (carrier + number seen before)", existing);
                    return;
                }
                String tz = null;
                String tzSource = "FALLBACK";
                String tzNote = null;
                if (rawTz == null || rawTz.isBlank()) {
                    tzNote = "timezone missing -> fallback";
                } else {
                    try {
                        ZoneId z = ZoneId.of(rawTz.trim());
                        if (rawTz.trim().length() <= 4 && !rawTz.contains("/") && !rawTz.equalsIgnoreCase("UTC") && !rawTz.equalsIgnoreCase("GMT")) {
                            throw new DateTimeException("ambiguous abbreviation");
                        }
                        tz = z.getId();
                        tzSource = "CSV";
                    } catch (DateTimeException e) {
                        tzNote = "invalid timezone '" + rawTz.trim() + "' -> fallback";
                    }
                }
                long id = ShipmentRepo.insertNew(c, normCarrier, num, tz, tzSource, now);
                JobRepo.upsertPending(c, id, normCarrier, now, 1, now);
                String note = reason == null ? tzNote : (tzNote == null ? reason : reason + "; " + tzNote);
                insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, normCarrier, num, "TRACKED", note, id);
                return;
            }
            // unsupported carrier: still dedupe so "each unique carrier and number" is reported once
            Long dup = queryLong(c, "SELECT id FROM input_rows WHERE norm_carrier=? AND norm_tracking=? AND outcome='UNSUPPORTED' LIMIT 1",
                    normCarrier, num);
            if (dup != null) {
                insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, normCarrier, num, "DUPLICATE",
                        "duplicate of an already reported unsupported number", null);
                return;
            }
            insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, normCarrier, num, "UNSUPPORTED",
                    "carrier " + normCarrier + " is not supported", null);
            return;
        }
        insertRow(c, batchId, rowNo, rawCarrier, rawTracking, rawTz, normCarrier, num.isEmpty() ? null : num, outcome, reason, shipmentId);
    }

    private static void insertRow(java.sql.Connection c, long batchId, int rowNo, String rc, String rt, String rtz,
                                  String nc, String nt, String outcome, String reason, Long shipmentId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO input_rows(batch_id,row_number,raw_carrier,raw_tracking,raw_timezone,norm_carrier,norm_tracking,outcome,reason,shipment_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            Db.bind(ps, batchId, rowNo, rc, rt, rtz, nc, nt, outcome, reason, shipmentId);
            ps.executeUpdate();
        }
    }

    private static Long queryLong(java.sql.Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            Db.bind(ps, args);
            try (var rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : null; }
        }
    }

    private static boolean isBlank(CSVRecord r) {
        for (String s : r) if (s != null && !s.isBlank()) return false;
        return true;
    }

    private static String get(CSVRecord r, int col) {
        return col >= 0 && col < r.size() ? r.get(col) : null;
    }

    private static int find(CSVRecord header, List<String> aliases) {
        for (int i = 0; i < header.size(); i++) {
            String h = header.get(i).trim().toLowerCase(Locale.ROOT).replace("﻿", "").replace(' ', '_').replace('-', '_');
            if (aliases.contains(h) || aliases.contains(h.replace("_", ""))) return i;
        }
        return -1;
    }

    static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    public record ImportResult(long batchId, boolean alreadyImported) { }

    /** Kept for symmetry with other helpers. */
    static Map<String, String> noop() { return Map.of(); }
}
