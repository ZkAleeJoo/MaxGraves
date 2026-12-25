package org.zkaleejoo.storage;

import java.util.Objects;
import java.util.UUID;

import org.zkaleejoo.grave.GraveMarkerType;

public record StoredGraveRecord(
        UUID id,
        UUID ownerUuid,
        String ownerName,
        int ownerLevel,
        String killerName,
        UUID worldUuid,
        String worldName,
        int blockX,
        int blockY,
        int blockZ,
        byte[] itemsBlob,
        int exp,
        long createdAtMillis,
        long despawnAtMillis,
        GraveMarkerType markerType,
        boolean publicAccess) {

    public StoredGraveRecord {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ownerUuid, "ownerUuid");
        ownerName = ownerName == null ? "Unknown" : ownerName;
        worldName = worldName == null ? "" : worldName;
        itemsBlob = itemsBlob == null ? new byte[0] : itemsBlob.clone();
        markerType = markerType == null ? GraveMarkerType.HEAD : markerType;
    }

    @Override
    public byte[] itemsBlob() {
        return itemsBlob.clone();
    }
}
