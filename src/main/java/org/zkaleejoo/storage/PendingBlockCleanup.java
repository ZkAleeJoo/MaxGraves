package org.zkaleejoo.storage;

import java.util.Objects;
import java.util.UUID;

import org.zkaleejoo.grave.GraveMarkerType;

public record PendingBlockCleanup(
        UUID graveId,
        UUID worldUuid,
        String worldName,
        int blockX,
        int blockY,
        int blockZ,
        GraveMarkerType markerType) {

    public PendingBlockCleanup {
        Objects.requireNonNull(graveId, "graveId");
        worldName = worldName == null ? "" : worldName;
        markerType = markerType == null ? GraveMarkerType.HEAD : markerType;
    }
}
