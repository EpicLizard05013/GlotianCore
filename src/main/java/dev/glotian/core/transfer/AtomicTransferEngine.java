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

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class AtomicTransferEngine implements Listener {

    public static final String LOCK_KEY_PREFIX = "shard:lock:";
    public static final String TRANSFER_KEY_PREFIX = "shard:transfer:";
    private static final long LOCK_TTL_MS = 6000L;
    private static final long TRANSFER_TTL_SECONDS = 12L;

    private final GlotianCorePlugin plugin;
    private final Set<UUID> activeTransfers = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, PlayerStateSerializer.TransferSnapshot> pendingArrivalSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> postTransferGraceMs = new ConcurrentHashMap<>();

    public AtomicTransferEngine(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void shutdown() {
        activeTransfers.clear();
        pendingArrivalSnapshots.clear();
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
        if (!grid.crossesSeam(from, to)) {
            return;
        }

        if (plugin.getSeamBoundaryEngine().shouldBlockSeamCrossing(player, to)) {
            event.setCancelled(true);
            plugin.getSeamBoundaryEngine().applyRedWallPushback(player, from);
            return;
        }

        String targetShard = grid.resolveTargetShard(to);
        if (targetShard.equalsIgnoreCase(plugin.getShardId())) {
            return;
        }

        // Project coordinate 2.5 blocks FORWARD into destination shard so player never lands on the seam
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

                        // Wipe inventory on old shard before handoff to guarantee 0-dupe
                        player.getInventory().clear();
                        player.getEnderChest().clear();
                        player.updateInventory();

                        plugin.sendVelocityTransfer(player, targetShard);
                    }, null);
                });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerSpawnLocation(PlayerSpawnLocationEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        final PlayerStateSerializer.TransferSnapshot snapshot = consumeTransferSnapshot(player.getName(), uuid);
        if (snapshot == null) {
            return;
        }

        World targetWorld = Bukkit.getWorld(snapshot.worldName());
        if (targetWorld == null) {
            targetWorld = Bukkit.getWorlds().getFirst();
        }

        // Clamp securely inside this shard's borders
        double clampedX = snapshot.x();
        double clampedZ = snapshot.z();
        Optional<GridManager.GridRegion> ownRegion = plugin.getGridManager().getOwnRegion(targetWorld.getName());
        if (ownRegion.isPresent()) {
            GridManager.GridRegion r = ownRegion.get();
            if (clampedX <= r.minX()) clampedX = r.minX() + 3.0;
            else if (clampedX >= r.maxX()) clampedX = r.maxX() - 3.0;

            if (clampedZ <= r.minZ()) clampedZ = r.minZ() + 3.0;
            else if (clampedZ >= r.maxZ()) clampedZ = r.maxZ() - 3.0;
        }

        Location targetLocation = new Location(
                targetWorld,
                clampedX,
                snapshot.y(),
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
            warnIfOutsideOwnRegion(player);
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

        // Clamp inside shard bounds
        Optional<GridManager.GridRegion> ownRegion = plugin.getGridManager().getOwnRegion(world.getName());
        if (ownRegion.isPresent()) {
            GridManager.GridRegion r = ownRegion.get();
            if (exactLoc.getX() <= r.minX()) exactLoc.setX(r.minX() + 3.0);
            else if (exactLoc.getX() >= r.maxX()) exactLoc.setX(r.maxX() - 3.0);

            if (exactLoc.getZ() <= r.minZ()) exactLoc.setZ(r.minZ() + 3.0);
            else if (exactLoc.getZ() >= r.maxZ()) exactLoc.setZ(r.maxZ() - 3.0);
        }

        // Apply inventory, health, potion effects
        plugin.getStateSerializer().applyImmediatePlayerState(player, snapshot);

        // Immunity against seam boundary collision for 3.5 seconds
        postTransferGraceMs.put(uuid, System.currentTimeMillis() + 3500L);

        // Folia Regional Scheduler: Load chunk at 25k coordinates and teleport player there (Fixes 0, 0 bug)
        final Location finalDest = exactLoc;
        Bukkit.getRegionScheduler().run(plugin, finalDest, regionTask -> {
            player.teleportAsync(finalDest).thenAccept(success -> {
                // Respawn vehicle if present
                if (snapshot.mountNbt() != null && !snapshot.mountNbt().isEmpty()) {
                    Entity mount = plugin.getStateSerializer().respawnMount(finalDest, snapshot);
                    if (mount != null && player.isOnline()) {
                        mount.addPassenger(player);
                    }
                }

                // Reapply physics on EntityScheduler
                player.getScheduler().runDelayed(plugin, entityTask -> {
                    if (!player.isOnline()) return;

                    player.setFallDistance(0.0f);
                    // Prevent vertical rocket bounce
                    double vy = Math.max(-0.8, Math.min(0.2, snapshot.vy()));
                    player.setVelocity(new Vector(snapshot.vx(), vy, snapshot.vz()));

                    if (snapshot.gliding()) player.setGliding(true);
                    if (snapshot.sprinting()) player.setSprinting(true);

                    // Release Redis lock
                    plugin.getRedisAsync().del(LOCK_KEY_PREFIX + uuid);
                }, null, 1L);
            });
        });
    }

    /**
     * Snapshot saved by the spawn-location event, or (if that event never fired, which happens on newer
     * Paper/Folia builds) read straight from Redis now so the player still lands at the right coordinates.
     */
    private PlayerStateSerializer.TransferSnapshot resolveArrivalSnapshot(Player player, UUID uuid) {
        PlayerStateSerializer.TransferSnapshot pending = pendingArrivalSnapshots.remove(uuid);
        if (pending != null) {
            return pending;
        }
        return consumeTransferSnapshot(player.getName(), uuid);
    }

    /** Reads and deletes the handoff snapshot from Redis. Also works on Redis older than 6.2 (no GETDEL). */
    private PlayerStateSerializer.TransferSnapshot consumeTransferSnapshot(String playerName, UUID uuid) {
        String transferKey = TRANSFER_KEY_PREFIX + uuid;
        String rawPayload;
        try {
            try {
                rawPayload = plugin.getRedisSync().getdel(transferKey);
            } catch (Exception getdelUnsupported) {
                // Redis < 6.2 has no GETDEL: fall back to GET + DEL
                rawPayload = plugin.getRedisSync().get(transferKey);
                if (rawPayload != null) {
                    plugin.getRedisSync().del(transferKey);
                }
            }
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "Failed to read the transfer snapshot for " + playerName, ex);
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

    /** Helps find this bug in the console: a player joined here but is standing in another shard's area. */
    private void warnIfOutsideOwnRegion(Player player) {
        Location loc = player.getLocation();
        if (loc.getWorld() == null) {
            return;
        }
        Optional<GridManager.GridRegion> own = plugin.getGridManager().getOwnRegion(loc.getWorld().getName());
        if (own.isPresent() && !own.get().contains(loc.getX(), loc.getZ())) {
            plugin.getLogger().warning(String.format(Locale.ROOT,
                    "%s joined %s at X=%.1f Z=%.1f which is outside this shard's area, but no transfer snapshot was found in Redis. "
                            + "They will be sent back to the shard that owns those coordinates.",
                    player.getName(), plugin.getShardId(), loc.getX(), loc.getZ()));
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
        pendingArrivalSnapshots.remove(uuid);
        postTransferGraceMs.remove(uuid);
    }
}
