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
import java.util.Arrays;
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

public final class PacketEventsGhostMirror implements Listener {

    private static final int PROTOCOL_AVATAR_METADATA_CHANGE = 773; // MC 1.21.9+ (1.21.11 - 26.5+)

    public record GhostPacket(
            String action,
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
            byte metaFlags,
            int poseOrdinal,
            String equipmentBase64,
            String entityKind,
            long timestampMs
    ) {
    }

    private static final class LocalPlayerCache {
        double lastX, lastY, lastZ;
        float lastYaw, lastPitch, lastHeadYaw;
        byte lastFlags;
        int lastPoseOrdinal;
        int lastEquipHash;
    }

    private static final class RemoteGhost {
        final UUID uuid;
        final int syntheticEntityId;
        volatile GhostPacket lastState;
        volatile long lastUpdateMs;
        final Set<UUID> spawnedForViewers = ConcurrentHashMap.newKeySet();

        RemoteGhost(UUID uuid, int syntheticEntityId, GhostPacket lastState) {
            this.uuid = uuid;
            this.syntheticEntityId = syntheticEntityId;
            this.lastState = lastState;
            this.lastUpdateMs = System.currentTimeMillis();
        }
    }

    private final GlotianCorePlugin plugin;
    private final AtomicInteger entityIdCounter = new AtomicInteger(1_900_000_000);
    private final ConcurrentHashMap<UUID, RemoteGhost> remoteGhosts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, LocalPlayerCache> localCaches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> localPlayerPollTasks = new ConcurrentHashMap<>();
    private final Set<UUID> activeBorderViewers = ConcurrentHashMap.newKeySet();

    private double ghostRange;
    private double ghostRangeSq;
    private ScheduledTask cleanupTask;

    public PacketEventsGhostMirror(GlotianCorePlugin plugin) {
        this.plugin = plugin;
        this.ghostRange = plugin.getConfig().getDouble("seam.ghost-mirror-range-blocks", 128.0);
        this.ghostRangeSq = this.ghostRange * this.ghostRange;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);

        for (Player online : Bukkit.getOnlinePlayers()) {
            attachPlayerSampler(online);
        }

