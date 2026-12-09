package com.fenix.tracker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fenix.tracker.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Black-box tests of the picocli commands: import -> worker --once (fixtures) -> show / totals / list / reconcile. */
class CliTest {
    @TempDir Path dir;

    record Out(int code, String stdout) { }

    Out run(String... args) {
        PrintStream old = System.out;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bo, true));
        try {
            int code = Main.run(args);
            return new Out(code, bo.toString());
        } finally {
            System.setOut(old);
        }
    }

    String[] base(String... more) {
        String[] pre = {"-q", "--db", dir.resolve("c.db").toString(), "--config", dir.resolve("none.properties").toString()};
        String[] all = new String[pre.length + more.length];
        System.arraycopy(pre, 0, all, 0, pre.length);
        System.arraycopy(more, 0, all, pre.length, more.length);
        return all;
    }

    @Test
    void importWorkerShowTotalsListReconcileEndToEnd() throws Exception {
        Path csv = dir.resolve("in.csv");
        Files.writeString(csv, "carrier,tracking_number,destination_timezone\nUSPS,9400100000000000000001,America/Chicago\n"
                + "UPS,1Z0000000000000001,America/Chicago\nUSPS,BAD,America/Chicago\nUSPS,9400100000000000000001,America/Chicago\n");
        Path fx = dir.resolve("fx");
        Files.createDirectories(fx);
        Files.copy(Path.of("src/test/resources/fixtures/in_transit_expected.html"), fx.resolve("default.html"));

        Out imp = run(base("import", csv.toString()));
        assertThat(imp.code()).isZero();
        assertThat(imp.stdout()).contains("tracked      : 1").contains("duplicate    : 1").contains("unsupported  : 1").contains("invalid      : 1")
                .doesNotContain("9400100000000000000001").doesNotContain("1Z0000000000000001"); // masked
        assertThat(run(base("import", csv.toString())).stdout()).contains("already imported"); // idempotent

        Out w = run(base("worker", "--once", "--fixture-dir", fx.toString(), "--threads", "2"));
        assertThat(w.code()).isZero();
        assertThat(w.stdout()).contains("fetched ok=1").contains("new events=5");

        Out show = run(base("show", "9400100000000000000001"));
        assertThat(show.stdout()).contains("IN_TRANSIT").contains("Next check (UTC)").contains("Next check (local)")
                .contains("Departed USPS Regional Facility").contains("Last success");
        JsonNode j = Json.MAPPER.readTree(run(base("show", "9400100000000000000001", "--json")).stdout());
        assertThat(j.get("events")).hasSize(5);
        assertThat(j.get("timezoneSource").asText()).isEqualTo("CSV");
        assertThat(run(base("show", "9999")).code()).isEqualTo(1);

        Out totals = run(base("totals", "--json"));
        JsonNode t = Json.MAPPER.readTree(totals.stdout());
        assertThat(t.get("tracked").asInt()).isEqualTo(1);
        assertThat(t.get("rows").asInt()).isEqualTo(4);

        Out list = run(base("list"));
        assertThat(list.stdout()).contains("9400**************0001").doesNotContain("9400100000000000000001");

        Out rec = run(base("reconcile"));
        assertThat(rec.code()).isZero();
        assertThat(rec.stdout()).contains("RESULT: PASS");
    }
}
