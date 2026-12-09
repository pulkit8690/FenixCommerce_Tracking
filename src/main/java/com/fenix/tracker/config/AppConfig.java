package com.fenix.tracker.config;

import com.fenix.tracker.util.Durations;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/** Layered configuration: defaults &lt; file &lt; env (TRACKER_KEY_NAME) &lt; explicit overrides. */
public final class AppConfig {
    private final Properties p = new Properties();

    private AppConfig() {}

    public static AppConfig load(Path file, Map<String, String> env, Map<String, String> overrides) {
        AppConfig c = new AppConfig();
        try (InputStream in = AppConfig.class.getResourceAsStream("/default-application.properties")) {
            if (in != null) c.p.load(in);
        } catch (IOException e) { throw new IllegalStateException(e); }
        if (file != null && Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) { c.p.load(in); }
            catch (IOException e) { throw new IllegalStateException("Cannot read " + file, e); }
        }
        for (String key : c.p.stringPropertyNames()) {
            String ev = env.get("TRACKER_" + key.toUpperCase().replace('.', '_'));
            if (ev != null && !ev.isBlank()) c.p.setProperty(key, ev.trim());
        }
        if (overrides != null) overrides.forEach((k, v) -> c.p.setProperty(k, v));
        return c;
    }

    public static AppConfig defaults() { return load(null, Map.of(), Map.of()); }

    public AppConfig with(String key, String value) { p.setProperty(key, value); return this; }

    public AppConfig copy() {
        AppConfig c = new AppConfig();
        c.p.putAll(p);
        return c;
    }

    public String str(String key) {
        String v = p.getProperty(key);
        if (v == null) throw new IllegalStateException("Missing config key: " + key);
        return v.trim();
    }
    public int integer(String key) { return Integer.parseInt(str(key)); }
    public double dbl(String key) { return Double.parseDouble(str(key)); }
    public Duration duration(String key) { return Durations.parse(str(key)); }
    public ZoneId zone(String key) { return ZoneId.of(str(key)); }
    public Path path(String key) { return Path.of(str(key)); }

    public Map<String, String> asMap() {
        Map<String, String> m = new TreeMap<>();
        for (String k : p.stringPropertyNames()) m.put(k, p.getProperty(k));
        return m;
    }
}
