package org.zkaleejoo.grave;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class Grave {

    private final UUID id;
    private final UUID owner;
    private final Location location;
    private final UUID worldId;
    private final String worldName;
    private final int blockX;
    private final int blockY;
    private final int blockZ;
    private final Object itemsLock = new Object();
    private final List<ItemStack> items;
    private final int exp;
    private final String ownerName;
    private final int ownerLevel;
    private final String killerName;
    private final long createdAtMillis;
    private final long despawnAtMillis;
    private final GraveMarkerType markerType;
    private final boolean publicAccess;

    public Grave(UUID id, UUID owner, String ownerName, int ownerLevel, String killerName, Location location,
            List<ItemStack> items, int exp, long despawnAtMillis, GraveMarkerType markerType, boolean publicAccess) {
        this(
                id,
                owner,
                ownerName,
                ownerLevel,
                killerName,
                location,
                location != null && location.getWorld() != null ? location.getWorld().getUID() : null,
                location != null && location.getWorld() != null ? location.getWorld().getName() : null,
                location != null ? location.getBlockX() : 0,
                location != null ? location.getBlockY() : 0,
                location != null ? location.getBlockZ() : 0,
                items,
                exp,
                System.currentTimeMillis(),
                despawnAtMillis,
                markerType,
                publicAccess);
    }

    public Grave(UUID id, UUID owner, String ownerName, int ownerLevel, String killerName,
            World resolvedWorld, UUID worldId, String worldName, int blockX, int blockY, int blockZ,
            List<ItemStack> items, int exp, long createdAtMillis, long despawnAtMillis,
            GraveMarkerType markerType, boolean publicAccess) {
        this(
                id,
                owner,
                ownerName,
                ownerLevel,
                killerName,
                new Location(resolvedWorld, blockX, blockY, blockZ),
                worldId != null ? worldId : (resolvedWorld != null ? resolvedWorld.getUID() : null),
                (worldName != null && !worldName.isBlank())
                        ? worldName
                        : (resolvedWorld != null ? resolvedWorld.getName() : null),
                blockX,
                blockY,
                blockZ,
                items,
                exp,
                createdAtMillis,
                despawnAtMillis,
                markerType,
                publicAccess);
    }

    private Grave(UUID id, UUID owner, String ownerName, int ownerLevel, String killerName,
            Location location, UUID worldId, String worldName, int blockX, int blockY, int blockZ,
            List<ItemStack> items, int exp, long createdAtMillis, long despawnAtMillis,
            GraveMarkerType markerType, boolean publicAccess) {
        this.id = id;
        this.owner = owner;
        this.ownerName = ownerName;
        this.ownerLevel = ownerLevel;
        this.killerName = killerName;
        this.location = location != null ? location.clone() : new Location(null, blockX, blockY, blockZ);
        this.worldId = worldId;
        this.worldName = worldName;
        this.blockX = blockX;
        this.blockY = blockY;
        this.blockZ = blockZ;
        this.items = new ArrayList<>();
        if (items != null) {
            for (ItemStack item : items) {
                if (item != null && item.getType() != Material.AIR) {
                    this.items.add(item.clone());
                }
            }
        }
        this.exp = Math.max(exp, 0);
        this.createdAtMillis = createdAtMillis;
        this.despawnAtMillis = despawnAtMillis;
        this.markerType = markerType == null ? GraveMarkerType.HEAD : markerType;
        this.publicAccess = publicAccess;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOwner() {
        return owner;
    }

    public Location getLocation() {
        return location.clone();
    }

    public UUID getWorldId() {
        return worldId;
    }

    public String getWorldName() {
        return worldName;
    }

    public String getDisplayWorldName() {
        if (location.getWorld() != null) {
            return location.getWorld().getName();
        }
        return (worldName != null && !worldName.isBlank()) ? worldName : "unknown";
    }

    public int getBlockX() {
        return blockX;
    }

    public int getBlockY() {
        return blockY;
    }

    public int getBlockZ() {
        return blockZ;
    }

    public List<ItemStack> getItems() {
        synchronized (itemsLock) {
            return List.copyOf(items);
        }
    }

    public List<ItemStack> copyItems() {
        synchronized (itemsLock) {
            List<ItemStack> copies = new ArrayList<>(items.size());
            for (ItemStack item : items) {
                if (item != null && item.getType() != Material.AIR) {
                    copies.add(item.clone());
                }
            }
            return copies;
        }
    }

    public void replaceItemsFromInventory(Inventory inventory) {
        synchronized (itemsLock) {
            items.clear();
            for (ItemStack item : inventory.getContents()) {
                if (item != null && item.getType() != Material.AIR) {
                    items.add(item.clone());
                }
            }
        }
    }

    public boolean isEmpty() {
        synchronized (itemsLock) {
            return items.stream()
                    .allMatch(item -> item == null || item.getType() == Material.AIR);
        }
    }

    public int getExp() {
        return exp;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public int getOwnerLevel() {
        return ownerLevel;
    }

    public String getKillerName() {
        return killerName;
    }

    public long getCreatedAtMillis() {
        return createdAtMillis;
    }

    public long getDespawnAtMillis() {
        return despawnAtMillis;
    }

    public GraveMarkerType getMarkerType() {
        return markerType;
    }

    public boolean isPublicAccess() {
        return publicAccess;
    }
}
