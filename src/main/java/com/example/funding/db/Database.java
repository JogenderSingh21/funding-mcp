package com.example.funding.db;

import com.example.funding.domain.AppException;
import com.example.funding.domain.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteConfig;

/**
 * SQLite access (NFR-1). Each unit of work gets its own connection, so concurrent callers
 * (threads or processes) are serialized by SQLite's single write lock.
 *
 * <p>Writes run in {@code BEGIN IMMEDIATE}: the write lock is taken before anything is read, so a
 * check performed inside the transaction cannot be invalidated by a competing writer (BR-4).
 * Any exception rolls the whole transaction back (BR-7).
 */
public final class Database {

    private static final Logger LOG = LoggerFactory.getLogger(Database.class);
    static final int BUSY_TIMEOUT_MS = 10_000;

    private final Path path;
    private final String url;

    public Database(Path path) {
        this.path = path.toAbsolutePath();
        this.url = "jdbc:sqlite:" + this.path;
    }

    public Path path() {
        return path;
    }

    /** Opens a raw connection with the project's pragmas. Prefer {@link #write} / {@link #read}. */
    public Connection open() throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(BUSY_TIMEOUT_MS);
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        return config.createConnection(url);
    }

    /** Runs {@code work} in a write transaction (BEGIN IMMEDIATE); commits on success, rolls back on any failure. */
    public <T> T write(SqlWork<T> work) {
        return inTransaction("BEGIN IMMEDIATE", work, true);
    }

    /** Runs {@code work} in a read transaction so multi-statement reads see one consistent snapshot. */
    public <T> T read(SqlWork<T> work) {
        return inTransaction("BEGIN", work, false);
    }

    private <T> T inTransaction(String begin, SqlWork<T> work, boolean commit) {
        try (Connection c = open()) {
            exec(c, begin);
            try {
                T result = work.run(c);
                exec(c, commit ? "COMMIT" : "ROLLBACK");
                return result;
            } catch (RuntimeException | SQLException | Error e) {
                rollbackQuietly(c);
                throw e;
            }
        } catch (SQLException e) {
            // Includes lock timeouts (SQLITE_BUSY) and constraint violations: never a partial write.
            LOG.warn("database operation failed and was rolled back: sqlite error code {}", e.getErrorCode());
            throw new AppException(ErrorCode.INTERNAL, "internal error; no changes were made");
        }
    }

    private static void rollbackQuietly(Connection c) {
        try {
            exec(c, "ROLLBACK");
        } catch (SQLException ignored) {
            // The transaction may already have been rolled back by SQLite.
        }
    }

    static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** True if the schema exists. Normal startup checks this and never creates or seeds (NFR-2). */
    public boolean isInitialized() {
        if (!Files.exists(path)) {
            return false;
        }
        try (Connection c = open();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'assistance_request'")) {
            return rs.next() && rs.getInt(1) == 1;
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * Deletes the database file and recreates schema + synthetic seed (NFR-2). Only the explicit
     * {@code reset} command calls this.
     */
    public void reset() {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            for (String suffix : new String[] {"", "-wal", "-shm", "-journal"}) {
                Files.deleteIfExists(Path.of(path + suffix));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot reset database at " + path, e);
        }
        // Strip comment lines first (they may contain ';'), then split into statements.
        String schema = loadSchema().replaceAll("(?m)^\\s*--.*$", "");
        write(c -> {
            for (String statement : schema.split(";")) {
                String sql = statement.trim();
                if (!sql.isEmpty()) {
                    exec(c, sql);
                }
            }
            Seed.apply(c);
            return null;
        });
    }

    private static String loadSchema() {
        try (InputStream in = Database.class.getResourceAsStream("/schema.sql")) {
            if (in == null) {
                throw new IllegalStateException("schema.sql missing from classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
