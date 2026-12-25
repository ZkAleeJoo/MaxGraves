package org.zkaleejoo.storage;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

public interface GraveStorage extends AutoCloseable {

    void initialize() throws SQLException;

    List<StoredGraveRecord> loadAllGraves() throws SQLException;

    List<PendingBlockCleanup> loadPendingBlockCleanups() throws SQLException;

    void saveGraveAsync(StoredGraveRecord record);

    void updateGraveItemsAsync(UUID graveId, byte[] itemsBlob);

    void deleteGraveAsync(UUID graveId);

    void moveGraveToPendingCleanupSync(UUID graveId, PendingBlockCleanup cleanup) throws SQLException;

    void moveGraveToPendingCleanupAsync(UUID graveId, PendingBlockCleanup cleanup);

    void savePendingBlockCleanupAsync(PendingBlockCleanup cleanup);

    void deletePendingBlockCleanupAsync(UUID graveId);

    void flush();

    @Override
    void close();
}
