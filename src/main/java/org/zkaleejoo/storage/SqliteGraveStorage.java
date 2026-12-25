package org.zkaleejoo.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.zkaleejoo.grave.GraveMarkerType;

public class SqliteGraveStorage implements GraveStorage {

    private static final int CURRENT_SCHEMA_VERSION = 1;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10L;

    private static final String SQL_CREATE_GRAVES_TABLE = """
            CREATE TABLE IF NOT EXISTS graves (
                id TEXT PRIMARY KEY,
                owner_uuid TEXT NOT NULL,
                owner_name TEXT NOT NULL,
                owner_level INTEGER NOT NULL,
                killer_name TEXT,
                world_uuid TEXT,
                world_name TEXT NOT NULL,
                block_x INTEGER NOT NULL,
                block_y INTEGER NOT NULL,
                block_z INTEGER NOT NULL,
                items_blob BLOB NOT NULL,
                exp INTEGER NOT NULL,
                created_at_millis INTEGER NOT NULL,
                despawn_at_millis INTEGER NOT NULL,
                marker_type TEXT NOT NULL,
                public_access INTEGER NOT NULL
            )
            """;

    private static final String SQL_CREATE_GRAVES_OWNER_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_graves_owner_uuid ON graves (owner_uuid)
            """;

    private static final String SQL_CREATE_GRAVES_DESPAWN_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_graves_despawn_at ON graves (despawn_at_millis)
            """;

    private static final String SQL_CREATE_PENDING_CLEANUPS_TABLE = """
            CREATE TABLE IF NOT EXISTS pending_block_cleanups (
                grave_id TEXT PRIMARY KEY,
                world_uuid TEXT,
                world_name TEXT NOT NULL,
                block_x INTEGER NOT NULL,
                block_y INTEGER NOT NULL,
                block_z INTEGER NOT NULL,
                marker_type TEXT NOT NULL
            )
            """;

