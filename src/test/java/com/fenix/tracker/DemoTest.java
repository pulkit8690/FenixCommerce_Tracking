package com.fenix.tracker;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The packaged demo self-checks the PDF scenario; it must pass on any machine (no network, fixed clock). */
class DemoTest {
    @Test
    void demoScenarioPassesAllSelfChecks() {
        PrintStream old = System.out;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bo, true));
        int code;
        try {
            code = Main.run("demo");
        } finally {
            System.setOut(old);
        }
        String out = bo.toString();
        assertThat(out).doesNotContain("[!!]");
        assertThat(out).contains("next check == 00:00 local").contains("next check == 00:30 local")
                .contains("new events from replay == 0").contains("DEMO RESULT: ALL CHECKS PASSED");
        assertThat(code).isZero();
    }
}
