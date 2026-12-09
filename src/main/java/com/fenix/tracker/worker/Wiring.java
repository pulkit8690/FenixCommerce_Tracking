package com.fenix.tracker.worker;

import com.fenix.tracker.carrier.CarrierClient;
import com.fenix.tracker.carrier.FixtureCarrierClient;
import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.usps.UspsClient;

import java.nio.file.Path;
import java.time.Clock;

/** Builds the carrier client and the shared per-carrier gate from configuration. */
public final class Wiring {
    private Wiring() {}

    public static CarrierClient client(AppConfig cfg, Clock clock, Path fixtureDir, String baseUrl) {
        if (fixtureDir != null) return new FixtureCarrierClient(fixtureDir);
        return new UspsClient(baseUrl != null ? baseUrl : cfg.str("usps.base_url"), cfg.str("usps.user_agent"),
                cfg.duration("usps.connect_timeout"), cfg.duration("usps.request_timeout"), clock);
    }

    public static CarrierGate gate(AppConfig cfg) {
        return new CarrierGate(cfg.integer("carrier.usps.max_in_flight"), cfg.dbl("carrier.usps.rate_per_second"),
                cfg.integer("carrier.usps.burst"));
    }
}
