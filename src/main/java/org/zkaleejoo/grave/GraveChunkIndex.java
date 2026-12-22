package org.zkaleejoo.grave;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class GraveChunkIndex {

    private final Map<ChunkKey, Set<UUID>> gravesByChunk = new ConcurrentHashMap<>();
    private final Map<UUID, ChunkKey> chunkByGrave = new ConcurrentHashMap<>();

    void index(UUID graveId, UUID worldId, int blockX, int blockZ) {
        if (graveId == null || worldId == null) {
            return;
        }

        ChunkKey newKey = new ChunkKey(worldId, blockX >> 4, blockZ >> 4);
        ChunkKey previousKey = chunkByGrave.put(graveId, newKey);
        if (previousKey != null && !previousKey.equals(newKey)) {
            removeFromChunk(previousKey, graveId);
        }

        gravesByChunk.compute(newKey, (ignored, existing) -> {
            Set<UUID> ids = existing != null ? existing : ConcurrentHashMap.newKeySet();
            ids.add(graveId);
            return ids;
        });
    }

    void remove(UUID graveId) {
        if (graveId == null) {
            return;
        }

        ChunkKey key = chunkByGrave.remove(graveId);
        if (key != null) {
            removeFromChunk(key, graveId);
        }
    }

    Set<UUID> getGravesInChunk(UUID worldId, int chunkX, int chunkZ) {
        if (worldId == null || gravesByChunk.isEmpty()) {
            return Set.of();
        }

        Set<UUID> ids = gravesByChunk.get(new ChunkKey(worldId, chunkX, chunkZ));
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }

        return Set.copyOf(ids);
    }

    Set<UUID> getGravesInWorld(UUID worldId) {
        if (worldId == null || chunkByGrave.isEmpty()) {
            return Set.of();
        }

        Set<UUID> result = new HashSet<>();
        for (Map.Entry<UUID, ChunkKey> entry : chunkByGrave.entrySet()) {
            if (worldId.equals(entry.getValue().worldId())) {
                result.add(entry.getKey());
            }
        }
        return result.isEmpty() ? Set.of() : Set.copyOf(result);
    }

    boolean isEmpty() {
        return chunkByGrave.isEmpty();
    }

    void clear() {
        gravesByChunk.clear();
        chunkByGrave.clear();
    }

    private void removeFromChunk(ChunkKey key, UUID graveId) {
        gravesByChunk.computeIfPresent(key, (ignored, existing) -> {
            existing.remove(graveId);
            return existing.isEmpty() ? null : existing;
        });
    }

    record ChunkKey(UUID worldId, int chunkX, int chunkZ) {
    }
}
