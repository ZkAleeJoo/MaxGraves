package org.zkaleejoo.grave;

import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.Skull;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.zkaleejoo.scheduler.ScheduledTask;
import org.zkaleejoo.scheduler.SchedulerAdapterFactory;
import org.zkaleejoo.storage.GraveItemSerializer;
import org.zkaleejoo.storage.GraveStorage;
import org.zkaleejoo.storage.PendingBlockCleanup;
import org.zkaleejoo.storage.StoredGraveRecord;
import org.zkaleejoo.MaxGraves;
import org.zkaleejoo.utils.MessageUtils;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.ExperienceOrb;

import java.util.*;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public class GraveManager {

    private static final long HOLOGRAM_SPAWN_RETRY_BACKOFF_MILLIS = 10_000L;

    private final MaxGraves plugin;
    private final GraveStorage storage;
    private final NamespacedKeySet keys;
    private final Map<UUID, Grave> gravesById = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> gravesByPlayer = new ConcurrentHashMap<>();
    private final Map<GraveBlockKey, Grave> gravesByBlock = new ConcurrentHashMap<>();
    private final GraveChunkIndex gravesByChunk = new GraveChunkIndex();
    private final Map<UUID, PendingBlockCleanup> pendingBlockCleanups = new ConcurrentHashMap<>();
    private final GraveChunkIndex pendingCleanupsByChunk = new GraveChunkIndex();
    private final Set<UUID> claimingGraves = ConcurrentHashMap.newKeySet();
    private final Map<UUID, byte[]> lastPersistedItemBlobs = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> removalTasks = new ConcurrentHashMap<>();
    private final Map<UUID, HologramInstance> hologramStates = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> hologramTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> hologramSpawnRetryAfterMillis = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> particleTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Inventory> graveChestInventories = new ConcurrentHashMap<>();
    private final Map<UUID, PendingGraveTeleport> pendingTeleportsByPlayer = new ConcurrentHashMap<>();
    private final GraveTeleportFeedbackGate teleportFeedbackGate = new GraveTeleportFeedbackGate(750L);
    private GraveTeleportCooldown teleportCooldown;
    private GraveMarkerType graveMarkerType;
    private Material graveMarkerMaterial;
    private int graveSearchMaxRadius;
    private boolean hologramEnabled;
    private double hologramBaseHeight;
    private double hologramLineSpacing;
    private long hologramUpdateIntervalTicks;
    private List<String> hologramLines;
    private boolean effectsEnabled;
    private long effectsUpdateIntervalTicks;
    private Particle effectsPrimaryParticle;
    private Particle effectsSecondaryParticle;
    private int effectsPrimaryCount;
    private int effectsSecondaryCount;
    private double effectsSpiralRadius;
    private double effectsSpiralHeight;
    private double effectsVerticalSpeed;
    private boolean effectsAmbientSoundEnabled;
    private Sound effectsAmbientSound;
    private float effectsAmbientSoundVolume;
    private float effectsAmbientSoundPitch;
    private boolean claimAnimationEnabled;
    private long claimAnimationDelayTicks;
    private boolean claimAnimationLightningEnabled;
    private Sound claimAnimationSound;
    private float claimAnimationSoundVolume;
    private float claimAnimationSoundPitch;
    private long teleportWarmupTicks;
    private boolean teleportCancelOnMove;
    private boolean teleportCancelOnDamage;
    private Set<String> blacklistedWorlds;

    public GraveManager(MaxGraves plugin) {
        this(plugin, null);
    }

    public GraveManager(MaxGraves plugin, GraveStorage storage) {
        this.plugin = plugin;
        this.storage = storage;
        this.keys = new NamespacedKeySet(plugin);
        reloadSettings();
    }

    public void loadPersistedGraves() {
        if (storage == null) {
            return;
        }

        int restoredCount = 0;
        int expiredOfflineCount = 0;

        try {
            for (PendingBlockCleanup cleanup : storage.loadPendingBlockCleanups()) {
                registerPendingBlockCleanup(cleanup);
            }

            long now = System.currentTimeMillis();
            for (StoredGraveRecord record : storage.loadAllGraves()) {
                World resolvedWorld = resolveWorld(record.worldUuid(), record.worldName());
                UUID effectiveWorldUuid = resolvedWorld != null ? resolvedWorld.getUID() : record.worldUuid();
                String effectiveWorldName = resolvedWorld != null ? resolvedWorld.getName() : record.worldName();

                if (record.despawnAtMillis() <= now) {
                    PendingBlockCleanup cleanup = new PendingBlockCleanup(
                            record.id(),
                            effectiveWorldUuid,
                            effectiveWorldName,
                            record.blockX(),
                            record.blockY(),
                            record.blockZ(),
                            record.markerType());
                    storage.moveGraveToPendingCleanupSync(record.id(), cleanup);
                    registerPendingBlockCleanup(cleanup);
                    expiredOfflineCount++;
                    continue;
                }

                List<ItemStack> items = GraveItemSerializer.deserialize(record.itemsBlob(), plugin.getLogger());
                Grave grave = new Grave(
                        record.id(),
                        record.ownerUuid(),
                        record.ownerName(),
                        record.ownerLevel(),
                        record.killerName(),
                        resolvedWorld,
                        effectiveWorldUuid,
                        effectiveWorldName,
                        record.blockX(),
                        record.blockY(),
                        record.blockZ(),
                        items,
                        record.exp(),
                        record.createdAtMillis(),
                        record.despawnAtMillis(),
                        record.markerType(),
                        record.publicAccess());

                gravesById.put(grave.getId(), grave);
                gravesByPlayer.computeIfAbsent(grave.getOwner(), ignored -> ConcurrentHashMap.newKeySet())
                        .add(grave.getId());
                lastPersistedItemBlobs.put(grave.getId(), record.itemsBlob());
                indexGraveBlocks(grave);

                teleportCooldown.startCooldown(grave.getId(), grave.getCreatedAtMillis());
                scheduleAutoRemoval(grave);

                if (resolvedWorld != null) {
                    createOrUpdateHologram(grave);
                    createOrUpdateEffects(grave);
                    if (resolvedWorld.isChunkLoaded(grave.getBlockX() >> 4, grave.getBlockZ() >> 4)) {
                        scheduleEnsureMarkerBlock(grave);
                    }
                }

                restoredCount++;
            }
        } catch (SQLException ex) {
            plugin.getLogger().log(Level.SEVERE, "Failed to load persisted graves from SQLite database", ex);
        }

        processPendingCleanupsForLoadedChunks();

        if (restoredCount > 0 || expiredOfflineCount > 0 || !pendingBlockCleanups.isEmpty()) {
            plugin.getLogger().info("Loaded " + restoredCount + " active grave(s) from SQLite ("
                    + expiredOfflineCount + " expired offline, "
                    + pendingBlockCleanups.size() + " pending block cleanup(s)).");
        }
    }

    public void reloadSettings() {
        this.graveMarkerType = plugin.getConfigManager().getGraveMarkerType();
        this.teleportCooldown = new GraveTeleportCooldown(
                plugin.getConfigManager().getGraveTeleportCooldownSeconds() * 1000L);
        for (Grave activeGrave : gravesById.values()) {
            this.teleportCooldown.startCooldown(activeGrave.getId(), activeGrave.getCreatedAtMillis());
        }
        this.graveMarkerMaterial = graveMarkerType.getMaterial();
        this.graveSearchMaxRadius = Math.max(plugin.getConfigManager().getGraveSearchMaxRadius(), 1);
        this.blacklistedWorlds = plugin.getConfigManager().getGraveBlacklistedWorlds();
        this.hologramEnabled = plugin.getConfigManager().isHologramEnabled();
        this.hologramBaseHeight = plugin.getConfigManager().getHologramBaseHeight();
        this.hologramLineSpacing = plugin.getConfigManager().getHologramLineSpacing();
        this.hologramUpdateIntervalTicks = plugin.getConfigManager().getHologramUpdateIntervalTicks();
        this.hologramLines = plugin.getConfigManager().getHologramLines();
        this.effectsEnabled = plugin.getConfigManager().isEffectsEnabled();
        this.effectsUpdateIntervalTicks = plugin.getConfigManager().getEffectsUpdateIntervalTicks();
        this.effectsPrimaryParticle = resolveParticle(plugin.getConfigManager().getEffectsPrimaryParticle(),
                Particle.SOUL);
        this.effectsSecondaryParticle = resolveParticle(plugin.getConfigManager().getEffectsSecondaryParticle(),
                Particle.SMOKE);
        this.effectsPrimaryCount = plugin.getConfigManager().getEffectsPrimaryCount();
        this.effectsSecondaryCount = plugin.getConfigManager().getEffectsSecondaryCount();
        this.effectsSpiralRadius = plugin.getConfigManager().getEffectsSpiralRadius();
        this.effectsSpiralHeight = plugin.getConfigManager().getEffectsSpiralHeight();
        this.effectsVerticalSpeed = plugin.getConfigManager().getEffectsVerticalSpeed();
        this.effectsAmbientSoundEnabled = plugin.getConfigManager().isEffectsAmbientSoundEnabled();
        this.effectsAmbientSound = resolveSound(
                plugin.getConfigManager().getEffectsAmbientSound(),
                Sound.BLOCK_SOUL_SAND_HIT,
                "grave.effects.ambient-sound.type");
        this.effectsAmbientSoundVolume = plugin.getConfigManager().getEffectsAmbientSoundVolume();
        this.effectsAmbientSoundPitch = plugin.getConfigManager().getEffectsAmbientSoundPitch();
        this.claimAnimationEnabled = plugin.getConfigManager().isClaimAnimationEnabled();
        this.claimAnimationDelayTicks = plugin.getConfigManager().getClaimAnimationDelayTicks();
        this.claimAnimationLightningEnabled = plugin.getConfigManager().isClaimAnimationLightningEnabled();
        this.claimAnimationSound = resolveSound(
                plugin.getConfigManager().getClaimAnimationSound(),
                Sound.ITEM_TOTEM_USE,
                "grave.claim-animation.sound.type");
        this.claimAnimationSoundVolume = plugin.getConfigManager().getClaimAnimationSoundVolume();
        this.claimAnimationSoundPitch = plugin.getConfigManager().getClaimAnimationSoundPitch();
        this.teleportWarmupTicks = plugin.getConfigManager().getGraveTeleportWarmupSeconds() * 20L;
        this.teleportCancelOnMove = plugin.getConfigManager().isGraveTeleportCancelOnMove();
        this.teleportCancelOnDamage = plugin.getConfigManager().isGraveTeleportCancelOnDamage();
        cancelAllPendingTeleports(false);

        refreshAllHolograms();
        refreshAllEffects();
    }

    public Optional<Grave> createGrave(Player player, Location deathLocation, List<ItemStack> drops, int droppedExp,
            String killerName, boolean killedByPlayer) {
        if (isWorldBlacklisted(deathLocation)) {
            return Optional.empty();
        }
        Location graveLocation = findValidGraveLocation(deathLocation);
        if (graveLocation == null) {
            return Optional.empty();
        }

        Block block = graveLocation.getBlock();
        if (!placeMarkerBlock(player, block)) {
            return Optional.empty();
        }

        List<ItemStack> storedItems = drops.stream()
                .filter(Objects::nonNull)
                .filter(item -> item.getType() != Material.AIR)
                .map(ItemStack::clone)
                .toList();
        if (graveMarkerType == GraveMarkerType.CHEST && storedItems.size() > 54) {
            List<ItemStack> chestItems = new ArrayList<>(storedItems.subList(0, 54));
            List<ItemStack> overflowItems = storedItems.subList(54, storedItems.size());
            Location overflowLocation = block.getLocation().add(0.5D, 0.5D, 0.5D);
            for (ItemStack overflowItem : overflowItems) {
                block.getWorld().dropItemNaturally(overflowLocation, overflowItem.clone());
            }
            storedItems = chestItems;
        }

        Location markerLocation = block.getLocation();

        UUID graveId = UUID.randomUUID();
        long despawnAtMillis = System.currentTimeMillis()
                + (Math.max(plugin.getConfigManager().getGraveDespawnTime(), 1) * 1000L);
        boolean publicAccess = GraveAccessPolicy.resolvePublicAccess(
                plugin.getConfigManager().isPublicPlayerKillAccess(),
                killedByPlayer);
        Grave grave = new Grave(
                graveId,
                player.getUniqueId(),
                player.getName(),
                player.getLevel(),
                killerName,
                markerLocation,
                storedItems,
                Math.max(droppedExp, 0),
                despawnAtMillis,
                graveMarkerType,
                publicAccess);

        gravesById.put(graveId, grave);
        gravesByPlayer.computeIfAbsent(player.getUniqueId(), ignored -> ConcurrentHashMap.newKeySet()).add(graveId);

        indexGraveBlocks(grave);
        persistNewGrave(grave);

        createOrUpdateHologram(grave);
        createOrUpdateEffects(grave);
        scheduleAutoRemoval(grave);
        teleportCooldown.startCooldown(grave.getId(), grave.getCreatedAtMillis());

        return Optional.of(grave);
    }

    public int giveLocatorsForPlayer(Player player) {
        if (!plugin.getConfigManager().isLocatorMapEnabled()) {
            return 0;
        }
        List<Grave> playerGraves = getGravesByPlayer(player.getUniqueId());
        if (playerGraves.isEmpty()) {
            return 0;
        }

        Set<UUID> existingLocatorTargets = new HashSet<>();
        for (ItemStack item : player.getInventory().getContents()) {
            getLocatorTarget(item).ifPresent(existingLocatorTargets::add);
        }
        int givenLocators = 0;
        for (Grave grave : playerGraves) {
            if (!existingLocatorTargets.contains(grave.getId())) {
                giveLocatorMap(player, grave);
                existingLocatorTargets.add(grave.getId());
                givenLocators++;
            }
        }

        return givenLocators;
    }

    public Optional<Grave> getGraveByBlock(Location location) {
        if (location == null || location.getWorld() == null) {
            return Optional.empty();
        }

        return Optional.ofNullable(gravesByBlock.get(toBlockKey(location)));
    }

    public Optional<Grave> getGraveByMarkerBlock(Block block) {
        if (!hasActiveGraves()) {
            return Optional.empty();
        }
        GraveBlockKey key = new GraveBlockKey(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        return Optional.ofNullable(gravesByBlock.get(key));
    }

    public boolean hasActiveGraves() {
        return !gravesByBlock.isEmpty();
    }

    public Optional<Grave> getGraveByPlayer(UUID playerId) {
        return getGravesByPlayer(playerId).stream().findFirst();
    }

    public boolean hasActiveGrave(UUID playerId) {
        Set<UUID> graveIds = gravesByPlayer.get(playerId);
        return graveIds != null && graveIds.stream().anyMatch(gravesById::containsKey);
    }

    @SuppressWarnings("null")
    public List<Grave> getGravesByPlayer(UUID playerId) {
        Set<UUID> graveIds = gravesByPlayer.get(playerId);
        if (graveIds == null || graveIds.isEmpty()) {
            return List.of();
        }

        return graveIds.stream()
                .map(gravesById::get)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingLong(Grave::getDespawnAtMillis))
                .toList();
    }

    public boolean isGraveClaiming(UUID graveId) {
        return graveId != null && claimingGraves.contains(graveId);
    }

    public boolean claimGrave(Player player, Grave grave) {
        if (!canAccessGrave(player, grave)) {
            return false;
        }

        UUID graveId = grave.getId();
        if (!gravesById.containsKey(graveId) || !claimingGraves.add(graveId)) {
            return false;
        }

        ScheduledTask removalTask = removalTasks.remove(graveId);
        if (removalTask != null) {
            removalTask.cancel();
        }
        cancelPendingTeleportsForGrave(graveId);

        Location baseLocation = resolveLoadedLocation(grave);
        Location claimLocation = (baseLocation != null ? baseLocation : grave.getLocation()).clone()
                .add(0.5D, 0D, 0.5D);

        playClaimAnimation(claimLocation);

        if (claimAnimationDelayTicks <= 0L || claimLocation.getWorld() == null) {
            finishClaimImmediate(player, grave, claimLocation);
            return true;
        }

        UUID claimerId = player.getUniqueId();
        plugin.getSchedulerAdapter().runAtLocationLater(claimLocation,
                () -> finishClaimDelayed(claimerId, graveId, claimLocation),
                claimAnimationDelayTicks);

        return true;
    }

    private void finishClaimImmediate(Player player, Grave grave, Location claimLocation) {
        UUID graveId = grave.getId();
        List<ItemStack> rewards = grave.copyItems();
        int rewardExp = Math.max(grave.getExp(), 0);
        UUID ownerId = grave.getOwner();

        removeGrave(graveId);
        claimingGraves.remove(graveId);

        if (player.isOnline()) {
            removeLocatorItems(player, graveId);
            giveItems(player, rewards);
            if (rewardExp > 0) {
                player.giveExp(rewardExp);
            }
        } else {
            dropRewardsAtLocation(claimLocation, rewards, rewardExp);
        }

        if (!player.getUniqueId().equals(ownerId)) {
            removeLocatorFromOnlinePlayer(ownerId, graveId);
        }
    }

    private void finishClaimDelayed(UUID claimerId, UUID graveId, Location claimLocation) {
        Grave grave = gravesById.get(graveId);
        if (grave == null) {
            claimingGraves.remove(graveId);
            return;
        }

        List<ItemStack> rewards = grave.copyItems();
        int rewardExp = Math.max(grave.getExp(), 0);
        UUID ownerId = grave.getOwner();

        removeGrave(graveId);
        claimingGraves.remove(graveId);

        Player claimer = Bukkit.getPlayer(claimerId);
        if (claimer != null && claimer.isOnline()) {
            plugin.getSchedulerAdapter().runForPlayer(claimer, () -> {
                if (claimer.isOnline()) {
                    removeLocatorItems(claimer, graveId);
                    giveItems(claimer, rewards);
                    if (rewardExp > 0) {
                        claimer.giveExp(rewardExp);
                    }
                } else {
                    dropRewardsAtLocation(claimLocation, rewards, rewardExp);
                }
            });
        } else {
            dropRewardsAtLocation(claimLocation, rewards, rewardExp);
        }

        if (!claimerId.equals(ownerId)) {
            removeLocatorFromOnlinePlayer(ownerId, graveId);
        }
    }

    private void removeLocatorFromOnlinePlayer(UUID playerId, UUID graveId) {
        Player onlinePlayer = Bukkit.getPlayer(playerId);
        if (onlinePlayer != null && onlinePlayer.isOnline()) {
            plugin.getSchedulerAdapter().runForPlayer(onlinePlayer, () -> {
                if (onlinePlayer.isOnline()) {
                    removeLocatorItems(onlinePlayer, graveId);
                }
            });
        }
    }

    public boolean canAccessGrave(Player player, Grave grave) {
        return grave.getOwner().equals(player.getUniqueId()) || grave.isPublicAccess();
    }

    private boolean teleportOwnerToGrave(Player player, Grave grave) {
        Location liveLocation = resolveLoadedLocation(grave);
        if (!grave.getOwner().equals(player.getUniqueId())
                || liveLocation == null
                || isTeleportCooldownActive(grave)) {
            return false;
        }

        Location destination = liveLocation.clone().add(0.5D, 1D, 0.5D);
        player.teleportAsync(destination).thenAccept(success -> {
            if (!success) {
                return;
            }
            ensureHologram(grave);
            if (teleportFeedbackGate.shouldAnnounce(player.getUniqueId(), grave.getId(),
                    System.currentTimeMillis())) {
                player.sendMessage(MessageUtils.getColoredMessage(
                        plugin.getConfigManager().getPrefix() + plugin.getConfigManager().getMsgLocatorUsed()));
            }
        });
        return true;
    }

    public GraveTeleportResult requestOwnerTeleportToGrave(Player player, Grave grave) {
        if (!grave.getOwner().equals(player.getUniqueId()) || resolveLoadedLocation(grave) == null) {
            return GraveTeleportResult.UNAVAILABLE;
        }

        if (isTeleportCooldownActive(grave)) {
            return GraveTeleportResult.COOLDOWN_ACTIVE;
        }

        PendingGraveTeleport existingTeleport = pendingTeleportsByPlayer.get(player.getUniqueId());
        if (existingTeleport != null) {
            return GraveTeleportResult.ALREADY_PENDING;
        }

        if (teleportWarmupTicks <= 0L) {
            return teleportOwnerToGrave(player, grave)
                    ? GraveTeleportResult.TELEPORTED
                    : GraveTeleportResult.UNAVAILABLE;
        }

        UUID playerId = player.getUniqueId();
        UUID graveId = grave.getId();
        ScheduledTask task = plugin.getSchedulerAdapter().runForPlayerLater(player,
                () -> completePendingTeleport(playerId, graveId),
                teleportWarmupTicks);
        pendingTeleportsByPlayer.put(playerId, new PendingGraveTeleport(graveId, task));
        return GraveTeleportResult.WARMUP_STARTED;
    }

    public boolean giveLocatorForGrave(Player player, Grave grave) {
        if (!plugin.getConfigManager().isLocatorMapEnabled() || !grave.getOwner().equals(player.getUniqueId())) {
            return false;
        }

        removeLocatorItems(player, grave.getId());
        giveLocatorMap(player, grave);
        return true;
    }

    public boolean isTeleportCooldownActive(Grave grave) {
        return !teleportCooldown.canTeleport(grave.getId(), System.currentTimeMillis());
    }

    public long getTeleportCooldownRemainingSeconds(Grave grave) {
        return teleportCooldown.remainingSeconds(grave.getId(), System.currentTimeMillis());
    }

    public long getTeleportWarmupSeconds() {
        return Math.max(teleportWarmupTicks / 20L, 0L);
    }

    public boolean cancelPendingTeleportForMove(Player player, Location from, Location to) {
        if (!pendingTeleportsByPlayer.containsKey(player.getUniqueId()) || from == null || to == null) {
            return false;
        }

        String fromWorld = from.getWorld() == null ? null : from.getWorld().getName();
        String toWorld = to.getWorld() == null ? null : to.getWorld().getName();
        if (!GraveTeleportWarmupPolicy.shouldCancelForMove(
                teleportCancelOnMove,
                fromWorld, from.getBlockX(), from.getBlockY(), from.getBlockZ(),
                toWorld, to.getBlockX(), to.getBlockY(), to.getBlockZ())) {
            return false;
        }

        return cancelPendingTeleport(player, true);
    }

    public boolean cancelPendingTeleportForDamage(Player player) {
        if (!teleportCancelOnDamage) {
            return false;
        }

        return cancelPendingTeleport(player, true);
    }

    public boolean cancelPendingTeleport(Player player, boolean notify) {
        PendingGraveTeleport pendingTeleport = pendingTeleportsByPlayer.remove(player.getUniqueId());
        if (pendingTeleport == null) {
            return false;
        }

        pendingTeleport.task().cancel();
        if (notify && player.isOnline()) {
            player.sendMessage(MessageUtils.getColoredMessage(
                    plugin.getConfigManager().getPrefix()
                            + plugin.getConfigManager().getMsgTeleportWarmupCancelled()));
        }
        return true;
    }

    private void completePendingTeleport(UUID playerId, UUID graveId) {
        PendingGraveTeleport pendingTeleport = pendingTeleportsByPlayer.get(playerId);
        if (pendingTeleport == null || !pendingTeleport.graveId().equals(graveId)) {
            return;
        }

        pendingTeleportsByPlayer.remove(playerId);
        Player player = Bukkit.getPlayer(playerId);
        Grave grave = gravesById.get(graveId);
        if (player == null || !player.isOnline() || grave == null) {
            return;
        }

        if (!teleportOwnerToGrave(player, grave)) {
            player.sendMessage(MessageUtils.getColoredMessage(
                    plugin.getConfigManager().getPrefix()
                            + plugin.getConfigManager().getMsgInfoTeleportUnavailable()));
        }
    }

    private void cancelPendingTeleportsForGrave(UUID graveId) {
        for (Map.Entry<UUID, PendingGraveTeleport> entry : new HashSet<>(pendingTeleportsByPlayer.entrySet())) {
            if (!entry.getValue().graveId().equals(graveId)) {
                continue;
            }

            pendingTeleportsByPlayer.remove(entry.getKey());
            entry.getValue().task().cancel();
        }
    }

    private void cancelAllPendingTeleports(boolean notify) {
        for (UUID playerId : new HashSet<>(pendingTeleportsByPlayer.keySet())) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) {
                cancelPendingTeleport(player, notify);
                continue;
            }

            PendingGraveTeleport pendingTeleport = pendingTeleportsByPlayer.remove(playerId);
            if (pendingTeleport != null) {
                pendingTeleport.task().cancel();
            }
        }
    }

    private void playClaimAnimation(Location location) {
        if (!claimAnimationEnabled || location.getWorld() == null) {
            return;
        }

        World world = location.getWorld();
        world.playSound(location, claimAnimationSound, claimAnimationSoundVolume, claimAnimationSoundPitch);

        if (claimAnimationLightningEnabled) {
            world.strikeLightningEffect(location);
        }
    }

    private void dropRewardsAtLocation(Location fallbackLocation, List<ItemStack> items, int exp) {
        if (fallbackLocation == null || fallbackLocation.getWorld() == null) {
            return;
        }

        Runnable dropAction = () -> {
            World world = fallbackLocation.getWorld();
            if (world == null) {
                return;
            }

            for (ItemStack item : items) {
                if (item != null && item.getType() != Material.AIR) {
                    world.dropItemNaturally(fallbackLocation, item.clone());
                }
            }

            if (exp > 0) {
                world.spawn(fallbackLocation, ExperienceOrb.class, orb -> orb.setExperience(exp));
            }
        };

        if (!SchedulerAdapterFactory.isFolia() && Bukkit.isPrimaryThread()) {
            dropAction.run();
        } else if (plugin.isEnabled()) {
            plugin.getSchedulerAdapter().runAtLocation(fallbackLocation, dropAction);
        }
    }

    public void removeGraveForPlayer(UUID playerId, boolean removeLocator) {
        Set<UUID> graveIds = gravesByPlayer.get(playerId);
        if (graveIds == null || graveIds.isEmpty()) {
            return;
        }

        Player onlinePlayer = removeLocator ? Bukkit.getPlayer(playerId) : null;

        for (UUID graveId : new HashSet<>(graveIds)) {
            removeGrave(graveId);
            if (onlinePlayer != null && onlinePlayer.isOnline()) {
                removeLocatorFromOnlinePlayer(playerId, graveId);
            }
        }
    }

    public Optional<UUID> getLocatorTarget(ItemStack item) {
        if (item == null || item.getType() != Material.FILLED_MAP || !item.hasItemMeta()) {
            return Optional.empty();
        }

        ItemMeta meta = item.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        @SuppressWarnings("null")
        String rawId = pdc.get(keys.graveIdKey(), PersistentDataType.STRING);

        if (rawId == null) {
            return Optional.empty();
        }

        try {
            return Optional.of(UUID.fromString(rawId));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    public Optional<Grave> getGraveById(UUID id) {
        return Optional.ofNullable(gravesById.get(id));
    }

    public void shutdown() {
        cancelAllPendingTeleports(false);

        for (Map.Entry<UUID, Inventory> entry : new ArrayList<>(graveChestInventories.entrySet())) {
            UUID graveId = entry.getKey();
            Inventory inventory = entry.getValue();
            Grave grave = gravesById.get(graveId);
            if (grave != null && grave.getMarkerType() == GraveMarkerType.CHEST) {
                grave.replaceItemsFromInventory(inventory);
                if (grave.isEmpty()) {
                    if (storage != null) {
                        storage.moveGraveToPendingCleanupAsync(graveId, toPendingBlockCleanup(grave));
                    }
                } else {
                    persistUpdatedGraveItems(grave);
                }
            }

            for (HumanEntity viewer : new ArrayList<>(inventory.getViewers())) {
                try {
                    viewer.closeInventory();
                } catch (Exception ignored) {
                    // Best effort during shutdown/Folia disable.
                }
            }
        }
        graveChestInventories.clear();

        for (ScheduledTask task : new ArrayList<>(removalTasks.values())) {
            task.cancel();
        }
        removalTasks.clear();

        for (ScheduledTask task : new ArrayList<>(hologramTasks.values())) {
            task.cancel();
        }
        hologramTasks.clear();

        for (ScheduledTask task : new ArrayList<>(particleTasks.values())) {
            task.cancel();
        }
        particleTasks.clear();

        for (UUID graveId : new ArrayList<>(hologramStates.keySet())) {
            despawnHologramEntities(graveId);
        }
        hologramStates.clear();

        gravesById.clear();
        gravesByPlayer.clear();
        gravesByBlock.clear();
        gravesByChunk.clear();
        pendingBlockCleanups.clear();
        pendingCleanupsByChunk.clear();
        claimingGraves.clear();
        lastPersistedItemBlobs.clear();
        hologramSpawnRetryAfterMillis.clear();
        teleportFeedbackGate.clear();
        if (teleportCooldown != null) {
            teleportCooldown.clear();
        }

        if (storage != null) {
            storage.flush();
        }
    }

    public void clearAll() {
        cancelAllPendingTeleports(false);
        new HashSet<>(gravesById.keySet()).forEach(this::removeGrave);
        gravesByChunk.clear();
        pendingBlockCleanups.clear();
        pendingCleanupsByChunk.clear();
        claimingGraves.clear();
        lastPersistedItemBlobs.clear();
        hologramSpawnRetryAfterMillis.clear();
        teleportFeedbackGate.clear();
        if (teleportCooldown != null) {
            teleportCooldown.clear();
        }
    }

    @SuppressWarnings("null")
    public boolean openGraveChest(Player player, Grave grave) {
        if (grave.getMarkerType() != GraveMarkerType.CHEST || !canAccessGrave(player, grave)) {
            return false;
        }

        Inventory inventory = graveChestInventories.computeIfAbsent(grave.getId(),
                ignored -> createGraveChestInventory(grave));
        player.openInventory(inventory);
        return true;
    }

    public void syncGraveChestInventory(Player player, UUID graveId, Inventory inventory) {
        Grave grave = gravesById.get(graveId);
        if (grave == null || grave.getMarkerType() != GraveMarkerType.CHEST) {
            return;
        }

        grave.replaceItemsFromInventory(inventory);
        if (!grave.isEmpty()) {
            persistUpdatedGraveItems(grave);
            return;
        }

        completeEmptyChestGrave(player, grave);
    }

    private Inventory createGraveChestInventory(Grave grave) {
        List<ItemStack> snapshotItems = grave.copyItems();
        int size = Math.min(54, Math.max(9, ((Math.max(snapshotItems.size(), 1) - 1) / 9 + 1) * 9));
        GraveChestHolder holder = new GraveChestHolder(grave.getId());
        Inventory inventory = Bukkit.createInventory(holder, size);
        holder.setInventory(inventory);
        for (ItemStack item : snapshotItems) {
            if (item != null && item.getType() != Material.AIR) {
                inventory.addItem(item);
            }
        }
        return inventory;
    }

    private void completeEmptyChestGrave(Player player, Grave grave) {
        int rewardExp = Math.max(grave.getExp(), 0);
        UUID graveId = grave.getId();

        removeGrave(graveId);
        removeLocatorFromOnlinePlayer(grave.getOwner(), graveId);

        if (rewardExp > 0) {
            player.giveExp(rewardExp);
        }

        player.sendMessage(MessageUtils.getColoredMessage(
                plugin.getConfigManager().getPrefix() + plugin.getConfigManager().getMsgGraveClaimed()));
    }

    private void giveItems(Player player, List<ItemStack> items) {
        for (ItemStack item : items) {
            if (tryAutoEquip(player, item)) {
                continue;
            }

            Map<Integer, ItemStack> overflow = player.getInventory().addItem(item.clone());
            overflow.values().forEach(rest -> player.getWorld().dropItemNaturally(player.getLocation(), rest));
        }
    }

    private void removeGrave(UUID graveId) {
        Grave grave = gravesById.remove(graveId);
        if (grave == null) {
            return;
        }

        deindexGraveBlocks(grave);
        teleportCooldown.remove(graveId);
        lastPersistedItemBlobs.remove(graveId);

        Set<UUID> ownerGraves = gravesByPlayer.get(grave.getOwner());
        if (ownerGraves != null) {
            ownerGraves.remove(graveId);
            if (ownerGraves.isEmpty()) {
                gravesByPlayer.remove(grave.getOwner(), ownerGraves);
            }
        }

        ScheduledTask task = removalTasks.remove(graveId);
        if (task != null) {
            task.cancel();
        }

        removeHologram(graveId);
        removeEffects(graveId);
        closeAndRemoveChestInventory(graveId);
        cancelPendingTeleportsForGrave(graveId);

        Location location = resolveLoadedLocation(grave);
        boolean chunkLoaded = location != null
                && location.getWorld() != null
                && location.getWorld().isChunkLoaded(grave.getBlockX() >> 4, grave.getBlockZ() >> 4);

        if (chunkLoaded) {
            if (storage != null) {
                storage.deleteGraveAsync(graveId);
            }
            scheduleRemoveMarkerBlock(location, grave.getMarkerType());
            return;
        }

        PendingBlockCleanup cleanup = toPendingBlockCleanup(grave);
        registerPendingBlockCleanup(cleanup);
        if (storage != null) {
            storage.moveGraveToPendingCleanupAsync(graveId, cleanup);
        }
    }

    private void scheduleRemoveMarkerBlock(Location location, GraveMarkerType markerType) {
        if (location == null || location.getWorld() == null) {
            return;
        }

        if (!SchedulerAdapterFactory.isFolia() && Bukkit.isPrimaryThread()) {
            removeMarkerBlockNow(location, markerType, false);
            return;
        }

        if (plugin.isEnabled()) {
            plugin.getSchedulerAdapter().runAtLocation(location,
                    () -> removeMarkerBlockNow(location, markerType, false));
        }
    }

    private void removeMarkerBlockNow(Location location, GraveMarkerType markerType, boolean requireEmptyChest) {
        if (location == null || location.getWorld() == null) {
            return;
        }

        Block block = location.getBlock();
        try {
            if (!isExpectedMarkerBlock(block, markerType)) {
                return;
            }
            if (block.getState() instanceof Container container) {
                if (requireEmptyChest && !container.getInventory().isEmpty()) {
                    return;
                }
                container.getInventory().clear();
                container.update(true, false);
            }
            block.setType(Material.AIR, false);
        } catch (Exception e) {
            plugin.getLogger().fine("Could not remove grave marker block: " + e.getMessage());
        }
    }

    private boolean isExpectedMarkerBlock(Block block, GraveMarkerType markerType) {
        Material markerMaterial = markerType.getMaterial();
        return block.getType() == markerMaterial
                || (markerMaterial == Material.PLAYER_HEAD && block.getType() == Material.PLAYER_WALL_HEAD);
    }

    private void closeAndRemoveChestInventory(UUID graveId) {
        Inventory inventory = graveChestInventories.remove(graveId);
        if (inventory == null) {
            return;
        }

        for (HumanEntity viewer : new ArrayList<>(inventory.getViewers())) {
            if (viewer instanceof Player player) {
                plugin.getSchedulerAdapter().runForPlayer(player, player::closeInventory);
            }
        }
    }

    private void removeLocatorItems(Player player, UUID graveId) {
        ItemStack[] contents = player.getInventory().getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack item = contents[slot];
            Optional<UUID> target = getLocatorTarget(item);
            if (target.isPresent() && target.get().equals(graveId)) {
                player.getInventory().setItem(slot, null);
            }
        }
    }

    private void scheduleAutoRemoval(Grave grave) {
        UUID graveId = grave.getId();
        ScheduledTask existing = removalTasks.remove(graveId);
        if (existing != null) {
            existing.cancel();
        }

        long ticks = Math.max((grave.getDespawnAtMillis() - System.currentTimeMillis()) / 50L, 1L);
        ScheduledTask task = plugin.getSchedulerAdapter().runLater(() -> expireGrave(graveId), ticks);
        removalTasks.put(graveId, task);
    }

    private void expireGrave(UUID graveId) {
        Grave grave = gravesById.get(graveId);
        if (grave == null || claimingGraves.contains(graveId)) {
            return;
        }

        removeGrave(graveId);
        Player owner = Bukkit.getPlayer(grave.getOwner());
        if (owner != null && owner.isOnline()) {
            plugin.getSchedulerAdapter().runForPlayer(owner, () -> {
                if (!owner.isOnline()) {
                    return;
                }
                owner.sendMessage(MessageUtils.getColoredMessage(
                        plugin.getConfigManager().getPrefix() + plugin.getConfigManager().getMsgGraveExpired()));
                removeLocatorItems(owner, graveId);
            });
        }
    }

    public void handleChunkLoaded(Chunk chunk) {
        if (chunk == null) {
            return;
        }

        processPendingCleanupsInChunk(chunk);

        if (gravesByChunk.isEmpty()) {
            return;
        }

        Set<UUID> graveIds = gravesByChunk.getGravesInChunk(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        if (graveIds.isEmpty()) {
            return;
        }

        for (UUID graveId : graveIds) {
            Grave grave = gravesById.get(graveId);
            if (grave == null) {
                continue;
            }
            scheduleEnsureMarkerBlock(grave);
            if (hologramEnabled && !hologramLines.isEmpty()) {
                ensureHologram(grave);
            }
        }
    }

    public void handleChunkUnloaded(Chunk chunk) {
        if (chunk == null || gravesByChunk.isEmpty()) {
            return;
        }

        Set<UUID> graveIds = gravesByChunk.getGravesInChunk(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        if (graveIds.isEmpty()) {
            return;
        }

        for (UUID graveId : graveIds) {
            despawnHologramEntities(graveId);
        }
    }

    public void handleWorldLoaded(World world) {
        if (world == null) {
            return;
        }

        reindexNullWorldEntries(world);
        processPendingCleanupsInWorld(world);

        if (gravesByChunk.isEmpty()) {
            return;
        }

        Set<UUID> graveIds = gravesByChunk.getGravesInWorld(world.getUID());
        if (graveIds.isEmpty()) {
            return;
        }

        for (UUID graveId : graveIds) {
            Grave grave = gravesById.get(graveId);
            if (grave == null) {
                continue;
            }
            if (world.isChunkLoaded(grave.getBlockX() >> 4, grave.getBlockZ() >> 4)) {
                scheduleEnsureMarkerBlock(grave);
            }
            if (hologramEnabled && !hologramLines.isEmpty()) {
                ensureHologram(grave);
            }
            ensureEffects(grave);
        }
    }

    public void handleWorldUnloaded(World world) {
        if (world == null || gravesByChunk.isEmpty()) {
            return;
        }

        Set<UUID> graveIds = gravesByChunk.getGravesInWorld(world.getUID());
        if (graveIds.isEmpty()) {
            return;
        }

        for (UUID graveId : graveIds) {
            removeHologram(graveId);
            removeEffects(graveId);
        }
    }

    private void refreshAllHolograms() {
        Set<UUID> trackedIds = new HashSet<>(hologramStates.keySet());
        trackedIds.addAll(hologramTasks.keySet());
        for (UUID graveId : trackedIds) {
            if (!gravesById.containsKey(graveId)) {
                removeHologram(graveId);
            }
        }

        for (Grave grave : gravesById.values()) {
            createOrUpdateHologram(grave);
        }
    }

    private void refreshAllEffects() {
        for (UUID graveId : new HashSet<>(particleTasks.keySet())) {
            removeEffects(graveId);
        }

        for (Grave grave : gravesById.values()) {
            createOrUpdateEffects(grave);
        }
    }

    private void ensureEffects(Grave grave) {
        if (!effectsEnabled || !grave.getMarkerType().supportsEffects()) {
            return;
        }

        if (!particleTasks.containsKey(grave.getId())) {
            createOrUpdateEffects(grave);
        }
    }

    private void createOrUpdateEffects(Grave grave) {
        removeEffects(grave.getId());

        if (!grave.getMarkerType().supportsEffects()) {
            return;
        }

        Location marker = resolveLoadedLocation(grave);
        if (!effectsEnabled || marker == null) {
            return;
        }

        UUID graveId = grave.getId();
        Location center = marker.clone().add(0.5D, 0.25D, 0.5D);
        int chunkX = marker.getBlockX() >> 4;
        int chunkZ = marker.getBlockZ() >> 4;
        ScheduledTask particleTask = plugin.getSchedulerAdapter().runAtLocationTimer(marker,
                new Runnable() {
                    private double angle;
                    private double offsetY;

                    @Override
                    public void run() {
                        World world = resolveLoadedWorld(grave);
                        if (world == null || !world.isChunkLoaded(chunkX, chunkZ)) {
                            return;
                        }
                        if (center.getWorld() != world) {
                            center.setWorld(world);
                        }

                        double x = center.getX() + (Math.cos(angle) * effectsSpiralRadius);
                        double z = center.getZ() + (Math.sin(angle) * effectsSpiralRadius);
                        double y = center.getY() + offsetY;

                        world.spawnParticle(effectsPrimaryParticle, x, y, z, effectsPrimaryCount, 0.05D, 0.08D, 0.05D,
                                0.005D);
                        world.spawnParticle(effectsSecondaryParticle, center.getX(),
                                center.getY() + (effectsSpiralHeight * 0.5D), center.getZ(), effectsSecondaryCount,
                                0.25D,
                                0.45D, 0.25D, 0.002D);

                        if (effectsAmbientSoundEnabled && ThreadLocalRandom.current().nextDouble() <= 0.09D) {
                            world.playSound(center, effectsAmbientSound, effectsAmbientSoundVolume,
                                    effectsAmbientSoundPitch);
                        }

                        angle += 0.33D;
                        if (angle >= Math.PI * 2) {
                            angle -= Math.PI * 2;
                        }

                        offsetY += effectsVerticalSpeed;
                        if (offsetY > effectsSpiralHeight) {
                            offsetY = 0D;
                        }
                    }
                }, effectsUpdateIntervalTicks, effectsUpdateIntervalTicks);

        particleTasks.put(graveId, particleTask);
    }

    private void ensureHologram(Grave grave) {
        if (!hologramEnabled || hologramLines.isEmpty()) {
            return;
        }

        UUID graveId = grave.getId();
        if (!hologramTasks.containsKey(graveId)) {
            createOrUpdateHologram(grave);
            return;
        }

        Location graveLocation = resolveLoadedLocation(grave);
        if (graveLocation == null || !plugin.isEnabled()) {
            return;
        }

        plugin.getSchedulerAdapter().runAtLocation(graveLocation, () -> syncHologram(graveId, true));
    }

    private void createOrUpdateHologram(Grave grave) {
        UUID graveId = grave.getId();
        hologramSpawnRetryAfterMillis.remove(graveId);
        cancelHologramTask(graveId);

        Location graveLocation = resolveLoadedLocation(grave);
        if (!hologramEnabled || hologramLines.isEmpty() || graveLocation == null) {
            removeHologramAtLocationOrNow(graveId, graveLocation);
            return;
        }

        if (!plugin.isEnabled()) {
            despawnHologramEntities(graveId);
            return;
        }

        AtomicBoolean forceRecreate = new AtomicBoolean(true);
        ScheduledTask task = plugin.getSchedulerAdapter().runAtLocationTimer(graveLocation, () -> {
            boolean recreate = forceRecreate.compareAndSet(true, false);
            if (recreate) {
                despawnHologramEntities(graveId);
            }
            syncHologram(graveId, recreate);
        }, 1L, hologramUpdateIntervalTicks);

        ScheduledTask previous = hologramTasks.put(graveId, task);
        if (previous != null) {
            previous.cancel();
        }
    }

    private void syncHologram(UUID graveId, boolean ignoreRetryBackoff) {
        Grave activeGrave = gravesById.get(graveId);
        if (activeGrave == null || !hologramEnabled || hologramLines.isEmpty()) {
            removeHologram(graveId);
            return;
        }

        Location liveLocation = resolveLoadedLocation(activeGrave);
        if (!isChunkEntitiesLoaded(liveLocation)) {
            despawnHologramEntities(graveId);
            return;
        }

        HologramInstance existing = hologramStates.get(graveId);
        if (isHologramValid(existing)) {
            existing.countdown().run();
            return;
        }

        long now = System.currentTimeMillis();
        Long retryAfter = hologramSpawnRetryAfterMillis.get(graveId);
        if (!ignoreRetryBackoff && retryAfter != null && now < retryAfter) {
            return;
        }

        despawnHologramEntities(graveId);
        spawnHologramEntities(activeGrave, liveLocation);
    }

    @SuppressWarnings("null")
    private void spawnHologramEntities(Grave grave, Location graveLocation) {
        UUID graveId = grave.getId();
        List<String> lines = this.hologramLines;
        if (lines.isEmpty()) {
            return;
        }

        Location hologramAnchor = graveLocation.getBlock().getLocation().add(0.5D, 0.0D, 0.5D);
        List<ArmorStand> stands = new ArrayList<>(lines.size());
        GraveHologramCountdown countdown = new GraveHologramCountdown(grave.getDespawnAtMillis());

        for (int lineIndex = 0; lineIndex < lines.size(); lineIndex++) {
            Location lineLocation = hologramAnchor.clone().add(
                    0.0D,
                    hologramBaseHeight + ((lines.size() - 1 - lineIndex) * hologramLineSpacing),
                    0.0D);

            ArmorStand stand = lineLocation.getWorld().spawn(lineLocation, ArmorStand.class, spawned -> {
                spawned.setInvisible(true);
                spawned.setInvulnerable(true);
                spawned.setMarker(true);
                spawned.setGravity(false);
                spawned.setSilent(true);
                spawned.setCollidable(false);
                spawned.setCanPickupItems(false);
                spawned.setCustomNameVisible(true);
                spawned.setPersistent(false);
            });

            if (!GraveHologramCountdown.isStandValid(stand)) {
                removeStands(stands);
                hologramSpawnRetryAfterMillis.put(graveId,
                        System.currentTimeMillis() + HOLOGRAM_SPAWN_RETRY_BACKOFF_MILLIS);
                return;
            }

            countdown.addLine(stand, resolveHologramTemplate(grave, graveLocation, lines.get(lineIndex)));
            stands.add(stand);
        }

        hologramSpawnRetryAfterMillis.remove(graveId);
        countdown.initialize();
        hologramStates.put(graveId, new HologramInstance(stands, countdown));
    }

    private boolean isHologramValid(HologramInstance instance) {
        if (instance == null || instance.stands().isEmpty() || instance.stands().size() != hologramLines.size()) {
            return false;
        }

        return !instance.countdown().hasInvalidStand();
    }

    private void removeHologram(UUID graveId) {
        hologramSpawnRetryAfterMillis.remove(graveId);
        cancelHologramTask(graveId);
        despawnHologramEntities(graveId);
    }

    private void removeHologramAtLocationOrNow(UUID graveId, Location location) {
        hologramSpawnRetryAfterMillis.remove(graveId);
        cancelHologramTask(graveId);
        if (location != null && plugin.isEnabled()) {
            plugin.getSchedulerAdapter().runAtLocation(location, () -> despawnHologramEntities(graveId));
            return;
        }
        despawnHologramEntities(graveId);
    }

    private void cancelHologramTask(UUID graveId) {
        ScheduledTask hologramTask = hologramTasks.remove(graveId);
        if (hologramTask != null) {
            hologramTask.cancel();
        }
    }

    private void despawnHologramEntities(UUID graveId) {
        HologramInstance instance = hologramStates.remove(graveId);
        if (instance == null) {
            return;
        }

        removeStands(instance.stands());
    }

    private void removeStands(List<ArmorStand> stands) {
        for (ArmorStand stand : stands) {
            try {
                if (GraveHologramCountdown.isStandValid(stand)) {
                    stand.remove();
                }
            } catch (Exception ignored) {
                // Entity removal may fail during shutdown or from wrong region thread in Folia
            }
        }
    }

    private World resolveLoadedWorld(Grave grave) {
        Location location = grave.getLocation();
        if (location.isWorldLoaded()) {
            return location.getWorld();
        }

        if (grave.getWorldId() != null) {
            World worldById = Bukkit.getWorld(grave.getWorldId());
            if (worldById != null) {
                return worldById;
            }
        }

        if (grave.getWorldName() != null) {
            return Bukkit.getWorld(grave.getWorldName());
        }

        return null;
    }

    private Location resolveLoadedLocation(Grave grave) {
        World world = resolveLoadedWorld(grave);
        if (world == null) {
            return null;
        }

        Location location = grave.getLocation();
        if (location.getWorld() == world) {
            return location;
        }

        return new Location(world, location.getX(), location.getY(), location.getZ(),
                location.getYaw(), location.getPitch());
    }

    private boolean isChunkEntitiesLoaded(Location location) {
        if (location == null || !location.isWorldLoaded()) {
            return false;
        }

        World world = location.getWorld();
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return false;
        }

        return world.getChunkAt(chunkX, chunkZ).isEntitiesLoaded();
    }

    private void removeEffects(UUID graveId) {
        ScheduledTask effectTask = particleTasks.remove(graveId);
        if (effectTask != null) {
            effectTask.cancel();
        }
    }

    private String resolveHologramTemplate(Grave grave, Location location, String template) {
        String killerName = grave.getKillerName() == null || grave.getKillerName().isBlank()
                ? plugin.getConfigManager().getMsgHologramUnknownKiller()
                : grave.getKillerName();
        return template
                .replace("{player}", grave.getOwnerName())
                .replace("{player_level}", String.valueOf(grave.getOwnerLevel()))
                .replace("{killer}", killerName)
                .replace("{x}", String.valueOf(location.getBlockX()))
                .replace("{y}", String.valueOf(location.getBlockY()))
                .replace("{z}", String.valueOf(location.getBlockZ()));
    }

    private void giveLocatorMap(Player player, Grave grave) {
        ItemStack locator = new ItemStack(Material.FILLED_MAP);
        ItemMeta meta = locator.getItemMeta();
        if (meta == null) {
            return;
        }

        Location loc = grave.getLocation();
        String worldName = grave.getDisplayWorldName();

        meta.displayName(MessageUtils.getColoredItemComponent(plugin.getConfigManager().getMsgLocatorItemName()));

        String worldLine = plugin.getConfigManager().getMsgLocatorItemWorld()
                .replace("{world}", worldName);
        String coordinatesLine = plugin.getConfigManager().getMsgLocatorItemCoordinates()
                .replace("{x}", String.valueOf(loc.getBlockX()))
                .replace("{y}", String.valueOf(loc.getBlockY()))
                .replace("{z}", String.valueOf(loc.getBlockZ()));

        meta.lore(List.of(
                MessageUtils.getColoredItemComponent(worldLine),
                MessageUtils.getColoredItemComponent(coordinatesLine),
                MessageUtils.getColoredItemComponent(plugin.getConfigManager().getMsgLocatorItemAction())));

        meta.getPersistentDataContainer().set(keys.graveIdKey(), PersistentDataType.STRING, grave.getId().toString());
        locator.setItemMeta(meta);

        Map<Integer, ItemStack> overflow = player.getInventory().addItem(locator);
        overflow.values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
    }

    private Location findValidGraveLocation(Location deathLocation) {
        List<Location> candidates = List.of(
                deathLocation,
                deathLocation.clone().add(0, 1, 0),
                deathLocation.clone().add(0, -1, 0));

        for (Location candidate : candidates) {
            if (isValidGravePlacement(candidate)) {
                return candidate;
            }
        }

        for (int radius = 1; radius <= graveSearchMaxRadius; radius++) {
            for (int x = -radius; x <= radius; x++) {
                for (int y = -1; y <= 1; y++) {
                    for (int z = -radius; z <= radius; z++) {
                        if (Math.max(Math.abs(x), Math.abs(z)) != radius) {
                            continue;
                        }

                        Location around = deathLocation.clone().add(x, y, z);
                        if (isValidGravePlacement(around)) {
                            return around;
                        }
                    }
                }
            }
        }

        return null;
    }

    private boolean isValidGravePlacement(Location location) {
        if (location == null || location.getWorld() == null) {
            return false;
        }
        Block block = location.getBlock();
        if (!isMarkerReplaceable(block.getType())) {
            return false;
        }

        return !hasVerticalGraveConflict(location);
    }

    private boolean isMarkerReplaceable(Material material) {
        return GravePlacementPolicy.isMarkerReplaceable(material);
    }

    private boolean hasVerticalGraveConflict(Location location) {
        if (gravesByBlock.isEmpty()) {
            return false;
        }
        UUID worldId = location.getWorld().getUID();
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        for (int offsetY = -1; offsetY <= 1; offsetY++) {
            if (gravesByBlock.containsKey(new GraveBlockKey(worldId, x, y + offsetY, z))) {
                return true;
            }
        }

        return false;
    }

    @SuppressWarnings("deprecation")
    private boolean placeMarkerBlock(Player player, Block block) {
        block.setType(graveMarkerMaterial, false);

        if (graveMarkerType == GraveMarkerType.HEAD && block.getState() instanceof Skull skull) {
            skull.setOwningPlayer(player);
            skull.update(true, false);
        }

        return block.getType() == graveMarkerMaterial;
    }

    @SuppressWarnings("deprecation")
    private void placeRestoredMarkerBlock(Grave grave, Block block) {
        Material targetMaterial = grave.getMarkerType().getMaterial();
        block.setType(targetMaterial, false);

        if (grave.getMarkerType() == GraveMarkerType.HEAD && block.getState() instanceof Skull skull) {
            try {
                PlayerProfile profile = (grave.getOwnerName() != null && !grave.getOwnerName().isBlank())
                        ? Bukkit.createProfile(grave.getOwner(), grave.getOwnerName())
                        : Bukkit.createProfile(grave.getOwner());
                skull.setPlayerProfile(profile);
                skull.update(true, false);
            } catch (Exception ex) {
                plugin.getLogger().fine("Could not restore skull profile for grave " + grave.getId()
                        + ": " + ex.getMessage());
            }
        }
    }

    private void scheduleEnsureMarkerBlock(Grave grave) {
        Location liveLocation = resolveLoadedLocation(grave);
        if (liveLocation == null || !plugin.isEnabled()) {
            return;
        }

        UUID graveId = grave.getId();
        plugin.getSchedulerAdapter().runAtLocation(liveLocation, () -> ensureMarkerBlock(graveId));
    }

    private void ensureMarkerBlock(UUID graveId) {
        Grave grave = gravesById.get(graveId);
        if (grave == null || claimingGraves.contains(graveId)) {
            return;
        }

        Location liveLocation = resolveLoadedLocation(grave);
        if (liveLocation == null || liveLocation.getWorld() == null) {
            return;
        }

        World world = liveLocation.getWorld();
        if (!world.isChunkLoaded(grave.getBlockX() >> 4, grave.getBlockZ() >> 4)) {
            return;
        }

        Block block = world.getBlockAt(grave.getBlockX(), grave.getBlockY(), grave.getBlockZ());
        if (isExpectedMarkerBlock(block, grave.getMarkerType())) {
            return;
        }

        if (!isMarkerReplaceable(block.getType())) {
            return;
        }

        placeRestoredMarkerBlock(grave, block);
    }

    private void persistNewGrave(Grave grave) {
        if (storage == null) {
            return;
        }

        byte[] itemsBlob = GraveItemSerializer.serialize(grave.copyItems());
        lastPersistedItemBlobs.put(grave.getId(), itemsBlob);
        storage.saveGraveAsync(toStoredGraveRecord(grave, itemsBlob));
    }

    private void persistUpdatedGraveItems(Grave grave) {
        if (storage == null) {
            return;
        }

        byte[] itemsBlob = GraveItemSerializer.serialize(grave.copyItems());
        byte[] previous = lastPersistedItemBlobs.get(grave.getId());
        if (previous != null && Arrays.equals(previous, itemsBlob)) {
            return;
        }

        lastPersistedItemBlobs.put(grave.getId(), itemsBlob);
        storage.updateGraveItemsAsync(grave.getId(), itemsBlob);
    }

    private StoredGraveRecord toStoredGraveRecord(Grave grave, byte[] itemsBlob) {
        return new StoredGraveRecord(
                grave.getId(),
                grave.getOwner(),
                grave.getOwnerName(),
                grave.getOwnerLevel(),
                grave.getKillerName(),
                grave.getWorldId(),
                grave.getWorldName() != null ? grave.getWorldName() : grave.getDisplayWorldName(),
                grave.getBlockX(),
                grave.getBlockY(),
                grave.getBlockZ(),
                itemsBlob,
                grave.getExp(),
                grave.getCreatedAtMillis(),
                grave.getDespawnAtMillis(),
                grave.getMarkerType(),
                grave.isPublicAccess());
    }

    private PendingBlockCleanup toPendingBlockCleanup(Grave grave) {
        return new PendingBlockCleanup(
                grave.getId(),
                grave.getWorldId(),
                grave.getWorldName() != null ? grave.getWorldName() : grave.getDisplayWorldName(),
                grave.getBlockX(),
                grave.getBlockY(),
                grave.getBlockZ(),
                grave.getMarkerType());
    }

    private void registerPendingBlockCleanup(PendingBlockCleanup cleanup) {
        pendingBlockCleanups.put(cleanup.graveId(), cleanup);
        UUID worldUuid = cleanup.worldUuid();
        if (worldUuid == null && cleanup.worldName() != null && !cleanup.worldName().isBlank()) {
            World world = Bukkit.getWorld(cleanup.worldName());
            if (world != null) {
                worldUuid = world.getUID();
            }
        }
        if (worldUuid != null) {
            pendingCleanupsByChunk.index(cleanup.graveId(), worldUuid, cleanup.blockX(), cleanup.blockZ());
        }
    }

    private void processPendingCleanupsForLoadedChunks() {
        if (pendingBlockCleanups.isEmpty()) {
            return;
        }

        for (PendingBlockCleanup cleanup : new ArrayList<>(pendingBlockCleanups.values())) {
            World world = resolveWorld(cleanup.worldUuid(), cleanup.worldName());
            if (world != null && world.isChunkLoaded(cleanup.blockX() >> 4, cleanup.blockZ() >> 4)) {
                schedulePendingBlockCleanup(world, cleanup);
            }
        }
    }

    private void processPendingCleanupsInWorld(World world) {
        if (pendingBlockCleanups.isEmpty()) {
            return;
        }

        Set<UUID> cleanupIds = pendingCleanupsByChunk.getGravesInWorld(world.getUID());
        for (UUID cleanupId : cleanupIds) {
            PendingBlockCleanup cleanup = pendingBlockCleanups.get(cleanupId);
            if (cleanup != null && world.isChunkLoaded(cleanup.blockX() >> 4, cleanup.blockZ() >> 4)) {
                schedulePendingBlockCleanup(world, cleanup);
            }
        }
    }

    private void processPendingCleanupsInChunk(Chunk chunk) {
        if (pendingBlockCleanups.isEmpty()) {
            return;
        }

        Set<UUID> cleanupIds = pendingCleanupsByChunk.getGravesInChunk(
                chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        if (cleanupIds.isEmpty()) {
            return;
        }

        for (UUID cleanupId : cleanupIds) {
            PendingBlockCleanup cleanup = pendingBlockCleanups.get(cleanupId);
            if (cleanup != null) {
                schedulePendingBlockCleanup(chunk.getWorld(), cleanup);
            }
        }
    }

    private void schedulePendingBlockCleanup(World world, PendingBlockCleanup cleanup) {
        if (!plugin.isEnabled()) {
            return;
        }

        Location location = new Location(world, cleanup.blockX(), cleanup.blockY(), cleanup.blockZ());
        plugin.getSchedulerAdapter().runAtLocation(location,
                () -> executePendingBlockCleanup(world, cleanup.graveId()));
    }

    private void executePendingBlockCleanup(World world, UUID graveId) {
        PendingBlockCleanup cleanup = pendingBlockCleanups.remove(graveId);
        if (cleanup == null) {
            return;
        }
        pendingCleanupsByChunk.remove(graveId);

        if (!world.isChunkLoaded(cleanup.blockX() >> 4, cleanup.blockZ() >> 4)) {
            registerPendingBlockCleanup(cleanup);
            return;
        }

        GraveBlockKey key = new GraveBlockKey(world.getUID(), cleanup.blockX(), cleanup.blockY(), cleanup.blockZ());
        if (!gravesByBlock.containsKey(key)) {
            Location location = new Location(world, cleanup.blockX(), cleanup.blockY(), cleanup.blockZ());
            removeMarkerBlockNow(location, cleanup.markerType(), true);
        }

        if (storage != null) {
            storage.deletePendingBlockCleanupAsync(graveId);
        }
    }

    private void reindexNullWorldEntries(World world) {
        for (Grave grave : gravesById.values()) {
            if (grave.getWorldId() == null
                    && grave.getWorldName() != null
                    && grave.getWorldName().equalsIgnoreCase(world.getName())) {
                GraveBlockKey key = new GraveBlockKey(
                        world.getUID(), grave.getBlockX(), grave.getBlockY(), grave.getBlockZ());
                gravesByBlock.put(key, grave);
                gravesByChunk.index(grave.getId(), world.getUID(), grave.getBlockX(), grave.getBlockZ());
            }
        }

        for (PendingBlockCleanup cleanup : pendingBlockCleanups.values()) {
            if (cleanup.worldUuid() == null
                    && cleanup.worldName() != null
                    && cleanup.worldName().equalsIgnoreCase(world.getName())) {
                pendingCleanupsByChunk.index(
                        cleanup.graveId(), world.getUID(), cleanup.blockX(), cleanup.blockZ());
            }
        }
    }

    private World resolveWorld(UUID worldUuid, String worldName) {
        if (worldUuid != null) {
            World byId = Bukkit.getWorld(worldUuid);
            if (byId != null) {
                return byId;
            }
        }
        if (worldName != null && !worldName.isBlank()) {
            return Bukkit.getWorld(worldName);
        }
        return null;
    }

    public Material getGraveMarkerMaterial() {
        return graveMarkerMaterial;
    }

    public boolean isWorldBlacklisted(Location location) {
        if (location == null || location.getWorld() == null || blacklistedWorlds.isEmpty()) {
            return false;
        }

        return blacklistedWorlds.contains(location.getWorld().getName().toLowerCase(Locale.ROOT));
    }

    private Particle resolveParticle(String configuredParticle, Particle fallback) {
        Particle resolved = ParticleNameResolver.resolve(configuredParticle, fallback);
        if (!ParticleNameResolver.isKnown(configuredParticle)
                && configuredParticle != null
                && !configuredParticle.isBlank()) {
            plugin.getLogger().warning("Invalid particle for grave.effects: " + configuredParticle
                    + ". Falling back to " + fallback + '.');
        }

        return resolved;
    }

    private Sound resolveSound(String configuredSound, Sound fallback, String configPath) {
        if (configuredSound == null || configuredSound.isBlank()) {
            return fallback;
        }

        String trimmedSound = configuredSound.trim();

        NamespacedKey key = NamespacedKey.fromString(trimmedSound.toLowerCase(Locale.ROOT));
        if (key != null) {
            Sound resolved = Registry.SOUNDS.get(key);
            if (resolved != null) {
                return resolved;
            }
        }

        String canonicalInput = trimmedSound.toLowerCase(Locale.ROOT).replace("_", "").replace(".", "");
        for (Sound sound : Registry.SOUNDS) {
            NamespacedKey soundKey = Registry.SOUNDS.getKey(sound);
            if (soundKey == null) {
                continue;
            }
            String soundKeyStr = soundKey.getKey().toLowerCase(Locale.ROOT).replace("_", "").replace(".", "");
            if (soundKeyStr.equals(canonicalInput)) {
                return sound;
            }
        }

        plugin.getLogger().warning("Unknown sound for " + configPath + ": " + configuredSound
                + ". Falling back to " + fallback + '.');
        return fallback;
    }

    private void indexGraveBlocks(Grave grave) {
        GraveBlockKey key = toBlockKey(grave);
        if (key == null) {
            return;
        }
        gravesByBlock.put(key, grave);
        gravesByChunk.index(grave.getId(), key.worldId(), key.x(), key.z());
    }

    private void deindexGraveBlocks(Grave grave) {
        GraveBlockKey key = toBlockKey(grave);
        if (key == null || !gravesByBlock.remove(key, grave)) {
            gravesByBlock.values().removeIf(existing -> existing.getId().equals(grave.getId()));
        }
        gravesByChunk.remove(grave.getId());
    }

    private GraveBlockKey toBlockKey(Grave grave) {
        UUID worldId = grave.getWorldId();
        if (worldId == null) {
            World resolvedWorld = resolveLoadedWorld(grave);
            if (resolvedWorld != null) {
                worldId = resolvedWorld.getUID();
            }
        }
        if (worldId == null) {
            return null;
        }
        return new GraveBlockKey(
                worldId,
                grave.getBlockX(),
                grave.getBlockY(),
                grave.getBlockZ());
    }

    private GraveBlockKey toBlockKey(Location location) {
        return new GraveBlockKey(
                location.getWorld().getUID(),
                location.getBlockX(),
                location.getBlockY(),
                location.getBlockZ());
    }

    private record GraveBlockKey(UUID worldId, int x, int y, int z) {
    }

    private record HologramInstance(List<ArmorStand> stands, GraveHologramCountdown countdown) {
    }

    private record PendingGraveTeleport(UUID graveId, ScheduledTask task) {
    }

    private boolean tryAutoEquip(Player player, ItemStack item) {
        EntityEquipment equipment = player.getEquipment();
        if (equipment == null || item == null) {
            return false;
        }

        EquipmentSlot slot = item.getType().getEquipmentSlot();
        if (slot == null) {
            return false;
        }

        if (slot == EquipmentSlot.HAND || slot == EquipmentSlot.BODY) {
            return false;
        }

        ItemStack equippedItem = equipment.getItem(slot);
        if (equippedItem != null && equippedItem.getType() != Material.AIR) {
            return false;
        }

        if (item.getAmount() > 1) {
            return false;
        }

        switch (slot) {
            case HEAD -> equipment.setHelmet(item.clone());
            case CHEST -> equipment.setChestplate(item.clone());
            case LEGS -> equipment.setLeggings(item.clone());
            case FEET -> equipment.setBoots(item.clone());
            case OFF_HAND -> equipment.setItemInOffHand(item.clone());
            default -> {
                return false;
            }
        }

        return true;
    }
}