        this.cleanupTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> expireStaleGhosts(),
                250L,
                250L,
                TimeUnit.MILLISECONDS
        );
    }

    public void shutdown() {
        if (cleanupTask != null) {
            cleanupTask.cancel();
        }

        for (ScheduledTask t : localPlayerPollTasks.values()) {
            t.cancel();
        }
        localPlayerPollTasks.clear();

        for (RemoteGhost ghost : remoteGhosts.values()) {
            destroyGhostForAllViewers(ghost);
        }
        remoteGhosts.clear();
        localCaches.clear();
        activeBorderViewers.clear();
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
        localCaches.remove(uuid);
        if (activeBorderViewers.remove(uuid)) {
            publishRemovePacket("PLAYER", uuid);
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
        if (!activeBorderViewers.contains(player.getUniqueId())) {
            return;
        }

        GhostPacket swing = new GhostPacket(
                "SWING",
                plugin.getShardId(),
                player.getUniqueId().toString(),
                player.getName(),
                null, null,
                player.getWorld().getName(),
                0, 0, 0, 0, 0, 0,
                (byte) 0, 0, null, "PLAYER",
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
                publishRemovePacket("PROJECTILE", projUuid);
                task.cancel();
                return;
            }
            Location loc = proj.getLocation();
            GridManager.SeamProbe p = plugin.getGridManager().probeNearestSeam(loc);
            if (!p.nearSeam() || p.distanceToSeam() > ghostRange) {
                publishRemovePacket("PROJECTILE", projUuid);
                task.cancel();
                return;
            }

            GhostPacket move = new GhostPacket(
                    "MOVE",
                    plugin.getShardId(),
                    projUuid.toString(),
                    "",
                    null, null,
                    loc.getWorld().getName(),
                    loc.getX(), loc.getY(), loc.getZ(),
                    loc.getYaw(), loc.getPitch(), loc.getYaw(),
                    (byte) 0, 0, null,
                    proj.getType().name(),
                    System.currentTimeMillis()
            );
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(move));
        }, () -> publishRemovePacket("PROJECTILE", projUuid), 1L, 1L);
    }

    private void attachPlayerSampler(Player player) {
        UUID uuid = player.getUniqueId();
        ScheduledTask existing = localPlayerPollTasks.remove(uuid);
        if (existing != null) {
            existing.cancel();
        }

        LocalPlayerCache cache = new LocalPlayerCache();
        localCaches.put(uuid, cache);

        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, scheduled -> {
            if (!player.isOnline()) {
                return;
            }

            Location loc = player.getLocation();
            GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(loc);

            if (!probe.nearSeam() || probe.distanceToSeam() > ghostRange) {
                if (activeBorderViewers.remove(uuid)) {
                    publishRemovePacket("PLAYER", uuid);
                }
                return;
            }

            boolean wasActive = activeBorderViewers.add(uuid);

            byte flags = 0;
            if (player.isSneaking()) flags |= 0x02;
            if (player.isSprinting()) flags |= 0x08;
            if (player.isSwimming()) flags |= 0x10;
            if (player.isGliding()) flags |= (byte) 0x80;

            EntityPose pose = EntityPose.STANDING;
            if (player.isGliding()) pose = EntityPose.FALL_FLYING;
            else if (player.isSwimming()) pose = EntityPose.SWIMMING;
            else if (player.isSneaking()) pose = EntityPose.CROUCHING;

            PlayerInventory inv = player.getInventory();
            ItemStack[] equipArr = new ItemStack[]{
                    inv.getItemInMainHand(),
                    inv.getItemInOffHand(),
                    inv.getHelmet(),
                    inv.getChestplate(),
                    inv.getLeggings(),
                    inv.getBoots()
            };
            int currentEquipHash = Arrays.hashCode(equipArr);

            if (!wasActive) {
                String texVal = null;
                String texSig = null;
                for (ProfileProperty prop : player.getPlayerProfile().getProperties()) {
                    if ("textures".equals(prop.getName())) {
                        texVal = prop.getValue();
                        texSig = prop.getSignature();
                        break;
                    }
                }

                String equipBase64 = Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(equipArr));
                GhostPacket spawn = new GhostPacket(
                        "SPAWN",
                        plugin.getShardId(),
                        uuid.toString(),
                        player.getName(),
                        texVal,
                        texSig,
                        loc.getWorld().getName(),
                        loc.getX(), loc.getY(), loc.getZ(),
                        loc.getYaw(), loc.getPitch(), loc.getYaw(),
                        flags,
                        pose.ordinal(),
                        equipBase64,
                        "PLAYER",
                        System.currentTimeMillis()
                );
                plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(spawn));

                cache.lastX = loc.getX();
                cache.lastY = loc.getY();
                cache.lastZ = loc.getZ();
                cache.lastYaw = loc.getYaw();
                cache.lastPitch = loc.getPitch();
                cache.lastHeadYaw = loc.getYaw();
                cache.lastFlags = flags;
                cache.lastPoseOrdinal = pose.ordinal();
                cache.lastEquipHash = currentEquipHash;
                return;
            }

            if (currentEquipHash != cache.lastEquipHash) {
                cache.lastEquipHash = currentEquipHash;
                String equipBase64 = Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(equipArr));
                GhostPacket equipPkt = new GhostPacket(
                        "EQUIP",
                        plugin.getShardId(),
                        uuid.toString(),
                        player.getName(),
                        null, null,
                        loc.getWorld().getName(),
                        0, 0, 0, 0, 0, 0,
                        (byte) 0, 0,
                        equipBase64,
                        "PLAYER",
                        System.currentTimeMillis()
                );
                plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(equipPkt));
            }

            if (flags != cache.lastFlags || pose.ordinal() != cache.lastPoseOrdinal) {
                cache.lastFlags = flags;
                cache.lastPoseOrdinal = pose.ordinal();
                GhostPacket metaPkt = new GhostPacket(
                        "METADATA",
                        plugin.getShardId(),
                        uuid.toString(),
                        player.getName(),
                        null, null,
                        loc.getWorld().getName(),
                        0, 0, 0, 0, 0, 0,
                        flags,
                        pose.ordinal(),
                        null,
                        "PLAYER",
                        System.currentTimeMillis()
                );
                plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(metaPkt));
            }

            if (loc.getX() != cache.lastX || loc.getY() != cache.lastY || loc.getZ() != cache.lastZ
                    || loc.getYaw() != cache.lastYaw || loc.getPitch() != cache.lastPitch) {

                cache.lastX = loc.getX();
                cache.lastY = loc.getY();
                cache.lastZ = loc.getZ();
                cache.lastYaw = loc.getYaw();
                cache.lastPitch = loc.getPitch();
                cache.lastHeadYaw = loc.getYaw();

                GhostPacket move = new GhostPacket(
                        "MOVE",
                        plugin.getShardId(),
                        uuid.toString(),
                        player.getName(),
                        null, null,
                        loc.getWorld().getName(),
                        loc.getX(), loc.getY(), loc.getZ(),
                        loc.getYaw(), loc.getPitch(), loc.getYaw(),
                        (byte) 0, 0, null,
                        "PLAYER",
                        System.currentTimeMillis()
                );
                plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(move));
            }
        }, null, 1L, 1L);

        if (task != null) {
            localPlayerPollTasks.put(uuid, task);
        }
    }

    private void publishRemovePacket(String entityKind, UUID uuid) {
        GhostPacket remove = new GhostPacket(
                "REMOVE",
                plugin.getShardId(),
                uuid.toString(),
                "",
                null, null,
                "",
                0, 0, 0, 0, 0, 0,
                (byte) 0, 0, null,
                entityKind,
                System.currentTimeMillis()
        );
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_GHOSTS, plugin.getGson().toJson(remove));
    }

    public void handleIncomingGhostPacket(String json) {
        if (!plugin.isPacketEventsReady()) {
            return;
        }
        final GhostPacket incoming;
        try {
            incoming = plugin.getGson().fromJson(json, GhostPacket.class);
        } catch (Exception ex) {
            return;
        }

        if (incoming == null || plugin.getShardId().equalsIgnoreCase(incoming.sourceShard())) {
            return;
        }

        UUID entityUuid;
        try {
            entityUuid = UUID.fromString(incoming.uuid());
        } catch (Exception ex) {
            return;
        }

        if (Bukkit.getPlayer(entityUuid) != null) {
            RemoteGhost existing = remoteGhosts.remove(entityUuid);
            if (existing != null) {
                destroyGhostForAllViewers(existing);
            }
            return;
        }

        if ("REMOVE".equals(incoming.action())) {
            RemoteGhost removed = remoteGhosts.remove(entityUuid);
            if (removed != null) {
                destroyGhostForAllViewers(removed);
            }
            return;
        }

        RemoteGhost ghost = remoteGhosts.compute(entityUuid, (k, existing) -> {
            if (existing == null) {
                return new RemoteGhost(entityUuid, entityIdCounter.incrementAndGet(), incoming);
            }
            existing.lastState = incoming;
            existing.lastUpdateMs = System.currentTimeMillis();
            return existing;
        });

        dispatchToBorderViewers(ghost, incoming);
    }

    private void dispatchToBorderViewers(RemoteGhost ghost, GhostPacket p) {
        if (!plugin.isPacketEventsReady()) {
            return;
        }
        var pm = PacketEvents.getAPI().getPlayerManager();

        for (UUID viewerUuid : activeBorderViewers) {
            if (viewerUuid.equals(ghost.uuid)) {
                continue;
            }
            Player viewer = Bukkit.getPlayer(viewerUuid);
            if (viewer == null || !viewer.isOnline()) {
                ghost.spawnedForViewers.remove(viewerUuid);
                continue;
            }

            Location vLoc = viewer.getLocation();
            if (!vLoc.getWorld().getName().equalsIgnoreCase(p.worldName())) {
                if (ghost.spawnedForViewers.remove(viewerUuid)) {
                    sendDestroyPackets(viewer, ghost, "PLAYER".equals(p.entityKind()));
                }
                continue;
            }

            double distSq = distanceSquared(vLoc, p.x(), p.y(), p.z());

            if (distSq <= ghostRangeSq) {
                boolean newlySpawned = ghost.spawnedForViewers.add(viewerUuid);
                if (newlySpawned || "SPAWN".equals(p.action())) {
                    sendSpawnPackets(viewer, ghost, p);
                } else {
                    switch (p.action()) {
                        case "MOVE" -> {
                            com.github.retrooper.packetevents.protocol.world.Location peLoc =
                                    new com.github.retrooper.packetevents.protocol.world.Location(
                                            p.x(), p.y(), p.z(), p.yaw(), p.pitch()
                                    );
                            pm.sendPacket(viewer, new WrapperPlayServerEntityTeleport(ghost.syntheticEntityId, peLoc, true));
                            if ("PLAYER".equals(p.entityKind())) {
                                pm.sendPacket(viewer, new WrapperPlayServerEntityHeadLook(ghost.syntheticEntityId, p.headYaw()));
                            }
                        }
                        case "EQUIP" -> sendEquipmentOnly(viewer, ghost, p.equipmentBase64());
                        case "METADATA" -> sendMetadataOnly(viewer, ghost, p.metaFlags(), p.poseOrdinal());
                        case "SWING" -> pm.sendPacket(viewer, new WrapperPlayServerEntityAnimation(
                                ghost.syntheticEntityId,
                                WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_MAIN_ARM
                        ));
                    }
                }
            } else if (ghost.spawnedForViewers.remove(viewerUuid)) {
                sendDestroyPackets(viewer, ghost, "PLAYER".equals(p.entityKind()));
            }
        }
    }

    private void sendSpawnPackets(Player viewer, RemoteGhost ghost, GhostPacket s) {
        if (!plugin.isPacketEventsReady()) {
            return;
        }
        var pm = PacketEvents.getAPI().getPlayerManager();
        boolean isPlayer = "PLAYER".equals(s.entityKind());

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
            pm.sendPacket(viewer, new WrapperPlayServerEntityHeadLook(ghost.syntheticEntityId, s.headYaw()));
            sendMetadataOnly(viewer, ghost, s.metaFlags(), s.poseOrdinal());
            if (s.equipmentBase64() != null) {
                sendEquipmentOnly(viewer, ghost, s.equipmentBase64());
            }
        }
    }

    private void sendMetadataOnly(Player viewer, RemoteGhost ghost, byte flags, int poseOrdinal) {
        if (!plugin.isPacketEventsReady()) {
            return;
        }
        EntityPose[] poses = EntityPose.values();
        EntityPose pose = (poseOrdinal >= 0 && poseOrdinal < poses.length) ? poses[poseOrdinal] : EntityPose.STANDING;

        int skinPartsIndex = resolveViewerProtocol(viewer) >= PROTOCOL_AVATAR_METADATA_CHANGE ? 16 : 17;

        List<EntityData> metadata = List.of(
                new EntityData(0, EntityDataTypes.BYTE, flags),
                new EntityData(6, EntityDataTypes.ENTITY_POSE, pose),
                new EntityData(skinPartsIndex, EntityDataTypes.BYTE, (byte) 0x7F)
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, new WrapperPlayServerEntityMetadata(ghost.syntheticEntityId, metadata));
    }

    private int resolveViewerProtocol(Player viewer) {
        var api = PacketEvents.getAPI();
        if (api == null) {
            return 769;
        }
        try {
            var clientVer = api.getPlayerManager().getClientVersion(viewer);
            if (clientVer != null && clientVer.getProtocolVersion() > 0) {
                return clientVer.getProtocolVersion();
            }
        } catch (Throwable ignored) {
        }
        try {
            var serverVer = api.getServerManager().getVersion();
            if (serverVer != null && serverVer.getProtocolVersion() > 0) {
                return serverVer.getProtocolVersion();
            }
        } catch (Throwable ignored) {
        }
        return 769;
    }

    private void sendEquipmentOnly(Player viewer, RemoteGhost ghost, String equipmentBase64) {
        if (!plugin.isPacketEventsReady() || equipmentBase64 == null || equipmentBase64.isEmpty()) {
            return;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(equipmentBase64);
            ItemStack[] items = ItemStack.deserializeItemsFromBytes(raw);
            List<Equipment> equipment = List.of(
                    new Equipment(EquipmentSlot.MAIN_HAND, toPeItem(items, 0)),
                    new Equipment(EquipmentSlot.OFF_HAND, toPeItem(items, 1)),
                    new Equipment(EquipmentSlot.HELMET, toPeItem(items, 2)),
                    new Equipment(EquipmentSlot.CHEST_PLATE, toPeItem(items, 3)),
                    new Equipment(EquipmentSlot.LEGGINGS, toPeItem(items, 4)),
                    new Equipment(EquipmentSlot.BOOTS, toPeItem(items, 5))
            );
            PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, new WrapperPlayServerEntityEquipment(ghost.syntheticEntityId, equipment));
        } catch (Exception ignored) {
        }
    }

    private com.github.retrooper.packetevents.protocol.item.ItemStack toPeItem(ItemStack[] arr, int idx) {
        ItemStack bukkit = (idx < arr.length && arr[idx] != null) ? arr[idx] : new ItemStack(Material.AIR);
        return SpigotConversionUtil.fromBukkitItemStack(bukkit);
    }

    private void sendDestroyPackets(Player viewer, RemoteGhost ghost, boolean removePlayerInfo) {
        if (!plugin.isPacketEventsReady()) {
            return;
        }
        var pm = PacketEvents.getAPI().getPlayerManager();
        pm.sendPacket(viewer, new WrapperPlayServerDestroyEntities(ghost.syntheticEntityId));
        if (removePlayerInfo) {
            pm.sendPacket(viewer, new WrapperPlayServerPlayerInfoRemove(List.of(ghost.uuid)));
        }
    }

    private void destroyGhostForAllViewers(RemoteGhost ghost) {
        boolean isPlayer = ghost.lastState != null && "PLAYER".equals(ghost.lastState.entityKind());
        for (UUID viewerId : ghost.spawnedForViewers) {
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && viewer.isOnline()) {
                sendDestroyPackets(viewer, ghost, isPlayer);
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
}
