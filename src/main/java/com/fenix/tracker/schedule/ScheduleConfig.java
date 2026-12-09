package com.fenix.tracker.schedule;

import com.fenix.tracker.config.AppConfig;

import java.time.Duration;
import java.time.ZoneId;

/** All scheduling knobs (see config/application.properties). */
public record ScheduleConfig(Duration sixHour, Duration thirtyMin, Duration ofdMaxAge, ZoneId fallbackZone,
                             Duration retryBase, Duration retryMax, double retryJitter) {

    public static ScheduleConfig from(AppConfig c) {
        return new ScheduleConfig(c.duration("schedule.six_hour_interval"), c.duration("schedule.thirty_min_interval"),
                c.duration("schedule.ofd_max_age"), c.zone("schedule.fallback_timezone"),
                c.duration("retry.base"), c.duration("retry.max"), c.dbl("retry.jitter"));
    }

    public static ScheduleConfig defaults() { return from(AppConfig.defaults()); }
}
