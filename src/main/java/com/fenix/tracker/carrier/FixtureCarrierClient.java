package com.fenix.tracker.carrier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Serves saved/redacted pages from a directory instead of calling USPS: {@code <dir>/<number>.html} when present,
 * otherwise {@code <dir>/default.html}, otherwise the first *.html file (sorted) in the directory.
 */
public final class FixtureCarrierClient implements CarrierClient {
    private final Path dir;

    public FixtureCarrierClient(Path dir) { this.dir = dir; }

    @Override
    public String carrier() { return "USPS"; }

    @Override
    public FetchResult fetch(String trackingNumber, Duration deadline) {
        try {
            Path p = dir.resolve(trackingNumber + ".html");
            if (!Files.exists(p)) p = dir.resolve("default.html");
            if (!Files.exists(p)) {
                try (var s = Files.list(dir)) {
                    p = s.filter(x -> x.getFileName().toString().endsWith(".html")).sorted().findFirst().orElse(null);
                }
            }
            if (p == null) return FetchResult.of(Type.NETWORK_ERROR, 404, null, "no fixture page in " + dir);
            return FetchResult.ok(200, Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return FetchResult.of(Type.NETWORK_ERROR, 0, null, "fixture read failed: " + e.getMessage());
        }
    }
}
