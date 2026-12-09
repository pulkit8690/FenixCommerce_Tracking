package com.fenix.tracker.store;

import java.sql.Statement;

/** Applies versioned SQL files (db/migration/V{n}__*.sql) once, in order, at startup. */
final class Migrator {
    private static final String[] FILES = {"V1__init.sql"};

    private Migrator() {}

    static void migrate(Db db) {
        // WAL setup happens in conn(); create bookkeeping table first.
        db.tx(c -> {
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)");
            }
            return null;
        });
        for (int i = 0; i < FILES.length; i++) {
            int version = i + 1;
            String sql = Db.resource("/db/migration/" + FILES[i]);
            if (sql == null) throw new IllegalStateException("Missing migration " + FILES[i]);
            db.tx(c -> {
                // re-check inside the write lock so concurrent starters apply each migration once
                long applied;
                try (var ps = c.prepareStatement("SELECT COUNT(*) FROM schema_version WHERE version=?")) {
                    ps.setInt(1, version);
                    try (var rs = ps.executeQuery()) { rs.next(); applied = rs.getLong(1); }
                }
                if (applied > 0) return null;
                for (String stmt : split(sql)) {
                    try (Statement s = c.createStatement()) { s.execute(stmt); }
                }
                try (var ps = c.prepareStatement("INSERT INTO schema_version(version,name,applied_at) VALUES (?,?,?)")) {
                    ps.setInt(1, version);
                    ps.setString(2, FILES[version - 1]);
                    ps.setString(3, java.time.Instant.now().toString());
                    ps.executeUpdate();
                }
                return null;
            });
        }
    }

    static java.util.List<String> split(String sql) {
        StringBuilder noComments = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) noComments.append(line).append('\n');
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : noComments.toString().split(";")) {
            if (!s.isBlank()) out.add(s.trim());
        }
        return out;
    }
}
