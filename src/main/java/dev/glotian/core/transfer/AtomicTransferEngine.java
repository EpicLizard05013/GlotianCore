package dev.glotian.core.transfer;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import dev.glotian.core.seam.SeamBoundaryEngine;
import io.lettuce.core.SetArgs;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.util.Vector;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class AtomicTransferEngine implements Listener {

    public static final String LOCK_KEY_PREFIX = "shard:lock:";
    public static final String TRANSFER_KEY_PREFIX = "shard:transfer:";
    public static final String LAST_LOC_KEY_PREFIX = "shard:lastloc:";
    public static final double SENTINEL_SAFE_Y = -10000.0;

    private static final long LOCK_TTL_MS = 6000L;
    private static final long TRANSFER_TTL_SECONDS = 12L;
    private static final long LAST_LOC_TTL_SECONDS = TimeUnit.DAYS.toSeconds(30);

    public record SavedLocation(
            String worldName,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            long updatedAtMs
    ) {
    }

    private final GlotianCorePlugin plugin;
    private final Set<UUID> activeTransfers = ConcurrentHashMap.newKeySet();
    private final Set<UUID> evacuatingPlayers = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, PlayerStateSerializer.TransferSnapshot> pendingArrivalSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> postTransferGraceMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, SavedLocation> localCache = new ConcurrentHashMap<>();
    private final Set<UUID> pendingSurfaceRelocate = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Long> lastEvictionNoticeMs = new ConcurrentHashMap<>();

    public AtomicTransferEngine(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void shutdown() {
        if (Bukkit.isStopping()) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (!activeTransfers.contains(player.getUniqueId())) {
                    Location loc = player.getLocation();
                    if (loc.getWorld() != null) {
                        Optional<GridManager.GridRegion> own = plugin.getGridManager().getOwnRegion(loc.getWorld().getName());
                        if (own.isPresent() && own.get().contains(loc.getX(), loc.getZ())) {
                            saveLastValidLocation(plugin.getShardId(), player.getUniqueId(), loc, true);
                        }
                    }
                    prepareShutdownFallbackSnapshot(player);
                }
            }
        }
        activeTransfers.clear();
        evacuatingPlayers.clear();
        pendingArrivalSnapshots.clear();
        postTransferGraceMs.clear();
        localCache.clear();
        pendingSurfaceRelocate.clear();
        lastEvictionNoticeMs.clear();
    }

    public boolean isTransferLocked(UUID uuid) {
        return activeTransfers.contains(uuid);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null || from.getWorld() == null || to.getWorld() == null) {
            return;
        }
        if (from.getBlockX() == to.getBlockX() && from.getBlockY() == to.getBlockY() && from.getBlockZ() == to.getBlockZ()) {
            return;
        }

        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        if (activeTransfers.contains(uuid)) {
            event.setCancelled(true);
            return;
        }

        Long grace = postTransferGraceMs.get(uuid);
        if (grace != null) {
            if (System.currentTimeMillis() < grace) {
                return;
            }
            postTransferGraceMs.remove(uuid);
        }

        GridManager grid = plugin.getGridManager();
        Optional<GridManager.GridRegion> ownRegion = grid.getOwnRegion(to.getWorld().getName());
        boolean fromInsideOwn = ownRegion.map(r -> r.contains(from.getX(), from.getZ())).orElse(true);

        if (!grid.crossesSeam(from, to)) {
            if (ownRegion.isPresent() && ownRegion.get().contains(to.getX(), to.getZ())) {
                maybeCacheLocation(player, to, false);
            }
            return;
        }

        if (plugin.getSeamBoundaryEngine().shouldBlockSeamCrossing(player, to)) {
            event.setCancelled(true);
            String blockedTarget = grid.resolveRegionShard(to);

            if (!fromInsideOwn) {
                evacuatePlayerToSafeTerritory(player, blockedTarget);
                return;
            }

            plugin.getSeamBoundaryEngine().applyRedWallPushback(player, from, blockedTarget);
            return;
        }

        String targetShard = grid.resolveTargetShard(to);
        if (targetShard.equalsIgnoreCase(plugin.getShardId())) {
            return;
        }

        if (!fromInsideOwn && pendingSurfaceRelocate.contains(uuid)) {
            return;
        }

        if (fromInsideOwn && ownRegion.isPresent()) {
            double[] safe = clampWithinBounds(ownRegion.get(), from.getX(), from.getZ(), 4.0);
            Location safeLoc = new Location(from.getWorld(), safe[0], from.getY(), safe[1], from.getYaw(), from.getPitch());
            saveLastValidLocation(plugin.getShardId(), uuid, safeLoc, false);
        }

        Location projected = to.clone();
        Vector direction = to.toVector().subtract(from.toVector()).normalize();
        if (Double.isNaN(direction.getX()) || direction.lengthSquared() < 0.001) {
            direction = player.getLocation().getDirection().setY(0).normalize();
        }
        projected.add(direction.multiply(2.5));

        initiateAtomicTransfer(player, projected, targetShard.toLowerCase(Locale.ROOT));
    }

    public void initiateAtomicTransfer(Player player, Location targetLocation, String targetShard) {
        UUID uuid = player.getUniqueId();
        if (!activeTransfers.add(uuid)) {
            return;
        }

        final PlayerStateSerializer.TransferSnapshot snapshot =
                plugin.getStateSerializer().capture(player, targetLocation, targetShard);

        final String encodedPayload;
        try {
            encodedPayload = plugin.getStateSerializer().serializeCompressedBase64(snapshot);
        } catch (Exception ex) {
            activeTransfers.remove(uuid);
            plugin.getLogger().log(Level.SEVERE, "Failed to serialize player state for " + player.getName(), ex);
            return;
        }

        String lockKey = LOCK_KEY_PREFIX + uuid;
        String transferKey = TRANSFER_KEY_PREFIX + uuid;

        plugin.getRedisAsync()
                .set(lockKey, targetShard, SetArgs.Builder.nx().px(LOCK_TTL_MS))
                .thenCompose(lockResult -> {
                    if (!"OK".equalsIgnoreCase(lockResult)) {
                        throw new IllegalStateException("Redis handoff lock held for " + uuid);
                    }
                    return plugin.getRedisAsync().setex(transferKey, TRANSFER_TTL_SECONDS, encodedPayload);
                })
                .whenComplete((setExResult, error) -> {
                    if (error != null) {
                        plugin.getLogger().log(Level.WARNING, "Transfer aborted for " + player.getName() + ": " + error.getMessage());
                        player.getScheduler().run(plugin, task -> {
                            activeTransfers.remove(uuid);
                            player.sendMessage(plugin.parseMiniMessage(
                                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Border lock busy — please retry crossing.")
                            ));
                        }, null);
                        return;
                    }

                    player.getScheduler().run(plugin, task -> {
                        if (!player.isOnline()) {
                            return;
                        }

                        Entity vehicle = player.getVehicle();
                        if (vehicle != null && vehicle.isValid()) {
                            vehicle.eject();
                            vehicle.remove();
                        }

                        player.getInventory().clear();
                        player.getEnderChest().clear();
                        player.updateInventory();

                        plugin.sendVelocityTransfer(player, targetShard);
                    }, null);
                });
    }

    public void evacuateFromMaintenanceSelfShard(Player player) {
        UUID uuid = player.getUniqueId();
        if (activeTransfers.contains(uuid) || !evacuatingPlayers.add(uuid)) {
            return;
        }

        String targetShard = plugin.getGridManager().selectBestHealthyShard()
                .filter(s -> !s.equalsIgnoreCase(plugin.getShardId()))
                .orElse(null);
        if (targetShard == null) {
            evacuatingPlayers.remove(uuid);
            return;
        }

        long now = System.currentTimeMillis();
        Long lastNotice = lastEvictionNoticeMs.get(uuid);
        if (lastNotice == null || (now - lastNotice) > 1500L) {
            lastEvictionNoticeMs.put(uuid, now);
            player.sendActionBar(plugin.parseMiniMessage("<#FF2222>" + SeamBoundaryEngine.MSG_MAINTENANCE));
        }

        plugin.getRedisAsync().get(lastLocKey(targetShard, uuid)).whenComplete((rawJson, err) -> {
            player.getScheduler().run(plugin, t -> {
                evacuatingPlayers.remove(uuid);
                if (!player.isOnline() || activeTransfers.contains(uuid)) {
                    return;
                }
                Location dest = resolveDestinationFromJson(targetShard, player.getLocation(), rawJson);
                if (dest != null) {
                    initiateAtomicTransfer(player, dest, targetShard.toLowerCase(Locale.ROOT));
                }
            }, () -> evacuatingPlayers.remove(uuid));
        });
    }

    public void evacuatePlayerToSafeTerritory(Player player, String blockedTargetShard) {
        UUID uuid = player.getUniqueId();
        if (!evacuatingPlayers.add(uuid)) {
            return;
        }
        postTransferGraceMs.put(uuid, System.currentTimeMillis() + 4000L);

        long now = System.currentTimeMillis();
        Long lastNotice = lastEvictionNoticeMs.get(uuid);
        if (lastNotice == null || (now - lastNotice) > 1200L) {
            lastEvictionNoticeMs.put(uuid, now);
            String message = (blockedTargetShard != null && plugin.getGridManager().isMaintenance(blockedTargetShard))
                    ? SeamBoundaryEngine.MSG_MAINTENANCE
                    : GlotianCorePlugin.toSmallCaps("Entering safe bounds of this shard.");
            player.sendActionBar(plugin.parseMiniMessage("<#FF2222>" + message));
        }

        String key = lastLocKey(plugin.getShardId(), uuid);
        plugin.getRedisAsync().get(key).whenComplete((rawJson, err) -> {
            if (err != null) {
                evacuatingPlayers.remove(uuid);
                return;
            }
            Location target = resolveDestinationFromJson(plugin.getShardId(), player.getLocation(), rawJson);
            if (target == null) {
                evacuatingPlayers.remove(uuid);
                return;
            }
            if (target.getY() <= SENTINEL_SAFE_Y) {
                teleportToHighestSafeSurface(player, target);
            } else {
                Bukkit.getRegionScheduler().run(plugin, target, task ->
                        player.teleportAsync(target).thenAccept(ok -> {
                            evacuatingPlayers.remove(uuid);
                            if (player.isOnline()) {
                                player.getScheduler().run(plugin, t -> {
                                    player.setFallDistance(0.0f);
                                    player.setVelocity(new Vector(0, 0, 0));
                                }, null);
                            }
                        }));
            }
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerSpawnLocation(PlayerSpawnLocationEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        final PlayerStateSerializer.TransferSnapshot snapshot = consumeTransferSnapshot(player.getName(), uuid);
        if (snapshot == null) {
            Location spawnLoc = event.getSpawnLocation();
            if (spawnLoc.getWorld() == null) {
                return;
            }
            Optional<GridManager.GridRegion> ownRegion = plugin.getGridManager().getOwnRegion(spawnLoc.getWorld().getName());
            if (ownRegion.isPresent() && !ownRegion.get().contains(spawnLoc.getX(), spawnLoc.getZ())) {
                Location fallback = resolveFallbackLocationInOwnShard(uuid, spawnLoc);
                if (fallback != null) {
                    if (fallback.getY() <= SENTINEL_SAFE_Y) {
                        fallback.setY(128.0);
                        pendingSurfaceRelocate.add(uuid);
                    }
                    event.setSpawnLocation(fallback);
                    postTransferGraceMs.put(uuid, System.currentTimeMillis() + 4500L);
                }
            }
            return;
        }

        World targetWorld = Bukkit.getWorld(snapshot.worldName());
        if (targetWorld == null) {
            targetWorld = Bukkit.getWorlds().getFirst();
        }

        double clampedX = snapshot.x();
        double clampedZ = snapshot.z();
        Optional<GridManager.GridRegion> ownRegion = plugin.getGridManager().getOwnRegion(targetWorld.getName());
        if (ownRegion.isPresent()) {
            double[] clamped = clampWithinBounds(ownRegion.get(), clampedX, clampedZ, 3.0);
            clampedX = clamped[0];
            clampedZ = clamped[1];
        }

        double spawnY = snapshot.y();
        if (spawnY <= SENTINEL_SAFE_Y) {
            spawnY = 128.0;
            pendingSurfaceRelocate.add(uuid);
        }

        Location targetLocation = new Location(
                targetWorld,
                clampedX,
                spawnY,
                clampedZ,
                snapshot.yaw(),
                snapshot.pitch()
        );

        event.setSpawnLocation(targetLocation);
        pendingArrivalSnapshots.put(uuid, snapshot);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        final PlayerStateSerializer.TransferSnapshot snapshot = resolveArrivalSnapshot(player, uuid);
        if (snapshot == null) {
            boolean needsRelocate = pendingSurfaceRelocate.remove(uuid);
            Location loc = player.getLocation();
            Optional<GridManager.GridRegion> own = loc.getWorld() != null
                    ? plugin.getGridManager().getOwnRegion(loc.getWorld().getName())
                    : Optional.empty();

            if (needsRelocate || (own.isPresent() && !own.get().contains(loc.getX(), loc.getZ()))) {
                evacuatePlayerToSafeTerritory(player, null);
                return;
            }

            if (own.isPresent() && own.get().contains(loc.getX(), loc.getZ())) {
                maybeCacheLocation(player, loc, true);
            }
            return;
        }

        World world = Bukkit.getWorld(snapshot.worldName());
        if (world == null) world = Bukkit.getWorlds().getFirst();

        Location exactLoc = new Location(
                world,
                snapshot.x(),
                snapshot.y(),
                snapshot.z(),
                snapshot.yaw(),
                snapshot.pitch()
        );

        Optional<GridManager.GridRegion> ownRegion = plugin.getGridManager().getOwnRegion(world.getName());
        if (ownRegion.isPresent()) {
            double[] clamped = clampWithinBounds(ownRegion.get(), exactLoc.getX(), exactLoc.getZ(), 3.0);
            exactLoc.setX(clamped[0]);
            exactLoc.setZ(clamped[1]);
        }

        plugin.getStateSerializer().applyImmediatePlayerState(player, snapshot);
        postTransferGraceMs.put(uuid, System.currentTimeMillis() + 3500L);

        boolean resolveSafeY = pendingSurfaceRelocate.remove(uuid) || snapshot.y() <= SENTINEL_SAFE_Y;
        final Location finalDest = exactLoc;

        if (resolveSafeY) {
            teleportToHighestSafeSurface(player, finalDest);
            return;
        }

        Bukkit.getRegionScheduler().run(plugin, finalDest, regionTask -> {
            player.teleportAsync(finalDest).thenAccept(success -> {
                if (snapshot.mountNbt() != null && !snapshot.mountNbt().isEmpty()) {
                    Entity mount = plugin.getStateSerializer().respawnMount(finalDest, snapshot);
                    if (mount != null && player.isOnline()) {
                        mount.addPassenger(player);
                    }
                }

                player.getScheduler().runDelayed(plugin, entityTask -> {
                    if (!player.isOnline()) return;

                    player.setFallDistance(0.0f);
                    double vy = Math.max(-0.8, Math.min(0.2, snapshot.vy()));
                    player.setVelocity(new Vector(snapshot.vx(), vy, snapshot.vz()));

                    if (snapshot.gliding()) player.setGliding(true);
                    if (snapshot.sprinting()) player.setSprinting(true);

                    if (ownRegion.isPresent()) {
                        saveLastValidLocation(plugin.getShardId(), uuid, finalDest, false);
                    }
                    plugin.getRedisAsync().del(LOCK_KEY_PREFIX + uuid);
                }, null, 1L);
            });
        });
    }

    private static double[] clampWithinBounds(GridManager.GridRegion region, double x, double z, double preferredMargin) {
        double widthX = Math.max(0.0, region.maxX() - region.minX());
        double widthZ = Math.max(0.0, region.maxZ() - region.minZ());
        double marginX = Math.min(preferredMargin, widthX * 0.25);
        double marginZ = Math.min(preferredMargin, widthZ * 0.25);
        double clampedX = Math.max(region.minX() + marginX, Math.min(region.maxX() - marginX, x));
        double clampedZ = Math.max(region.minZ() + marginZ, Math.min(region.maxZ() - marginZ, z));
        return new double[]{clampedX, clampedZ};
    }

    private Location resolveFallbackLocationInOwnShard(UUID uuid, Location referenceLoc) {
        String rawJson = null;
        try {
            rawJson = plugin.getRedisSync().get(lastLocKey(plugin.getShardId(), uuid));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Failed to read last location for " + uuid, ex);
        }
        return resolveDestinationFromJson(plugin.getShardId(), referenceLoc, rawJson);
    }

    private Location resolveDestinationFromJson(String shardId, Location referenceLoc, String rawJson) {
        if (rawJson != null && !rawJson.isEmpty()) {
            try {
                SavedLocation saved = plugin.getGson().fromJson(rawJson, SavedLocation.class);
                if (saved != null && saved.worldName() != null) {
                    World savedWorld = Bukkit.getWorld(saved.worldName());
                    if (savedWorld != null) {
                        Optional<GridManager.GridRegion> region =
                                plugin.getGridManager().getRegionForShard(savedWorld.getName(), shardId);
                        if (region.isEmpty() || region.get().contains(saved.x(), saved.z())) {
                            return new Location(savedWorld, saved.x(), saved.y(), saved.z(), saved.yaw(), saved.pitch());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        World world = referenceLoc != null && referenceLoc.getWorld() != null
                ? referenceLoc.getWorld()
                : Bukkit.getWorlds().getFirst();
        Optional<GridManager.GridRegion> region = plugin.getGridManager().getRegionForShard(world.getName(), shardId);
        if (region.isEmpty()) {
            return referenceLoc;
        }

        double[] landing = plugin.getGridManager().computeTerritoryLanding(region.get(), referenceLoc, 30.0);
        float yaw = referenceLoc != null ? referenceLoc.getYaw() : 0.0f;
        float pitch = referenceLoc != null ? referenceLoc.getPitch() : 0.0f;
        return new Location(world, landing[0], SENTINEL_SAFE_Y, landing[1], yaw, pitch);
    }

    private void teleportToHighestSafeSurface(Player player, Location targetLoc) {
        UUID uuid = player.getUniqueId();
        World world = targetLoc.getWorld();
        if (world == null) {
            evacuatingPlayers.remove(uuid);
            return;
        }
        int blockX = (int) Math.floor(targetLoc.getX());
        int blockZ = (int) Math.floor(targetLoc.getZ());
        world.getChunkAtAsync(blockX >> 4, blockZ >> 4).whenComplete((chunk, err) -> {
            if (err != null || chunk == null || !player.isOnline()) {
                evacuatingPlayers.remove(uuid);
                return;
            }
            Location safeLoc = findSafeSurfaceLocation(world, blockX, blockZ, targetLoc.getYaw(), targetLoc.getPitch());
            player.teleportAsync(safeLoc).thenAccept(ok -> {
                evacuatingPlayers.remove(uuid);
                if (player.isOnline()) {
                    player.getScheduler().run(plugin, t -> {
                        player.setFallDistance(0.0f);
                        player.setVelocity(new Vector(0, 0, 0));
                        Optional<GridManager.GridRegion> own = plugin.getGridManager().getOwnRegion(world.getName());
                        if (own.isPresent() && own.get().contains(safeLoc.getX(), safeLoc.getZ())) {
                            saveLastValidLocation(plugin.getShardId(), uuid, safeLoc, false);
                        }
                        plugin.getRedisAsync().del(LOCK_KEY_PREFIX + uuid);
                    }, null);
                }
            });
        });
    }

    private Location findSafeSurfaceLocation(World world, int x, int z, float yaw, float pitch) {
        if (world.getEnvironment() == World.Environment.NETHER) {
            for (int y = 120; y >= 32; y--) {
                Block feet = world.getBlockAt(x, y, z);
                Block head = world.getBlockAt(x, y + 1, z);
                Block ground = world.getBlockAt(x, y - 1, z);
                if (feet.isPassable() && head.isPassable()
                        && ground.getType().isSolid()
                        && ground.getType() != Material.MAGMA_BLOCK) {
                    return new Location(world, x + 0.5, y, z + 0.5, yaw, pitch);
                }
            }
            return new Location(world, x + 0.5, 64.0, z + 0.5, yaw, pitch);
        }

        // Check exact block first, then other columns in the same chunk (safe on Folia region thread)
        int chunkBaseX = (x >> 4) << 4;
        int chunkBaseZ = (z >> 4) << 4;
        int topY = world.getHighestBlockYAt(x, z);
        if (topY > world.getMinHeight()) {
            Block topBlock = world.getBlockAt(x, topY, z);
            if (!topBlock.isLiquid() && topBlock.getType() != Material.LAVA) {
                return new Location(world, x + 0.5, topY + 1.0, z + 0.5, yaw, pitch);
            }
        }

        for (int dx = 0; dx < 16; dx += 2) {
            for (int dz = 0; dz < 16; dz += 2) {
                int cx = chunkBaseX + dx;
                int cz = chunkBaseZ + dz;
                int cy = world.getHighestBlockYAt(cx, cz);
                if (cy > world.getMinHeight()) {
                    Block b = world.getBlockAt(cx, cy, cz);
                    if (!b.isLiquid() && b.getType() != Material.LAVA) {
                        return new Location(world, cx + 0.5, cy + 1.0, cz + 0.5, yaw, pitch);
                    }
                }
            }
        }

        double fallbackY = topY > world.getMinHeight() ? (topY + 1.0) : 64.0;
        return new Location(world, x + 0.5, fallbackY, z + 0.5, yaw, pitch);
    }

    private void maybeCacheLocation(Player player, Location loc, boolean force) {
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        SavedLocation prev = localCache.get(uuid);
        if (!force && prev != null && prev.worldName().equals(loc.getWorld().getName())) {
            double dx = prev.x() - loc.getX();
            double dy = prev.y() - loc.getY();
            double dz = prev.z() - loc.getZ();
            if ((dx * dx + dy * dy + dz * dz) < 9.0 && (now - prev.updatedAtMs()) < 5000L) {
                return;
            }
        }
        saveLastValidLocation(plugin.getShardId(), uuid, loc, false);
    }

    private void saveLastValidLocation(String shardId, UUID uuid, Location loc, boolean sync) {
        if (loc == null || loc.getWorld() == null) {
            return;
        }
        SavedLocation entry = new SavedLocation(
                loc.getWorld().getName(),
                loc.getX(),
                loc.getY(),
                loc.getZ(),
                loc.getYaw(),
                loc.getPitch(),
                System.currentTimeMillis()
        );
        localCache.put(uuid, entry);
        String key = lastLocKey(shardId, uuid);
        String json = plugin.getGson().toJson(entry);
        try {
            if (sync) {
                plugin.getRedisSync().setex(key, LAST_LOC_TTL_SECONDS, json);
            } else {
                plugin.getRedisAsync().setex(key, LAST_LOC_TTL_SECONDS, json);
            }
        } catch (Exception ignored) {
        }
    }

    private void prepareShutdownFallbackSnapshot(Player player) {
        String targetShard = plugin.getGridManager().selectBestHealthyShard()
                .filter(s -> !s.equalsIgnoreCase(plugin.getShardId()))
                .orElse(null);
        if (targetShard == null) {
            return;
        }

        String rawJson = null;
        try {
            rawJson = plugin.getRedisSync().get(lastLocKey(targetShard, player.getUniqueId()));
        } catch (Exception ignored) {
        }

        Location fallbackLoc = resolveDestinationFromJson(targetShard, player.getLocation(), rawJson);
        if (fallbackLoc == null) {
            return;
        }

        try {
            PlayerStateSerializer.TransferSnapshot snapshot =
                    plugin.getStateSerializer().capture(player, fallbackLoc, targetShard);
            String encoded = plugin.getStateSerializer().serializeCompressedBase64(snapshot);
            plugin.getRedisSync().setex(TRANSFER_KEY_PREFIX + player.getUniqueId(), 30L, encoded);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Failed to save shutdown fallback snapshot for " + player.getName(), ex);
        }
    }

    private static String lastLocKey(String shardId, UUID uuid) {
        return LAST_LOC_KEY_PREFIX + shardId.toLowerCase(Locale.ROOT) + ":" + uuid;
    }

    private PlayerStateSerializer.TransferSnapshot resolveArrivalSnapshot(Player player, UUID uuid) {
        PlayerStateSerializer.TransferSnapshot pending = pendingArrivalSnapshots.remove(uuid);
        if (pending != null) {
            return pending;
        }
        return consumeTransferSnapshot(player.getName(), uuid);
    }

    private PlayerStateSerializer.TransferSnapshot consumeTransferSnapshot(String playerName, UUID uuid) {
        String transferKey = TRANSFER_KEY_PREFIX + uuid;
        String rawPayload;
        try {
            try {
                rawPayload = plugin.getRedisSync().getdel(transferKey);
            } catch (Exception getdelUnsupported) {
                rawPayload = plugin.getRedisSync().get(transferKey);
                if (rawPayload != null) {
                    plugin.getRedisSync().del(transferKey);
                }
            }
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "Failed to read transfer snapshot for " + playerName, ex);
            return null;
        }

        if (rawPayload == null || rawPayload.isEmpty()) {
            return null;
        }

        try {
            return plugin.getStateSerializer().deserializeCompressedBase64(rawPayload);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "Corrupted transfer payload for " + playerName, ex);
            return null;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClickDuringTransfer(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && activeTransfers.contains(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryOpenDuringTransfer(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player && activeTransfers.contains(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDropDuringTransfer(PlayerDropItemEvent event) {
        if (activeTransfers.contains(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwapHandDuringTransfer(PlayerSwapHandItemsEvent event) {
        if (activeTransfers.contains(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        Location loc = player.getLocation();
        if (loc.getWorld() != null && !activeTransfers.contains(uuid)) {
            Optional<GridManager.GridRegion> own = plugin.getGridManager().getOwnRegion(loc.getWorld().getName());
            if (own.isPresent() && own.get().contains(loc.getX(), loc.getZ())) {
                saveLastValidLocation(plugin.getShardId(), uuid, loc, Bukkit.isStopping());
            }
        }

        if (Bukkit.isStopping() && !activeTransfers.contains(uuid)) {
            prepareShutdownFallbackSnapshot(player);
        }

        activeTransfers.remove(uuid);
        evacuatingPlayers.remove(uuid);
        pendingArrivalSnapshots.remove(uuid);
        postTransferGraceMs.remove(uuid);
        localCache.remove(uuid);
        pendingSurfaceRelocate.remove(uuid);
        lastEvictionNoticeMs.remove(uuid);
    }
}
