package com.fenix.tracker;

import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.util.Durations;
import com.fenix.tracker.util.Mask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class Phase1Test {
    @Test
    void durationsParse() {
        assertThat(Durations.parse("6h")).isEqualTo(Duration.ofHours(6));
        assertThat(Durations.parse("PT30M")).isEqualTo(Duration.ofMinutes(30));
        assertThat(Durations.parse("20s")).isEqualTo(Duration.ofSeconds(20));
        assertThat(Durations.parse("500ms")).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void maskKeepsFirstAndLastFour() {
        assertThat(Mask.tracking("9400100000000000000001")).isEqualTo("9400**************0001");
        assertThat(Mask.tracking("abc")).isEqualTo("***");
    }

    @Test
    void configPrecedenceDefaultsFileEnvOverride(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("a.properties");
        java.nio.file.Files.writeString(f, "worker.threads=7\nretry.base=2m\n");
        AppConfig c = AppConfig.load(f, Map.of("TRACKER_RETRY_BASE", "3m"), Map.of("worker.lease_duration", "9s"));
        assertThat(c.integer("worker.threads")).isEqualTo(7);          // file beats default
        assertThat(c.duration("retry.base")).isEqualTo(Duration.ofMinutes(3)); // env beats file
        assertThat(c.duration("worker.lease_duration")).isEqualTo(Duration.ofSeconds(9)); // override beats all
        assertThat(c.duration("schedule.six_hour_interval")).isEqualTo(Duration.ofHours(6)); // default
    }

    @Test
    void migrationsApplyOnceAndWalIsOn(@TempDir Path dir) {
        Path file = dir.resolve("t.db");
        try (Db db = new Db(file, Duration.ofSeconds(5))) {
            assertThat(db.count("SELECT COUNT(*) FROM schema_version")).isEqualTo(1);
            String mode = db.<String>one("PRAGMA journal_mode", rs -> rs.getString(1));
            assertThat(mode).isEqualToIgnoringCase("wal");
        }
        try (Db db = new Db(file, Duration.ofSeconds(5))) { // re-open: no re-apply
            assertThat(db.count("SELECT COUNT(*) FROM schema_version")).isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('shipments','scan_events','jobs','fetches','input_rows','carrier_state')")).isEqualTo(6);
        }
    }
}
