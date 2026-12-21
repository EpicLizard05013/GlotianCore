package dev.glotian.core.transfer;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import io.lettuce.core.SetArgs;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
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

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class AtomicTransferEngine implements Listener {

    public static final String LOCK_KEY_PREFIX = "shard:lock:";
    public static final String TRANSFER_KEY_PREFIX = "shard:transfer:";
    private static final long LOCK_TTL_MS = 4000L;
    private static final long TRANSFER_TTL_SECONDS = 6L;

    private final GlotianCorePlugin plugin;
    private final Set<UUID> activeTransfers = ConcurrentHashMap.newKeySet();
    private final Set<UUID> spawnRestoredThisSession = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Long> postTransferGraceMs = new ConcurrentHashMap<>();

    public AtomicTransferEngine(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void shutdown() {
        activeTransfers.clear();
        spawnRestoredThisSession.clear();
        postTransferGraceMs.clear();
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
        if (from.getX() == to.getX() && from.getZ() == to.getZ()) {
            return;
        }

        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        if (activeTransfers.contains(uuid)) {
            event.setCancelled(true);
            return;
        }

        Long graceUntil = postTransferGraceMs.get(uuid);
        if (graceUntil != null) {
            if (System.currentTimeMillis() < graceUntil) {
                return;
            }
            postTransferGraceMs.remove(uuid);
        }

        GridManager grid = plugin.getGridManager();
        if (!grid.crossesSeam(from, to)) {
            return;
        }

        // Delegate boundary combat/offline/full check to SeamBoundaryEngine
        if (plugin.getSeamBoundaryEngine().shouldBlockSeamCrossing(player, to)) {
            event.setCancelled(true);
            plugin.getSeamBoundaryEngine().applyRedWallPushback(player, from);
            return;
        }

        String targetShard = grid.resolveTargetShard(to);
        if (targetShard.equals(plugin.getShardId())) {
            return;
        }

        initiateAtomicTransfer(player, to, targetShard);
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
                        throw new IllegalStateException("Redis lock already held for " + uuid);
                    }
                    return plugin.getRedisAsync().setex(transferKey, TRANSFER_TTL_SECONDS, encodedPayload);
                })
                .whenComplete((setExResult, error) -> {
                    if (error != null) {
                        plugin.getLogger().log(Level.WARNING, "Atomic transfer aborted for " + player.getName() + ": " + error.getMessage());
                        player.getScheduler().run(plugin, task -> {
                            activeTransfers.remove(uuid);
                            player.sendMessage(plugin.parseMiniMessage(
                                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Shard handoff lock busy — please retry crossing.")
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

                        // Clear local inventory right before Velocity handoff to guarantee zero dupe
                        player.getInventory().clear();
                        player.getEnderChest().clear();
                        player.updateInventory();

                        plugin.sendVelocityTransfer(player, targetShard);
                    }, null);
                });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerSpawnLocation(PlayerSpawnLocationEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String transferKey = TRANSFER_KEY_PREFIX + uuid;
        String lockKey = LOCK_KEY_PREFIX + uuid;

        String rawPayload = null;
        try {
            rawPayload = plugin.getRedisSync().getdel(transferKey);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "Failed Redis GETDEL during spawn for " + player.getName(), ex);
        }

        if (rawPayload == null || rawPayload.isEmpty()) {
            return;
        }

        final PlayerStateSerializer.TransferSnapshot snapshot;
        try {
            snapshot = plugin.getStateSerializer().deserializeCompressedBase64(rawPayload);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "Corrupted transfer payload for " + player.getName(), ex);
            return;
        }

        World targetWorld = Bukkit.getWorld(snapshot.worldName());
        if (targetWorld == null) {
            targetWorld = Bukkit.getWorlds().getFirst();
        }

        Location spawnLoc = new Location(
                targetWorld,
                snapshot.x(),
                snapshot.y(),
                snapshot.z(),
                snapshot.yaw(),
                snapshot.pitch()
        );
        event.setSpawnLocation(spawnLoc);

        plugin.getStateSerializer().applyImmediatePlayerState(player, snapshot);
        spawnRestoredThisSession.add(uuid);
        postTransferGraceMs.put(uuid, System.currentTimeMillis() + 500L);

        // Respawn serialized mount on the target chunk's RegionScheduler
        if (snapshot.mountNbt() != null && !snapshot.mountNbt().isEmpty()) {
            Bukkit.getRegionScheduler().runDelayed(plugin, spawnLoc, regionTask -> {
                Entity mount = plugin.getStateSerializer().respawnMount(spawnLoc, snapshot);
                if (mount != null && player.isOnline()) {
                    mount.addPassenger(player);
                }
            }, 2L);
        }

        // Reapply exact momentum and Elytra glide 1 tick later on the player's EntityScheduler
        player.getScheduler().runDelayed(plugin, entityTask -> {
            if (!player.isOnline()) {
                return;
            }
            player.setFallDistance(snapshot.fallDistance());
            player.setVelocity(new Vector(snapshot.vx(), snapshot.vy(), snapshot.vz()));
            if (snapshot.gliding()) {
                player.setGliding(true);
            }
            if (snapshot.sprinting()) {
                player.setSprinting(true);
            }
            if (snapshot.flying() && player.getAllowFlight()) {
                player.setFlying(true);
            }
            plugin.getRedisAsync().del(lockKey);
        }, null, 1L);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInitialJoinAutoBalance(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        if (spawnRestoredThisSession.remove(uuid)) {
            return;
        }

        if (!plugin.getConfig().getBoolean("balancer.auto-balance-on-join", true)) {
            return;
        }
        if (plugin.getConfig().getBoolean("balancer.only-new-players", true) && player.hasPlayedBefore()) {
            return;
        }

        Optional<String> bestOpt = plugin.getGridManager().selectBestHealthyShard();
        if (bestOpt.isEmpty()) {
            return;
        }

        String bestShard = bestOpt.get();
        if (bestShard.equals(plugin.getShardId())) {
            return;
        }

        var statuses = plugin.getGridManager().getShardStatuses();
        var bestStatus = statuses.get(bestShard);
        int localCount = plugin.getGridManager().getLocalPlayerCount();
        int threshold = plugin.getConfig().getInt("balancer.min-imbalance-threshold", 2);

        if (bestStatus != null && (localCount - bestStatus.playerCount()) >= threshold) {
            Location targetLoc = player.getLocation().clone();
            player.getScheduler().runDelayed(plugin, task -> {
                if (player.isOnline()) {
                    initiateAtomicTransfer(player, targetLoc, bestShard);
                }
            }, null, 2L);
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
        UUID uuid = event.getPlayer().getUniqueId();
        activeTransfers.remove(uuid);
        spawnRestoredThisSession.remove(uuid);
        postTransferGraceMs.remove(uuid);
    }
}
