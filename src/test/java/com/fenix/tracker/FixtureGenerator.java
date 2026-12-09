package com.fenix.tracker;

import com.fenix.tracker.fake.SyntheticPages;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

/**
 * Regenerates the redacted/synthetic fixtures in src/test/resources/fixtures (retrieval "today" = 2025-10-07).
 * Run: java -cp target/classes;target/test-classes com.fenix.tracker.FixtureGenerator
 * Fixtures contain only the synthetic number 9400100000000000000001.
 */
public final class FixtureGenerator {
    public static final LocalDate TODAY = LocalDate.of(2025, 10, 7);

    private FixtureGenerator() {}

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "src/test/resources/fixtures");
        Files.createDirectories(dir);
        for (String name : SyntheticPages.SCENARIOS) {
            String html = SyntheticPages.render(SyntheticPages.scenario(name, SyntheticPages.SAMPLE_NUMBER, TODAY));
            Files.writeString(dir.resolve(name + ".html"), html, StandardCharsets.UTF_8);
        }
        System.out.println("wrote " + SyntheticPages.SCENARIOS.size() + " fixtures to " + dir);
    }
}
