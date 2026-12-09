package com.fenix.tracker.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;

/**
 * SQLite access. One connection per thread (WAL mode, busy_timeout set). Write transactions use
 * BEGIN IMMEDIATE so lock acquisition happens up-front and is retried on SQLITE_BUSY.
 */
public final class Db implements AutoCloseable {
    private final String url;
    private final Duration busyTimeout;
    private final ThreadLocal<Connection> local = new ThreadLocal<>();
    private final ThreadLocal<Integer> depth = ThreadLocal.withInitial(() -> 0);
    private final ConcurrentLinkedQueue<Connection> all = new ConcurrentLinkedQueue<>();

    public Db(Path file, Duration busyTimeout) {
        try {
            Class.forName("org.sqlite.JDBC");
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
        } catch (Exception e) { throw new IllegalStateException(e); }
        this.url = "jdbc:sqlite:" + file.toAbsolutePath();
        this.busyTimeout = busyTimeout;
        Migrator.migrate(this);
    }

    public Connection conn() {
        Connection c = local.get();
        try {
            if (c == null || c.isClosed()) {
                c = DriverManager.getConnection(url);
                try (Statement s = c.createStatement()) {
                    s.execute("PRAGMA journal_mode=WAL");
                    s.execute("PRAGMA busy_timeout=" + busyTimeout.toMillis());
                    s.execute("PRAGMA synchronous=NORMAL");
                    s.execute("PRAGMA foreign_keys=ON");
                }
                local.set(c);
                all.add(c);
            }
            return c;
        } catch (SQLException e) { throw new DbException(e); }
    }

    @FunctionalInterface
    public interface TxFn<T> { T apply(Connection c) throws SQLException; }

    /** Runs fn inside BEGIN IMMEDIATE ... COMMIT (re-entrant: nested calls join the outer tx). */
    public <T> T tx(TxFn<T> fn) {
        if (depth.get() > 0) {
            try { return fn.apply(conn()); } catch (SQLException e) { throw new DbException(e); }
        }
        int attempts = 0;
        while (true) {
            Connection c = conn();
            boolean begun = false;
            try (Statement s = c.createStatement()) {
                s.execute("BEGIN IMMEDIATE");
                begun = true;
                depth.set(1);
                T r = fn.apply(c);
                s.execute("COMMIT");
                return r;
            } catch (SQLException e) {
                if (begun) {
                    try (Statement s = c.createStatement()) { s.execute("ROLLBACK"); } catch (SQLException ignore) { }
                }
                if (isBusy(e) && ++attempts < 8) {
                    try { Thread.sleep(25L * attempts); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new DbException(e); }
                    continue;
                }
                throw new DbException(e);
            } catch (RuntimeException e) {
                if (begun) {
                    try (Statement s = c.createStatement()) { s.execute("ROLLBACK"); } catch (SQLException ignore) { }
                }
                throw e;
            } finally {
                depth.set(0);
            }
        }
    }

    public static boolean isBusy(SQLException e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.contains("SQLITE_BUSY") || m.contains("database is locked") || m.contains("SQLITE_LOCKED");
    }

    // ---- small query helpers ----
    public interface RowMapper<T> { T map(ResultSet rs) throws SQLException; }

    public <T> List<T> query(String sql, RowMapper<T> m, Object... args) {
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) out.add(m.map(rs));
                return out;
            }
        } catch (SQLException e) { throw new DbException(e); }
    }

    public <T> T one(String sql, RowMapper<T> m, Object... args) {
        List<T> l = query(sql, m, args);
        return l.isEmpty() ? null : l.get(0);
    }

    public String str(String sql, Object... args) {
        return this.<String>one(sql, rs -> rs.getString(1), args);
    }

    public long count(String sql, Object... args) {
        Long v = one(sql, rs -> rs.getLong(1), args);
        return v == null ? 0 : v;
    }

    public int update(String sql, Object... args) {
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        } catch (SQLException e) { throw new DbException(e); }
    }

    public static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a == null) ps.setObject(i + 1, null);
            else if (a instanceof Boolean b) ps.setInt(i + 1, b ? 1 : 0);
            else ps.setObject(i + 1, a);
        }
    }

    static String resource(String name) {
        try (InputStream in = Db.class.getResourceAsStream(name)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    @Override
    public void close() {
        for (Connection c : all) { try { c.close(); } catch (SQLException ignore) { } }
        all.clear();
    }

    public static final class DbException extends RuntimeException {
        public DbException(SQLException e) { super(e.getMessage(), e); }
    }
}
