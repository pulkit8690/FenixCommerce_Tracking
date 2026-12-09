package com.fenix.tracker.cli;

import com.fenix.tracker.config.AppConfig;
import com.fenix.tracker.store.Db;
import com.fenix.tracker.util.Log;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Root command: global options shared by every sub-command. */
@Command(name = "tracker", mixinStandardHelpOptions = true, version = "tracker 1.0.0",
        description = "Delivery-aware USPS tracking agent.",
        subcommands = {
                ConfigCmd.class, ImportCmd.class, TotalsCmd.class, WorkerCmd.class, ShowCmd.class, ListCmd.class, ReconcileCmd.class, DemoCmd.class, FakeServerCmd.class, LoadTestCmd.class, CommandLine.HelpCommand.class})
public class Root {
    @Option(names = "--config", description = "Properties file (default: config/application.properties).")
    Path configFile = Path.of("config", "application.properties");

    @Option(names = "--db", description = "SQLite database file (overrides db.path).")
    Path dbPath;

    @Option(names = "--set", description = "Override any config key, e.g. --set schedule.six_hour_interval=2m (repeatable).")
    List<String> sets = List.of();

    @Option(names = "--now", description = "Fix the clock to this instant/zoned time (ISO-8601). Mostly for tests and demos.")
    String now;

    @Option(names = {"-v", "--verbose"}, description = "Debug logging.")
    boolean verbose;

    @Option(names = {"-q", "--quiet"}, description = "Only errors on stderr.")
    boolean quiet;

    private AppConfig config;
    private Db db;

    public AppConfig config() {
        if (config == null) {
            Log.debug = verbose;
            Log.quiet = quiet;
            Map<String, String> ov = new HashMap<>();
            for (String s : sets) {
                int i = s.indexOf('=');
                if (i <= 0) throw new CommandLine.ParameterException(new CommandLine(this), "--set expects key=value: " + s);
                ov.put(s.substring(0, i).trim(), s.substring(i + 1).trim());
            }
            if (dbPath != null) ov.put("db.path", dbPath.toString());
            config = AppConfig.load(configFile, System.getenv(), ov);
        }
        return config;
    }

    public Clock clock() {
        if (now == null) return Clock.systemUTC();
        Instant i = now.contains("[") ? ZonedDateTime.parse(now).toInstant()
                : (now.endsWith("Z") ? Instant.parse(now) : java.time.OffsetDateTime.parse(now).toInstant());
        return Clock.fixed(i, ZoneOffset.UTC);
    }

    public synchronized void close() {
        if (db != null) { db.close(); db = null; }
    }

    public synchronized Db db() {
        if (db == null) db = new Db(config().path("db.path"), config().duration("sqlite.busy_timeout"));
        return db;
    }
}