    private static final String SQL_UPSERT_GRAVE = """
            INSERT OR REPLACE INTO graves (
                id, owner_uuid, owner_name, owner_level, killer_name,
                world_uuid, world_name, block_x, block_y, block_z,
                items_blob, exp, created_at_millis, despawn_at_millis,
                marker_type, public_access
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_UPDATE_GRAVE_ITEMS = """
            UPDATE graves SET items_blob = ? WHERE id = ?
            """;

    private static final String SQL_DELETE_GRAVE = """
            DELETE FROM graves WHERE id = ?
            """;

    private static final String SQL_SELECT_ALL_GRAVES = """
            SELECT id, owner_uuid, owner_name, owner_level, killer_name,
                   world_uuid, world_name, block_x, block_y, block_z,
                   items_blob, exp, created_at_millis, despawn_at_millis,
                   marker_type, public_access
            FROM graves
            ORDER BY despawn_at_millis ASC
            """;

    private static final String SQL_UPSERT_PENDING_CLEANUP = """
            INSERT OR REPLACE INTO pending_block_cleanups (
                grave_id, world_uuid, world_name, block_x, block_y, block_z, marker_type
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SQL_DELETE_PENDING_CLEANUP = """
            DELETE FROM pending_block_cleanups WHERE grave_id = ?
            """;

    private static final String SQL_SELECT_ALL_PENDING_CLEANUPS = """
            SELECT grave_id, world_uuid, world_name, block_x, block_y, block_z, marker_type
            FROM pending_block_cleanups
            """;

    private final Path databasePath;
    private final Logger logger;
    private final Object connectionLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ExecutorService writerExecutor;
    private Connection connection;

    public SqliteGraveStorage(Path databasePath, Logger logger) {
        this.databasePath = Objects.requireNonNull(databasePath, "databasePath").toAbsolutePath().normalize();
        this.logger = Objects.requireNonNull(logger, "logger");
        this.writerExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "MaxGraves-SQLite-Writer");
            thread.setDaemon(false);
            return thread;
        });
    }

    public static Path resolveDatabasePath(Path dataFolder, String configuredRelativePath, Logger logger) {
        Path normalizedBase = dataFolder.toAbsolutePath().normalize();
        String fallback = "data/graves.db";
        String candidate = (configuredRelativePath == null || configuredRelativePath.isBlank())
                ? fallback
                : configuredRelativePath.trim();

        Path resolved = normalizedBase.resolve(candidate).normalize();
        if (!resolved.startsWith(normalizedBase)) {
            if (logger != null) {
                logger.warning("Configured storage.sqlite-file escapes plugin data folder ("
                        + configuredRelativePath + "). Falling back to " + fallback + ".");
            }
            resolved = normalizedBase.resolve(fallback).normalize();
        }
        return resolved;
    }

    public Path getDatabasePath() {
        return databasePath;
    }

    @Override
    public void initialize() throws SQLException {
        synchronized (connectionLock) {
            ensureParentDirectory();
            loadSqliteDriver();
            openConnectionLocked();
            initializeSchemaLocked();
        }
    }

    @Override
    public List<StoredGraveRecord> loadAllGraves() throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            List<StoredGraveRecord> graves = new ArrayList<>();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_SELECT_ALL_GRAVES);
                    ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    try {
                        UUID id = UUID.fromString(rs.getString("id"));
                        UUID ownerUuid = UUID.fromString(rs.getString("owner_uuid"));
                        String ownerName = rs.getString("owner_name");
                        int ownerLevel = rs.getInt("owner_level");
                        String killerName = rs.getString("killer_name");
                        UUID worldUuid = parseNullableUuid(rs.getString("world_uuid"));
                        String worldName = rs.getString("world_name");
                        int blockX = rs.getInt("block_x");
                        int blockY = rs.getInt("block_y");
                        int blockZ = rs.getInt("block_z");
                        byte[] itemsBlob = rs.getBytes("items_blob");
                        int exp = rs.getInt("exp");
                        long createdAtMillis = rs.getLong("created_at_millis");
                        long despawnAtMillis = rs.getLong("despawn_at_millis");
                        GraveMarkerType markerType = GraveMarkerType.fromConfig(rs.getString("marker_type"));
                        boolean publicAccess = rs.getInt("public_access") != 0;

                        graves.add(new StoredGraveRecord(
                                id,
                                ownerUuid,
                                ownerName,
                                ownerLevel,
                                killerName,
                                worldUuid,
                                worldName,
                                blockX,
                                blockY,
                                blockZ,
                                itemsBlob,
                                exp,
                                createdAtMillis,
                                despawnAtMillis,
                                markerType,
                                publicAccess));
                    } catch (IllegalArgumentException ex) {
                        logger.warning("Skipping malformed grave row in SQLite database: " + ex.getMessage());
                    }
                }
            }
            return graves;
        }
    }

    @Override
    public List<PendingBlockCleanup> loadPendingBlockCleanups() throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            List<PendingBlockCleanup> cleanups = new ArrayList<>();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_SELECT_ALL_PENDING_CLEANUPS);
                    ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    try {
                        UUID graveId = UUID.fromString(rs.getString("grave_id"));
                        UUID worldUuid = parseNullableUuid(rs.getString("world_uuid"));
                        String worldName = rs.getString("world_name");
                        int blockX = rs.getInt("block_x");
                        int blockY = rs.getInt("block_y");
                        int blockZ = rs.getInt("block_z");
                        GraveMarkerType markerType = GraveMarkerType.fromConfig(rs.getString("marker_type"));

                        cleanups.add(new PendingBlockCleanup(
                                graveId,
                                worldUuid,
                                worldName,
                                blockX,
                                blockY,
                                blockZ,
                                markerType));
                    } catch (IllegalArgumentException ex) {
                        logger.warning("Skipping malformed pending cleanup row in SQLite database: " + ex.getMessage());
                    }
                }
            }
            return cleanups;
        }
    }

    @Override
    public void saveGraveAsync(StoredGraveRecord record) {
        Objects.requireNonNull(record, "record");
        submitWrite("save grave " + record.id(), () -> saveGraveSync(record));
    }

    @Override
    public void updateGraveItemsAsync(UUID graveId, byte[] itemsBlob) {
        Objects.requireNonNull(graveId, "graveId");
        byte[] snapshot = itemsBlob == null ? new byte[0] : itemsBlob.clone();
        submitWrite("update grave items " + graveId, () -> updateGraveItemsSync(graveId, snapshot));
    }

    @Override
    public void deleteGraveAsync(UUID graveId) {
        Objects.requireNonNull(graveId, "graveId");
        submitWrite("delete grave " + graveId, () -> deleteGraveSync(graveId));
    }

    @Override
    public void moveGraveToPendingCleanupSync(UUID graveId, PendingBlockCleanup cleanup) throws SQLException {
        Objects.requireNonNull(graveId, "graveId");
        Objects.requireNonNull(cleanup, "cleanup");
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement insertStmt = conn.prepareStatement(SQL_UPSERT_PENDING_CLEANUP)) {
                    bindPendingCleanup(insertStmt, cleanup);
                    insertStmt.executeUpdate();
                }
                try (PreparedStatement deleteStmt = conn.prepareStatement(SQL_DELETE_GRAVE)) {
                    deleteStmt.setString(1, graveId.toString());
                    deleteStmt.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackEx) {
                    ex.addSuppressed(rollbackEx);
                }
                throw ex;
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        }
    }

    @Override
    public void moveGraveToPendingCleanupAsync(UUID graveId, PendingBlockCleanup cleanup) {
        Objects.requireNonNull(graveId, "graveId");
        Objects.requireNonNull(cleanup, "cleanup");
        submitWrite("move grave to pending cleanup " + graveId,
                () -> moveGraveToPendingCleanupSync(graveId, cleanup));
    }

    @Override
    public void savePendingBlockCleanupAsync(PendingBlockCleanup cleanup) {
        Objects.requireNonNull(cleanup, "cleanup");
        submitWrite("save pending block cleanup " + cleanup.graveId(), () -> savePendingBlockCleanupSync(cleanup));
    }

    @Override
    public void deletePendingBlockCleanupAsync(UUID graveId) {
        Objects.requireNonNull(graveId, "graveId");
        submitWrite("delete pending block cleanup " + graveId, () -> deletePendingBlockCleanupSync(graveId));
    }

    @Override
    public void flush() {
        if (closed.get() || writerExecutor.isShutdown()) {
            return;
        }
        try {
            Future<?> barrier = writerExecutor.submit(() -> {
            });
            barrier.get();
        } catch (RejectedExecutionException ignored) {
            // Shutdown in progress.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ex) {
            logger.log(Level.SEVERE, "Error while flushing SQLite write queue", ex.getCause());
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        writerExecutor.shutdown();
        try {
            if (!writerExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                logger.warning("Timed out waiting for SQLite writer queue to finish pending operations.");
                writerExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            writerExecutor.shutdownNow();
        }

        synchronized (connectionLock) {
            if (connection == null) {
                return;
            }
            try {
                if (!connection.isClosed()) {
                    try (Statement stmt = connection.createStatement()) {
                        stmt.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                    } catch (SQLException ex) {
                        logger.fine("SQLite WAL checkpoint during close failed: " + ex.getMessage());
                    }
                    connection.close();
                }
            } catch (SQLException ex) {
                logger.log(Level.WARNING, "Failed to close SQLite connection cleanly", ex);
            } finally {
                connection = null;
            }
        }
    }

    private void saveGraveSync(StoredGraveRecord record) throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_UPSERT_GRAVE)) {
                stmt.setString(1, record.id().toString());
                stmt.setString(2, record.ownerUuid().toString());
                stmt.setString(3, record.ownerName());
                stmt.setInt(4, record.ownerLevel());
                stmt.setString(5, record.killerName());
                stmt.setString(6, record.worldUuid() == null ? null : record.worldUuid().toString());
                stmt.setString(7, record.worldName());
                stmt.setInt(8, record.blockX());
                stmt.setInt(9, record.blockY());
                stmt.setInt(10, record.blockZ());
                stmt.setBytes(11, record.itemsBlob());
                stmt.setInt(12, record.exp());
                stmt.setLong(13, record.createdAtMillis());
                stmt.setLong(14, record.despawnAtMillis());
                stmt.setString(15, record.markerType().name());
                stmt.setInt(16, record.publicAccess() ? 1 : 0);
                stmt.executeUpdate();
            }
        }
    }

    private void updateGraveItemsSync(UUID graveId, byte[] itemsBlob) throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_UPDATE_GRAVE_ITEMS)) {
                stmt.setBytes(1, itemsBlob);
                stmt.setString(2, graveId.toString());
                stmt.executeUpdate();
            }
        }
    }

    private void deleteGraveSync(UUID graveId) throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_DELETE_GRAVE)) {
                stmt.setString(1, graveId.toString());
                stmt.executeUpdate();
            }
        }
    }

    private void savePendingBlockCleanupSync(PendingBlockCleanup cleanup) throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_UPSERT_PENDING_CLEANUP)) {
                bindPendingCleanup(stmt, cleanup);
                stmt.executeUpdate();
            }
        }
    }

    private void deletePendingBlockCleanupSync(UUID graveId) throws SQLException {
        synchronized (connectionLock) {
            Connection conn = requireOpenConnectionLocked();
            try (PreparedStatement stmt = conn.prepareStatement(SQL_DELETE_PENDING_CLEANUP)) {
                stmt.setString(1, graveId.toString());
                stmt.executeUpdate();
            }
        }
    }

    private void bindPendingCleanup(PreparedStatement stmt, PendingBlockCleanup cleanup) throws SQLException {
        stmt.setString(1, cleanup.graveId().toString());
        stmt.setString(2, cleanup.worldUuid() == null ? null : cleanup.worldUuid().toString());
        stmt.setString(3, cleanup.worldName());
        stmt.setInt(4, cleanup.blockX());
        stmt.setInt(5, cleanup.blockY());
        stmt.setInt(6, cleanup.blockZ());
        stmt.setString(7, cleanup.markerType().name());
    }

    private void submitWrite(String description, SqlOperation operation) {
        if (closed.get()) {
            logger.warning("Skipping SQLite write after storage shutdown: " + description);
            return;
        }
        try {
            writerExecutor.execute(() -> {
                try {
                    operation.run();
                } catch (SQLException ex) {
                    logger.log(Level.SEVERE, "Failed to " + description + " in SQLite database", ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            logger.warning("SQLite writer rejected operation (" + description + "): " + ex.getMessage());
        }
    }

    private void ensureParentDirectory() throws SQLException {
        Path parent = databasePath.getParent();
        if (parent == null) {
            return;
        }
        try {
            Files.createDirectories(parent);
        } catch (IOException ex) {
            throw new SQLException("Failed to create SQLite database directory: " + parent, ex);
        }
    }

    private void loadSqliteDriver() throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException ex) {
            throw new SQLException("SQLite JDBC driver (org.sqlite.JDBC) is not available on the server classpath.", ex);
        }
    }

    private void openConnectionLocked() throws SQLException {
        String jdbcUrl = "jdbc:sqlite:" + databasePath;
        connection = DriverManager.getConnection(jdbcUrl);
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA journal_mode = WAL");
            stmt.execute("PRAGMA synchronous = FULL");
            stmt.execute("PRAGMA busy_timeout = 5000");
            stmt.execute("PRAGMA foreign_keys = ON");
            stmt.execute("PRAGMA temp_store = MEMORY");
        }
    }

    private void initializeSchemaLocked() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute(SQL_CREATE_GRAVES_TABLE);
            stmt.execute(SQL_CREATE_GRAVES_OWNER_INDEX);
            stmt.execute(SQL_CREATE_GRAVES_DESPAWN_INDEX);
            stmt.execute(SQL_CREATE_PENDING_CLEANUPS_TABLE);

            int version = 0;
            try (ResultSet rs = stmt.executeQuery("PRAGMA user_version")) {
                if (rs.next()) {
                    version = rs.getInt(1);
                }
            }
            if (version < CURRENT_SCHEMA_VERSION) {
                stmt.execute("PRAGMA user_version = " + CURRENT_SCHEMA_VERSION);
            }
        }
    }

    private Connection requireOpenConnectionLocked() throws SQLException {
        if (connection == null || connection.isClosed()) {
            if (closed.get()) {
                throw new SQLException("SQLite storage has already been closed.");
            }
            openConnectionLocked();
        }
        return connection;
    }

    private UUID parseNullableUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return UUID.fromString(raw);
    }

    @FunctionalInterface
    private interface SqlOperation {
        void run() throws SQLException;
    }
}
