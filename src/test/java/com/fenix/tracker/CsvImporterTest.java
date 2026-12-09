package com.fenix.tracker;

import com.fenix.tracker.carrier.Carrier;
import com.fenix.tracker.carrier.TrackingNumberValidator;
import com.fenix.tracker.ingest.CsvImporter;
import com.fenix.tracker.ingest.TotalsService;
import com.fenix.tracker.store.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class CsvImporterTest {
    @TempDir Path dir;
    Db db;
    CsvImporter importer;
    final Clock clock = Clock.fixed(Instant.parse("2025-10-07T12:00:00Z"), ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        db = new Db(dir.resolve("t.db"), Duration.ofSeconds(5));
        importer = new CsvImporter(db, clock);
    }

    @AfterEach
    void tearDown() { db.close(); }

    String outcome(long batch, int row) {
        return db.str("SELECT outcome FROM input_rows WHERE batch_id=? AND row_number=?", batch, row);
    }

    String reason(long batch, int row) {
        return db.str("SELECT reason FROM input_rows WHERE batch_id=? AND row_number=?", batch, row);
    }

    @Test
    void everyRowIsAccountedForAndCategorised() throws Exception {
        String csv = String.join("\n",
                "Carrier,Tracking Number,Time Zone",
                "USPS,9400100000000000000001,America/Chicago",     // 1 tracked
                "usps, 9400 1000 0000 0000 0000 01 ,America/Chicago", // 2 duplicate (spaces, case)
                "UPS,1Z0000000000000001,America/New_York",         // 3 unsupported
                "ups,1Z0000000000000001,America/New_York",         // 4 duplicate of unsupported
                "USPS,ABC,America/Chicago",                        // 5 invalid format
                "USPS,,America/Chicago",                           // 6 invalid empty
                ",,",                                              // 7 blank
                "USPS,9.4001E+21,America/Chicago",                 // 8 sci notation
                ",9400100000000000000002,",                        // 9 carrier detected -> tracked
                ",12345,",                                         // 10 undetectable -> invalid
                "");                                               // 11 trailing
        var res = importer.importText(csv, "x.csv", "sha1", false);
        long b = res.batchId();
        assertThat(outcome(b, 1)).isEqualTo("TRACKED");
        assertThat(outcome(b, 2)).isEqualTo("DUPLICATE");
        assertThat(outcome(b, 3)).isEqualTo("UNSUPPORTED");
        assertThat(outcome(b, 4)).isEqualTo("DUPLICATE");
        assertThat(outcome(b, 5)).isEqualTo("INVALID");
        assertThat(outcome(b, 6)).isEqualTo("INVALID");
        assertThat(outcome(b, 7)).isEqualTo("INVALID");
        assertThat(reason(b, 7)).isEqualTo("blank row");
        assertThat(outcome(b, 8)).isEqualTo("INVALID");
        assertThat(reason(b, 8)).contains("scientific");
        assertThat(outcome(b, 9)).isEqualTo("TRACKED");
        assertThat(outcome(b, 10)).isEqualTo("INVALID");
        var t = new TotalsService(db).compute(b);
        assertThat(t.rows()).isEqualTo(10);
        assertThat(t.accountedFor()).isTrue();
        assertThat(t.tracked()).isEqualTo(2);
        assertThat(t.unsupported()).isEqualTo(1);
        assertThat(db.count("SELECT COUNT(*) FROM shipments")).isEqualTo(2);
        assertThat(db.count("SELECT COUNT(*) FROM jobs WHERE state='PENDING'")).isEqualTo(2);
    }

    @Test
    void leadingZerosArePreservedAsStrings() throws Exception {
        var res = importer.importText("carrier,tracking\nUSPS,0000000123\n", "z.csv", "z", false);
        assertThat(outcome(res.batchId(), 1)).isEqualTo("TRACKED");
        assertThat(db.str("SELECT tracking_number FROM shipments")).isEqualTo("0000000123");
    }

    @Test
    void timezoneMissingOrInvalidFallsBackAndIsRecorded() throws Exception {
        String csv = "carrier,tracking_number,tz\nUSPS,9400100000000000000001,America/Denver\n"
                + "USPS,9400100000000000000002,\nUSPS,9400100000000000000003,Mars/Base\nUSPS,9400100000000000000004,EST\n";
        importer.importText(csv, "tz.csv", "tz", false);
        var rows = db.query("SELECT tracking_number,dest_timezone,timezone_source FROM shipments ORDER BY id",
                rs -> rs.getString(1).substring(18) + "|" + rs.getString(2) + "|" + rs.getString(3));
        assertThat(rows).containsExactly("0001|America/Denver|CSV", "0002|null|FALLBACK", "0003|null|FALLBACK", "0004|null|FALLBACK");
    }

    @Test
    void reimportingSameFileIsIdempotentAndOverlapIsDuplicate() throws Exception {
        String csv = "carrier,tracking_number\nUSPS,9400100000000000000001\nUPS,1Z0000000000000001\n";
        var first = importer.importText(csv, "a.csv", "same", false);
        var second = importer.importText(csv, "a.csv", "same", false);
        assertThat(second.alreadyImported()).isTrue();
        assertThat(second.batchId()).isEqualTo(first.batchId());
        assertThat(db.count("SELECT COUNT(*) FROM shipments")).isEqualTo(1);
        assertThat(db.count("SELECT COUNT(*) FROM jobs")).isEqualTo(1);
        // forced re-import: rows recorded as duplicates, still no new shipment/job
        var third = importer.importText(csv, "a.csv", "same", true);
        assertThat(outcome(third.batchId(), 1)).isEqualTo("DUPLICATE");
        assertThat(outcome(third.batchId(), 2)).isEqualTo("DUPLICATE");
        assertThat(db.count("SELECT COUNT(*) FROM shipments")).isEqualTo(1);
        assertThat(db.count("SELECT COUNT(*) FROM jobs")).isEqualTo(1);
    }

    @Test
    void headerAliasesAndBomAreAccepted() throws Exception {
        var res = importer.importText("﻿Carrier_Name,TrackingNumber,Destination_Timezone\nU.S.P.S.,EA000000001US,America/Chicago\n",
                "b.csv", "b", false);
        assertThat(outcome(res.batchId(), 1)).isEqualTo("TRACKED");
    }

    @Test
    void validatorFormatsAndCarrierNames() {
        assertThat(TrackingNumberValidator.validateUsps("9400100000000000000001").valid()).isTrue();   // 22
        assertThat(TrackingNumberValidator.validateUsps("00000000000000000000000015").valid()).isFalse(); // 26 w/o 420
        assertThat(TrackingNumberValidator.validateUsps("EA123456789US").valid()).isTrue();
        assertThat(TrackingNumberValidator.validateUsps("EA123456789CA").valid()).isFalse();
        assertThat(TrackingNumberValidator.validateUsps("1234567890").valid()).isTrue();
        assertThat(TrackingNumberValidator.validateUsps("123456789").valid()).isFalse();
        assertThat(TrackingNumberValidator.normalize("'9400 1000 0000")).isEqualTo("940010000000");
        assertThat(Carrier.fromName("U.S.P.S.")).isEqualTo(Carrier.USPS);
        assertThat(Carrier.fromName("United States Postal Service")).isEqualTo(Carrier.USPS);
        assertThat(Carrier.fromName("FedEx Ground")).isEqualTo(Carrier.FEDEX);
        assertThat(Carrier.fromName("  ")).isNull();
        assertThat(Carrier.fromName("Acme Couriers")).isEqualTo(Carrier.OTHER);
    }

    @Test
    void sampleCsvIsFullyAccountedFor() throws Exception {
        var res = importer.importFile(Path.of("sample-data", "sample.csv"), false);
        var t = new TotalsService(db).compute(res.batchId());
        assertThat(t.rows()).isGreaterThanOrEqualTo(100);
        assertThat(t.accountedFor()).isTrue();
        assertThat(t.tracked()).isGreaterThan(50);
        assertThat(t.duplicate()).isGreaterThanOrEqualTo(8);
        assertThat(t.unsupported()).isGreaterThan(20);
        assertThat(t.invalid()).isGreaterThan(8);
        assertThat(db.count("SELECT COUNT(*) FROM shipments")).isEqualTo(t.tracked());
    }
}
