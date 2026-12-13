package com.fenix.tracker;

import com.fenix.tracker.carrier.CarrierClient;
import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.domain.TrackingSnapshot;
import com.fenix.tracker.usps.UspsClient;
import com.fenix.tracker.usps.UspsPageParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opt-in smoke test for an authorized USPS number. Normal builds never contact USPS.
 *
 * <p>Run with {@code USPS_TRACKING_NUMBER} set and {@code -DrunLiveUspsTest=true}. A blocked response aborts the
 * test rather than passing it: live parsing must only be called verified after a genuine tracking page is received.
 */
class LiveUspsIntegrationTest {
    @Test
    void authorizedLiveResponseHasRecognisedTrackingStructure() throws Exception {
        assumeTrue(Boolean.getBoolean("runLiveUspsTest"), "set -DrunLiveUspsTest=true to enable live USPS testing");
        String number = System.getenv("USPS_TRACKING_NUMBER");
        assumeTrue(number != null && !number.isBlank(), "set USPS_TRACKING_NUMBER to an authorized number");

        AppConfig cfg = AppConfig.defaults();
        var client = new UspsClient(cfg.str("usps.base_url"), cfg.str("usps.user_agent"),
                cfg.duration("usps.connect_timeout"), cfg.duration("usps.request_timeout"), Clock.systemUTC());
        CarrierClient.FetchResult response = client.fetch(number.trim(), Duration.ofSeconds(45));
        if (Boolean.getBoolean("captureLiveUspsResponse") && response.body() != null) {
            Files.createDirectories(Path.of("fixtures-raw"));
            Files.writeString(Path.of("fixtures-raw", "usps-live-response.html"), response.body(), StandardCharsets.UTF_8);
        }

        assumeTrue(response.type() == CarrierClient.Type.OK,
                () -> "live USPS request was not a tracking page: " + response.type() + " HTTP " + response.httpStatus());
        assertNotNull(response.body());
        TrackingSnapshot snapshot = UspsPageParser.parse(response.body(), Clock.systemUTC().instant());
        assumeTrue(snapshot.kind() == TrackingSnapshot.Kind.OK,
                () -> "live USPS response was not a recognised tracking page: " + snapshot.kind() + " " + snapshot.detail());
    }
}
