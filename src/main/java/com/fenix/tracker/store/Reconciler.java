package com.fenix.tracker.store;

import com.fenix.tracker.util.Times;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Cross-checks input rows, shipments, jobs, fetches and scan events. Each check is PASS/FAIL (or INFO). */
public final class Reconciler {
    public record Check(String name, String level, String detail) {
        public boolean failed() { return "FAIL".equals(level); }
    }

    public record Report(List<Check> checks, Map<String, Long> jobStates, long shipments, long withSuccessfulFetch,
                         long neverFetched) {
        public boolean pass() { return checks.stream().noneMatch(Check::failed); }
    }

    private final Db db;

    public Reconciler(Db db) { this.db = db; }

    public Report run(Instant now) {
        List<Check> cs = new ArrayList<>();
        long rows = db.count("SELECT COUNT(*) FROM input_rows");
        long classified = db.count("SELECT COUNT(*) FROM input_rows WHERE outcome IN ('TRACKED','DUPLICATE','UNSUPPORTED','INVALID')");
        cs.add(check("every input row has exactly one outcome", rows == classified, rows + " rows, " + classified + " classified"));

        long tracked = db.count("SELECT COUNT(*) FROM input_rows WHERE outcome='TRACKED'");
        long shipments = db.count("SELECT COUNT(*) FROM shipments");
        cs.add(check("tracked input rows == shipments", tracked == shipments, tracked + " tracked rows, " + shipments + " shipments"));

        long noShipment = db.count("SELECT COUNT(*) FROM input_rows r WHERE r.outcome='TRACKED' AND (r.shipment_id IS NULL "
                + "OR NOT EXISTS (SELECT 1 FROM shipments s WHERE s.id=r.shipment_id))");
        long multi = db.count("SELECT COUNT(*) FROM (SELECT shipment_id FROM input_rows WHERE outcome='TRACKED' GROUP BY shipment_id HAVING COUNT(*)<>1)");
        long orphanShipments = db.count("SELECT COUNT(*) FROM shipments s WHERE NOT EXISTS (SELECT 1 FROM input_rows r WHERE r.shipment_id=s.id AND r.outcome='TRACKED')");
        cs.add(check("every tracked input has exactly one shipment (and vice versa)", noShipment == 0 && multi == 0 && orphanShipments == 0,
                "tracked rows without shipment=" + noShipment + ", shipments referenced more than once=" + multi + ", shipments without input=" + orphanShipments));

        long dupShipments = db.count("SELECT COUNT(*) FROM (SELECT 1 FROM shipments GROUP BY carrier,tracking_number HAVING COUNT(*)>1)");
        cs.add(check("no duplicate (carrier, number) shipments", dupShipments == 0, dupShipments + " duplicates"));

        long missingJob = db.count("SELECT COUNT(*) FROM shipments s WHERE s.is_terminal=0 AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.shipment_id=s.id)");
        long multiJob = db.count("SELECT COUNT(*) FROM (SELECT 1 FROM jobs GROUP BY shipment_id HAVING COUNT(*)>1)");
        cs.add(check("every non-terminal shipment has exactly one job", missingJob == 0 && multiJob == 0,
                "missing=" + missingJob + ", multiple=" + multiJob));

        long termActive = db.count("SELECT COUNT(*) FROM shipments s JOIN jobs j ON j.shipment_id=s.id WHERE s.is_terminal=1 AND j.state<>'DONE'");
        long termNext = db.count("SELECT COUNT(*) FROM shipments WHERE is_terminal=1 AND next_check_at IS NOT NULL");
        cs.add(check("terminal shipments have no active job and no next check", termActive == 0 && termNext == 0,
                "active jobs=" + termActive + ", with next_check_at=" + termNext));

        long mismatch = db.count("SELECT COUNT(*) FROM shipments s JOIN jobs j ON j.shipment_id=s.id WHERE s.is_terminal=0 AND j.state='PENDING' "
                + "AND s.next_check_at IS NOT NULL AND s.next_check_at<>j.due_at");
        cs.add(check("pending job due_at matches shipment next_check_at", mismatch == 0, mismatch + " mismatches"));

        long exactDup = db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id,event_key HAVING COUNT(*)>1)");
        cs.add(check("no duplicate scan events (shipment_id, event_key)", exactDup == 0, exactDup + " duplicate groups"));
        long semDup = db.count("SELECT COUNT(*) FROM (SELECT 1 FROM scan_events GROUP BY shipment_id, lower(trim(description_raw)), "
                + "COALESCE(event_date_raw,''), COALESCE(event_time_raw,''), lower(trim(COALESCE(location_raw,''))) HAVING COUNT(*)>1)");
        cs.add(check("no semantic duplicate scans (same wording, date, time, place)", semDup == 0, semDup + " duplicate groups"));

        long staleLease = db.count("SELECT COUNT(*) FROM jobs WHERE state='LEASED' AND lease_expires_at < ?", Times.fmt(now));
        cs.add(new Check("expired leases awaiting recovery", "INFO", staleLease + " (re-claimed by the next worker)"));
        long failedAttempts = db.count("SELECT COUNT(*) FROM fetches WHERE outcome NOT IN ('OK','NO_HISTORY')");
        long stillFailing = db.count("SELECT COUNT(*) FROM shipments WHERE consecutive_failures>0");
        cs.add(new Check("failed fetch attempts", "INFO", failedAttempts + " attempts recorded; " + stillFailing
                + " shipment(s) currently in retry (retries are scheduled in next_check_at)"));
        long failedJobs = db.count("SELECT COUNT(*) FROM jobs WHERE state='FAILED'");
        cs.add(check("no job permanently FAILED", failedJobs == 0, failedJobs + " failed jobs"));

        Map<String, Long> states = new LinkedHashMap<>();
        for (String st : List.of("PENDING", "LEASED", "DONE", "FAILED")) states.put(st, db.count("SELECT COUNT(*) FROM jobs WHERE state=?", st));
        long ok = db.count("SELECT COUNT(*) FROM shipments WHERE last_success_at IS NOT NULL");
        return new Report(cs, states, shipments, ok, shipments - ok);
    }

    private static Check check(String name, boolean ok, String detail) { return new Check(name, ok ? "PASS" : "FAIL", detail); }
}
