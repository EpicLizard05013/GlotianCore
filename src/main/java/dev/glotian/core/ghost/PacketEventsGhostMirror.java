package dev.glotian.core.ghost;

import com.destroystokyo.paper.profile.ProfileProperty;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.pose.EntityPose;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityHeadLook;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

public final class PacketEventsGhostMirror implements Listener {

    public record GhostPlayerState(
            String type, // "PLAYER_STATE", "PLAYER_REMOVE", "PLAYER_SWING", "PROJ_STATE", "PROJ_REMOVE"
            String sourceShard,
            String uuid,
            String username,
            String textureValue,
            String textureSignature,
            String worldName,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            float headYaw,
            boolean sneaking,
            boolean sprinting,
            boolean swimming,
            boolean gliding,
            String equipmentBase64,
            String entityKind,
            long timestampMs
    ) {
    }

    public record NearGhostInfo(String username, String shardId, double distance) {
    }

    private static final class RemoteGhost {
        final UUID uuid;
        final int syntheticEntityId;
        volatile GhostPlayerState state;
        volatile long lastUpdateMs;
        final Set<UUID> spawnedForViewers = ConcurrentHashMap.newKeySet();

        RemoteGhost(UUID uuid, int syntheticEntityId, GhostPlayerState state) {
            this.uuid = uuid;
            this.syntheticEntityId = syntheticEntityId;
            this.state = state;
            this.lastUpdateMs = System.currentTimeMillis();
        }
    }

    private final GlotianCorePlugin plugin;
    private final AtomicInteger entityIdCounter = new AtomicInteger(1_900_000_000);
    private final ConcurrentHashMap<UUID, RemoteGhost> remoteGhosts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, GhostPlayerState> localSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, GhostPlayerState> localProjectileSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> localPlayerPollTasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Boolean> activeInSeamZone = new ConcurrentHashMap<>();

    private double ghostRange;
    private ScheduledTask broadcastTask;
    private ScheduledTask cleanupTask;

    public PacketEventsGhostMirror(GlotianCorePlugin plugin) {
        this.plugin = plugin;
        this.ghostRange = plugin.getConfig().getDouble("seam.ghost-mirror-range-blocks", 128.0);
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);

        for (Player online : Bukkit.getOnlinePlayers()) {
            attachPlayerSampler(online);
        }

        // 20 Hz async Pub/Sub broadcast loop (50ms)
        this.broadcastTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> broadcast20HzSnapshots(),
                50L,
                50L,
                TimeUnit.MILLISECONDS
        );

        // Stale ghost cleanup every 250ms
        this.cleanupTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> expireStaleGhosts(),
                250L,
                250L,
                TimeUnit.MILLISECONDS
        );
    }

    public void shutdown() {
        if (broadcastTask != null) broadcastTask.cancel();
        if (cleanupTask != null) cleanupTask.cancel();

        for (ScheduledTask t : localPlayerPollTasks.values()) {
            t.cancel();
        }
        localPlayerPollTasks.clear();

        for (RemoteGhost ghost : remoteGhosts.values()) {
            destroyGhostForAllViewers(ghost);
        }
        remoteGhosts.clear();
        localSnapshots.clear();
        localProjectileSnapshots.clear();
        activeInSeamZone.clear();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        attachPlayerSampler(event.getPlayer());
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        ScheduledTask task = localPlayerPollTasks.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        localSnapshots.remove(uuid);
        if (Boolean.TRUE.equals(activeInSeamZone.remove(uuid))) {
            publishRemovePacket("PLAYER_REMOVE", uuid);
        }
        for (RemoteGhost ghost : remoteGhosts.values()) {
            ghost.spawnedForViewers.remove(uuid);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerArmSwing(PlayerAnimationEvent event) {
        if (event.getAnimationType() != PlayerAnimationType.ARM_SWING) {
            return;
        }
        Player player = event.getPlayer();
        if (!Boolean.TRUE.equals(activeInSeamZone.get(player.getUniqueId()))) {
            return;
        }
        GhostPlayerState swing = new GhostPlayerState(
                "PLAYER_SWING",
                plugin.getShardId(),
                player.getUniqueId().toString(),
                player.getName(),
                null, null,
                player.getWorld().getName(),
                0, 0, 0, 0, 0, 0,
                false, false, false, false,
                null, null,
                System.currentTimeMillis()
        );
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(swing));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onProjectileLaunch(ProjectileLaunchEvent event) {
        Projectile proj = event.getEntity();
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(proj.getLocation());
        if (!probe.nearSeam() || probe.distanceToSeam() > ghostRange) {
            return;
        }

        UUID projUuid = proj.getUniqueId();
        proj.getScheduler().runAtFixedRate(plugin, task -> {
            if (!proj.isValid() || proj.isDead() || proj.isOnGround()) {
                localProjectileSnapshots.remove(projUuid);
                publishRemovePacket("PROJ_REMOVE", projUuid);
                task.cancel();
                return;
            }
            Location loc = proj.getLocation();
            GridManager.SeamProbe p = plugin.getGridManager().probeNearestSeam(loc);
            if (!p.nearSeam() || p.distanceToSeam() > ghostRange) {
                localProjectileSnapshots.remove(projUuid);
                publishRemovePacket("PROJ_REMOVE", projUuid);
                task.cancel();
                return;
            }

            localProjectileSnapshots.put(projUuid, new GhostPlayerState(
                    "PROJ_STATE",
                    plugin.getShardId(),
                    projUuid.toString(),
                    "",
                    null, null,
                    loc.getWorld().getName(),
                    loc.getX(), loc.getY(), loc.getZ(),
                    loc.getYaw(), loc.getPitch(), loc.getYaw(),
                    false, false, false, false,
                    null,
                    proj.getType().name(),
                    System.currentTimeMillis()
            ));
        }, () -> {
            localProjectileSnapshots.remove(projUuid);
            publishRemovePacket("PROJ_REMOVE", projUuid);
        }, 1L, 1L);
    }

    private void attachPlayerSampler(Player player) {
        UUID uuid = player.getUniqueId();
        ScheduledTask existing = localPlayerPollTasks.remove(uuid);
        if (existing != null) {
            existing.cancel();
        }

        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, scheduled -> {
            if (!player.isOnline()) {
                return;
            }

            Location loc = player.getLocation();
            GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(loc);

            if (!probe.nearSeam() || probe.distanceToSeam() > ghostRange) {
                localSnapshots.remove(uuid);
                if (Boolean.TRUE.equals(activeInSeamZone.put(uuid, false))) {
                    publishRemovePacket("PLAYER_REMOVE", uuid);
                }
                return;
            }

            activeInSeamZone.put(uuid, true);

            String texVal = null;
            String texSig = null;
            for (ProfileProperty prop : player.getPlayerProfile().getProperties()) {
                if ("textures".equals(prop.getName())) {
                    texVal = prop.getValue();
                    texSig = prop.getSignature();
                    break;
                }
            }

            PlayerInventory inv = player.getInventory();
            ItemStack[] equipArr = new ItemStack[]{
                    inv.getItemInMainHand(),
                    inv.getItemInOffHand(),
                    inv.getHelmet(),
                    inv.getChestplate(),
                    inv.getLeggings(),
                    inv.getBoots()
            };
            String equipBase64 = Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(equipArr));

            localSnapshots.put(uuid, new GhostPlayerState(
                    "PLAYER_STATE",
                    plugin.getShardId(),
                    uuid.toString(),
                    player.getName(),
                    texVal,
                    texSig,
                    loc.getWorld().getName(),
                    loc.getX(),
                    loc.getY(),
                    loc.getZ(),
                    loc.getYaw(),
                    loc.getPitch(),
                    loc.getYaw(),
                    player.isSneaking(),
                    player.isSprinting(),
                    player.isSwimming(),
                    player.isGliding(),
                    equipBase64,
                    "PLAYER",
                    System.currentTimeMillis()
            ));
        }, null, 1L, 1L);

        if (task != null) {
            localPlayerPollTasks.put(uuid, task);
        }
    }

    private void broadcast20HzSnapshots() {
        for (GhostPlayerState state : localSnapshots.values()) {
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(state));
        }
        for (GhostPlayerState proj : localProjectileSnapshots.values()) {
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(proj));
        }
    }

    private void publishRemovePacket(String type, UUID uuid) {
        GhostPlayerState remove = new GhostPlayerState(
                type,
                plugin.getShardId(),
                uuid.toString(),
                "",
                null, null,
                "",
                0, 0, 0, 0, 0, 0,
                false, false, false, false,
                null, null,
                System.currentTimeMillis()
        );
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(remove));
    }

    public void handleIncomingGhostPacket(String json) {
        final GhostPlayerState incoming;
        try {
            incoming = plugin.getGson().fromJson(json, GhostPlayerState.class);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Invalid ghost packet JSON", ex);
            return;
        }

        if (incoming == null || plugin.getShardId().equals(incoming.sourceShard())) {
            return;
        }

        UUID entityUuid;
        try {
            entityUuid = UUID.fromString(incoming.uuid());
        } catch (Exception ex) {
            return;
        }

        switch (incoming.type()) {
            case "PLAYER_REMOVE", "PROJ_REMOVE" -> {
                RemoteGhost removed = remoteGhosts.remove(entityUuid);
                if (removed != null) {
                    destroyGhostForAllViewers(removed);
                }
            }
            case "PLAYER_SWING" -> {
                RemoteGhost ghost = remoteGhosts.get(entityUuid);
                if (ghost != null) {
                    WrapperPlayServerEntityAnimation swingPacket = new WrapperPlayServerEntityAnimation(
                            ghost.syntheticEntityId,
                            WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM
                    );
                    sendToGhostViewers(ghost, swingPacket);
                }
            }
            case "PLAYER_STATE", "PROJ_STATE" -> {
                RemoteGhost ghost = remoteGhosts.compute(entityUuid, (k, existing) -> {
                    if (existing == null) {
                        return new RemoteGhost(entityUuid, entityIdCounter.incrementAndGet(), incoming);
                    }
                    existing.state = incoming;
                    existing.lastUpdateMs = System.currentTimeMillis();
                    return existing;
                });
                syncGhostToEligibleViewers(ghost, incoming);
            }
            default -> {
            }
        }
    }

    private void syncGhostToEligibleViewers(RemoteGhost ghost, GhostPlayerState s) {
        World targetWorld = Bukkit.getWorld(s.worldName());
        if (targetWorld == null) {
            return;
        }

        // If the real player is already local on this shard, destroy any ghost copy immediately
        if ("PLAYER_STATE".equals(s.type()) && Bukkit.getPlayer(ghost.uuid) != null) {
            remoteGhosts.remove(ghost.uuid);
            destroyGhostForAllViewers(ghost);
            return;
        }

        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (viewer.getUniqueId().equals(ghost.uuid)) {
                continue;
            }
            viewer.getScheduler().run(plugin, task -> {
                if (!viewer.isOnline()) {
                    ghost.spawnedForViewers.remove(viewer.getUniqueId());
                    return;
                }
                Location vLoc = viewer.getLocation();
                boolean sameWorld = vLoc.getWorld() != null && vLoc.getWorld().getName().equals(s.worldName());
                double distSq = sameWorld ? distanceSquared(vLoc, s.x(), s.y(), s.z()) : Double.MAX_VALUE;

                if (sameWorld && distSq <= (ghostRange * ghostRange)) {
                    boolean newlySpawned = ghost.spawnedForViewers.add(viewer.getUniqueId());
                    if (newlySpawned) {
                        sendSpawnPackets(viewer, ghost, s);
                    } else {
                        sendUpdatePackets(viewer, ghost, s);
                    }
                } else if (ghost.spawnedForViewers.remove(viewer.getUniqueId())) {
                    sendDestroyPackets(viewer, ghost, "PLAYER_STATE".equals(s.type()));
                }
            }, null);
        }
    }

    private void sendSpawnPackets(Player viewer, RemoteGhost ghost, GhostPlayerState s) {
        var pm = PacketEvents.getAPI().getPlayerManager();
        boolean isPlayer = "PLAYER_STATE".equals(s.type());

        if (isPlayer) {
            List<TextureProperty> props = new ArrayList<>();
            if (s.textureValue() != null && !s.textureValue().isEmpty()) {
                props.add(new TextureProperty("textures", s.textureValue(), s.textureSignature()));
            }
            UserProfile profile = new UserProfile(ghost.uuid, s.username(), props);
            WrapperPlayServerPlayerInfoUpdate.PlayerInfo info =
                    new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                            profile,
                            false,
                            0,
                            GameMode.SURVIVAL,
                            null,
                            null
                    );
            WrapperPlayServerPlayerInfoUpdate infoPacket = new WrapperPlayServerPlayerInfoUpdate(
                    EnumSet.of(WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
                            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED),
                    info
            );
            pm.sendPacket(viewer, infoPacket);
        }

        EntityType entityType = isPlayer ? EntityTypes.PLAYER : resolveProjectileEntityType(s.entityKind());
        WrapperPlayServerSpawnEntity spawnPacket = new WrapperPlayServerSpawnEntity(
                ghost.syntheticEntityId,
                Optional.of(ghost.uuid),
                entityType,
                new Vector3d(s.x(), s.y(), s.z()),
                s.pitch(),
                s.yaw(),
                s.headYaw(),
                0,
                Optional.empty()
        );
        pm.sendPacket(viewer, spawnPacket);

        if (isPlayer) {
            sendMetadataAndEquipment(viewer, ghost, s);
            pm.sendPacket(viewer, new WrapperPlayServerEntityHeadLook(ghost.syntheticEntityId, s.headYaw()));
        }
    }

    private void sendUpdatePackets(Player viewer, RemoteGhost ghost, GhostPlayerState s) {
        var pm = PacketEvents.getAPI().getPlayerManager();
        com.github.retrooper.packetevents.protocol.world.Location peLoc =
                new com.github.retrooper.packetevents.protocol.world.Location(
                        s.x(), s.y(), s.z(), s.yaw(), s.pitch()
                );

        pm.sendPacket(viewer, new WrapperPlayServerEntityTeleport(ghost.syntheticEntityId, peLoc, true));
        if ("PLAYER_STATE".equals(s.type())) {
            pm.sendPacket(viewer, new WrapperPlayServerEntityHeadLook(ghost.syntheticEntityId, s.headYaw()));
            sendMetadataAndEquipment(viewer, ghost, s);
        }
    }

    private void sendMetadataAndEquipment(Player viewer, RemoteGhost ghost, GhostPlayerState s) {
        var pm = PacketEvents.getAPI().getPlayerManager();

        byte flags = 0;
        if (s.sneaking()) flags |= 0x02;
        if (s.sprinting()) flags |= 0x08;
        if (s.swimming()) flags |= 0x10;
        if (s.gliding()) flags |= (byte) 0x80;

        EntityPose pose = EntityPose.STANDING;
        if (s.gliding()) pose = EntityPose.FALL_FLYING;
        else if (s.swimming()) pose = EntityPose.SWIMMING;
        else if (s.sneaking()) pose = EntityPose.CROUCHING;

        // PacketEvents 2.7.0 EntityData is non-generic: (int index, EntityDataType<?> type, Object value)
        List<EntityData> metadata = List.of(
                new EntityData(0, EntityDataTypes.BYTE, flags),
                new EntityData(6, EntityDataTypes.ENTITY_POSE, pose),
                new EntityData(17, EntityDataTypes.BYTE, (byte) 0x7F)
        );
        pm.sendPacket(viewer, new WrapperPlayServerEntityMetadata(ghost.syntheticEntityId, metadata));

        if (s.equipmentBase64() != null && !s.equipmentBase64().isEmpty()) {
            try {
                byte[] raw = Base64.getDecoder().decode(s.equipmentBase64());
                ItemStack[] items = ItemStack.deserializeItemsFromBytes(raw);
                List<Equipment> equipment = List.of(
                        new Equipment(EquipmentSlot.MAIN_HAND, toPeItem(items, 0)),
                        new Equipment(EquipmentSlot.OFF_HAND, toPeItem(items, 1)),
                        new Equipment(EquipmentSlot.HELMET, toPeItem(items, 2)),
                        new Equipment(EquipmentSlot.CHEST_PLATE, toPeItem(items, 3)),
                        new Equipment(EquipmentSlot.LEGGINGS, toPeItem(items, 4)),
                        new Equipment(EquipmentSlot.BOOTS, toPeItem(items, 5))
                );
                pm.sendPacket(viewer, new WrapperPlayServerEntityEquipment(ghost.syntheticEntityId, equipment));
            } catch (Exception ignored) {
            }
        }
    }

    private com.github.retrooper.packetevents.protocol.item.ItemStack toPeItem(ItemStack[] arr, int idx) {
        ItemStack bukkit = (idx < arr.length && arr[idx] != null) ? arr[idx] : new ItemStack(Material.AIR);
        return SpigotConversionUtil.fromBukkitItemStack(bukkit);
    }

    private void sendToGhostViewers(RemoteGhost ghost, Object packet) {
        var pm = PacketEvents.getAPI().getPlayerManager();
        for (UUID viewerId : ghost.spawnedForViewers) {
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && viewer.isOnline()) {
                pm.sendPacket(viewer, (com.github.retrooper.packetevents.wrapper.PacketWrapper<?>) packet);
            }
        }
    }

    private void sendDestroyPackets(Player viewer, RemoteGhost ghost, boolean removePlayerInfo) {
        var pm = PacketEvents.getAPI().getPlayerManager();
        pm.sendPacket(viewer, new WrapperPlayServerDestroyEntities(ghost.syntheticEntityId));
        if (removePlayerInfo) {
            pm.sendPacket(viewer, new WrapperPlayServerPlayerInfoRemove(List.of(ghost.uuid)));
        }
    }

    private void destroyGhostForAllViewers(RemoteGhost ghost) {
        boolean isPlayer = ghost.state != null && "PLAYER_STATE".equals(ghost.state.type());
        for (UUID viewerId : ghost.spawnedForViewers) {
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && viewer.isOnline()) {
                viewer.getScheduler().run(plugin, task -> {
                    if (viewer.isOnline()) {
                        sendDestroyPackets(viewer, ghost, isPlayer);
                    }
                }, null);
            }
        }
        ghost.spawnedForViewers.clear();
    }

    private void expireStaleGhosts() {
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, RemoteGhost> entry : remoteGhosts.entrySet()) {
            RemoteGhost ghost = entry.getValue();
            if ((now - ghost.lastUpdateMs) > 1200L) {
                if (remoteGhosts.remove(entry.getKey(), ghost)) {
                    destroyGhostForAllViewers(ghost);
                }
            }
        }
    }

    private EntityType resolveProjectileEntityType(String kind) {
        if (kind == null) return EntityTypes.ARROW;
        return switch (kind) {
            case "SPECTRAL_ARROW" -> EntityTypes.SPECTRAL_ARROW;
            case "ENDER_PEARL" -> EntityTypes.ENDER_PEARL;
            case "SNOWBALL" -> EntityTypes.SNOWBALL;
            case "EGG" -> EntityTypes.EGG;
            case "TRIDENT" -> EntityTypes.TRIDENT;
            case "WIND_CHARGE" -> EntityTypes.WIND_CHARGE;
            case "FIREBALL" -> EntityTypes.FIREBALL;
            case "SMALL_FIREBALL" -> EntityTypes.SMALL_FIREBALL;
            case "SPLASH_POTION", "LINGERING_POTION" -> EntityTypes.POTION;
            default -> EntityTypes.ARROW;
        };
    }

    private double distanceSquared(Location a, double bx, double by, double bz) {
        double dx = a.getX() - bx;
        double dy = a.getY() - by;
        double dz = a.getZ() - bz;
        return (dx * dx) + (dy * dy) + (dz * dz);
    }

    public int getActiveGhostCountForViewer(UUID viewerUuid) {
        int count = 0;
        for (RemoteGhost ghost : remoteGhosts.values()) {
            if (ghost.spawnedForViewers.contains(viewerUuid)) {
                count++;
            }
        }
        return count;
    }

    public List<NearGhostInfo> getGhostPlayersNear(Location viewerLoc, double radius) {
        if (viewerLoc == null || viewerLoc.getWorld() == null) {
            return List.of();
        }
        double maxSq = radius * radius;
        String worldName = viewerLoc.getWorld().getName();
        List<NearGhostInfo> results = new ArrayList<>();

        for (RemoteGhost ghost : remoteGhosts.values()) {
            GhostPlayerState s = ghost.state;
            if (s == null || !"PLAYER_STATE".equals(s.type()) || !worldName.equals(s.worldName())) {
                continue;
            }
            double distSq = distanceSquared(viewerLoc, s.x(), s.y(), s.z());
            if (distSq <= maxSq) {
                results.add(new NearGhostInfo(s.username(), s.sourceShard(), Math.sqrt(distSq)));
            }
        }
        return results;
    }
}
