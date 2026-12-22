package dev.glotian.core.seam;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityDamageByBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRiptideEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class SeamBoundaryEngine implements Listener {

    public static final String MSG_MAINTENANCE = "The place you're trying to go is on maintenance, try again later.";
    public static final String PERM_MAINT_BYPASS = "glotiancore.maintenance.bypass";

    private final GlotianCorePlugin plugin;
    private final ConcurrentHashMap<UUID, Long> combatTagExpiryMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> playerBoundaryTasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastWarningMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Map<Location, Material>> shownWalls = new ConcurrentHashMap<>();

    private boolean woolWall;
    private double woolDistance;

    private long combatDurationMs;
    private double pushbackStrength;
    private double renderDistance;
    private double containerLockDistance;
    private Color greenColor;
    private Color redColor;

    public SeamBoundaryEngine(GlotianCorePlugin plugin) {
        this.plugin = plugin;
        reloadSettings();
    }

    public void reloadSettings() {
        var cfg = plugin.getConfig();
        this.combatDurationMs = cfg.getLong("combat.tag-duration-seconds", 15L) * 1000L;
        this.pushbackStrength = cfg.getDouble("combat.pushback-strength", 0.65);
        this.renderDistance = cfg.getDouble("seam.render-distance-blocks", 24.0);
        this.woolWall = cfg.getBoolean("seam.wool-wall", true);
        this.woolDistance = cfg.getDouble("seam.wool-distance-blocks", 8.0);
        this.containerLockDistance = cfg.getDouble("seam.container-lock-distance", 4.0);
        this.greenColor = parseHexColor(cfg.getString("seam.particle-green", "#00FF55"), Color.fromRGB(0x00, 0xFF, 0x55));
        this.redColor = parseHexColor(cfg.getString("seam.particle-red", "#FF2222"), Color.fromRGB(0xFF, 0x22, 0x22));
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player online : Bukkit.getOnlinePlayers()) {
            schedulePlayerTask(online);
        }
    }

    public void shutdown() {
        for (ScheduledTask task : playerBoundaryTasks.values()) {
            task.cancel();
        }
        playerBoundaryTasks.clear();
        combatTagExpiryMs.clear();
        lastWarningMs.clear();
        shownWalls.clear();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        schedulePlayerTask(event.getPlayer());
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        ScheduledTask task = playerBoundaryTasks.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        combatTagExpiryMs.remove(uuid);
        lastWarningMs.remove(uuid);
        shownWalls.remove(uuid);
    }

    private void schedulePlayerTask(Player player) {
        UUID uuid = player.getUniqueId();
        ScheduledTask existing = playerBoundaryTasks.remove(uuid);
        if (existing != null) {
            existing.cancel();
        }

        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, scheduled -> {
            if (!player.isOnline()) {
                return;
            }
            tickPlayerBoundaryAndCombat(player);
        }, null, 4L, 4L);

        if (task != null) {
            playerBoundaryTasks.put(uuid, task);
        }
    }

    private void tickPlayerBoundaryAndCombat(Player player) {
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long expiry = combatTagExpiryMs.get(uuid);

        boolean inCombat = false;
        if (expiry != null) {
            long remainingMs = expiry - now;
            if (remainingMs > 0) {
                inCombat = true;
                double secs = Math.ceil(remainingMs / 100.0) / 10.0;
                Component bar = plugin.parseMiniMessage(
                        "<#FF2222>⚔ " + GlotianCorePlugin.toSmallCaps("Combat Tagged")
                                + " <dark_gray>| <#FFAAAA>" + String.format("%.1fs", secs)
                );
                player.sendActionBar(bar);
            } else {
                combatTagExpiryMs.remove(uuid);
                player.sendActionBar(plugin.parseMiniMessage(
                        "<#00FF55>✔ " + GlotianCorePlugin.toSmallCaps("Combat Tag Expired")
                ));
            }
        }

        if (!inCombat && plugin.getClusterSocialAndCommands() != null
                && plugin.getClusterSocialAndCommands().isDebugEnabled(uuid)) {
            plugin.getClusterSocialAndCommands().sendDebugActionBar(player);
        }

        Location loc = player.getLocation();
        if (loc.getWorld() != null && !player.hasPermission(PERM_MAINT_BYPASS)) {
            String regionShard = plugin.getGridManager().resolveRegionShard(loc);
            if (regionShard != null && !regionShard.equalsIgnoreCase(plugin.getShardId())
                    && (plugin.getGridManager().isMaintenance(regionShard) || !plugin.getGridManager().isShardOnline(regionShard))) {
                updateWall(player, Map.of());
                plugin.getAtomicTransferEngine().evacuatePlayerToSafeTerritory(player, regionShard);
                return;
            }
        }

        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(loc);
        if (!probe.nearSeam() || probe.distanceToSeam() > renderDistance) {
            updateWall(player, Map.of());
            return;
        }

        boolean red = isBoundaryRed(player, probe.neighborShardId());
        renderVerticalSeamGrid(player, loc, probe, red);
        updateWall(player, woolWall && probe.distanceToSeam() <= woolDistance
                ? buildWall(loc, probe, red)
                : Map.of());
    }

    private Map<Location, Material> buildWall(Location loc, GridManager.SeamProbe probe, boolean red) {
        Map<Location, Material> wall = new HashMap<>();
        Material wool = red ? Material.RED_WOOL : Material.LIME_WOOL;
        boolean alongZ = probe.axis() == GridManager.SeamProbe.Axis.X;
        int across = (int) Math.floor(probe.seamCoordinate() - probe.outwardNormal() * 0.5);
        int center = (int) Math.floor(alongZ ? loc.getZ() : loc.getX());
        int baseY = loc.getBlockY() + (red ? 0 : 3);

        for (int along = center - 6; along <= center + 6; along++) {
            if (Math.floorMod(along, 2) != 0) {
                continue;
            }
            for (int y = baseY; y <= baseY + 4; y += 2) {
                Location spot = new Location(loc.getWorld(),
                        alongZ ? across : along, y, alongZ ? along : across);
                if (Bukkit.isOwnedByCurrentRegion(spot)
                        && spot.getWorld().isChunkLoaded(spot.getBlockX() >> 4, spot.getBlockZ() >> 4)
                        && spot.getBlock().getType().isAir()) {
                    wall.put(spot, wool);
                }
            }
        }
        return wall;
    }

    private void updateWall(Player player, Map<Location, Material> wall) {
        Map<Location, Material> old = shownWalls.getOrDefault(player.getUniqueId(), Map.of());

        for (Location spot : old.keySet()) {
            if (!wall.containsKey(spot) && spot.getWorld().equals(player.getWorld())
                    && Bukkit.isOwnedByCurrentRegion(spot)) {
                BlockData real = spot.getBlock().getBlockData();
                player.sendBlockChange(spot, real);
            }
        }
        wall.forEach((spot, material) -> {
            if (old.get(spot) != material) {
                player.sendBlockChange(spot, material.createBlockData());
            }
        });

        if (wall.isEmpty()) {
            shownWalls.remove(player.getUniqueId());
        } else {
            shownWalls.put(player.getUniqueId(), wall);
        }
    }

    private void renderVerticalSeamGrid(Player player, Location loc, GridManager.SeamProbe probe, boolean red) {
        Particle.DustOptions dust = new Particle.DustOptions(red ? redColor : greenColor, 1.35f);

        int baseY = (int) Math.floor(loc.getY()) - 4;
        int maxY = baseY + 10;
        double seam = probe.seamCoordinate();

        if (probe.axis() == GridManager.SeamProbe.Axis.X) {
            double centerZ = Math.floor(loc.getZ());
            for (double z = centerZ - 8.0; z <= centerZ + 8.0; z += 2.0) {
                for (int y = baseY; y <= maxY; y += 2) {
                    player.spawnParticle(Particle.DUST, seam, y + 0.5, z + 0.5, 1, 0.0, 0.0, 0.0, 0.0, dust);
                }
            }
        } else {
            double centerX = Math.floor(loc.getX());
            for (double x = centerX - 8.0; x <= centerX + 8.0; x += 2.0) {
                for (int y = baseY; y <= maxY; y += 2) {
                    player.spawnParticle(Particle.DUST, x + 0.5, y + 0.5, seam, 1, 0.0, 0.0, 0.0, 0.0, dust);
                }
            }
        }
    }

    public boolean isCombatTagged(UUID uuid) {
        Long expiry = combatTagExpiryMs.get(uuid);
        if (expiry == null) {
            return false;
        }
        if (System.currentTimeMillis() >= expiry) {
            combatTagExpiryMs.remove(uuid);
            return false;
        }
        return true;
    }

    public void tagPlayer(Player player) {
        if (player.hasPermission("glotian.bypass.combat")) {
            return;
        }
        combatTagExpiryMs.put(player.getUniqueId(), System.currentTimeMillis() + combatDurationMs);
    }

    public boolean isBoundaryRed(Player player, String neighborShardId) {
        if (isCombatTagged(player.getUniqueId())) {
            return true;
        }
        if (neighborShardId == null) {
            return true;
        }
        if (plugin.getGridManager().isMaintenance(neighborShardId)) {
            return !player.hasPermission(PERM_MAINT_BYPASS);
        }
        return !plugin.getGridManager().isShardHealthyAndOpen(neighborShardId);
    }

    public boolean shouldBlockSeamCrossing(Player player, Location to) {
        if (isCombatTagged(player.getUniqueId())) {
            return true;
        }

        String targetShard = plugin.getGridManager().getRegionAt(to.getWorld().getName(), to.getX(), to.getZ())
                .map(GridManager.GridRegion::shardId)
                .orElse(null);

        if (targetShard == null) {
            GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(to);
            if (probe.nearSeam()) {
                targetShard = probe.neighborShardId();
            }
        }

        if (targetShard == null || targetShard.equalsIgnoreCase(plugin.getShardId())) {
            return false;
        }

        if (plugin.getGridManager().isMaintenance(targetShard)) {
            if (player.hasPermission(PERM_MAINT_BYPASS) && plugin.getGridManager().isShardOnline(targetShard)) {
                return false;
            }
            return true;
        }

        return !plugin.getGridManager().isShardHealthyAndOpen(targetShard);
    }

    public void applyRedWallPushback(Player player, Location safeFrom) {
        applyRedWallPushback(player, safeFrom, null);
    }

    public void applyRedWallPushback(Player player, Location safeFrom, String explicitTargetShard) {
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(safeFrom);
        Vector launch;
        if (probe.nearSeam()) {
            double norm = probe.outwardNormal();
            launch = probe.axis() == GridManager.SeamProbe.Axis.X
                    ? new Vector(norm * 2.3, 0.45, 0.0)
                    : new Vector(0.0, 0.45, norm * 2.3);
        } else {
            Vector dir = safeFrom.getDirection().multiply(-2.3);
            dir.setY(0.45);
            launch = dir;
        }

        player.setVelocity(launch);

        long now = System.currentTimeMillis();
        Long lastWarn = lastWarningMs.get(player.getUniqueId());
        if (lastWarn == null || (now - lastWarn) > 850L) {
            lastWarningMs.put(player.getUniqueId(), now);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1.0f, 0.6f);

            String neighbor = explicitTargetShard;
            if (neighbor == null && probe.nearSeam()) {
                neighbor = probe.neighborShardId();
            }
            if (neighbor == null) {
                neighbor = plugin.getGridManager().resolveRegionShard(safeFrom);
            }

            String reason;
            if (isCombatTagged(player.getUniqueId())) {
                reason = "ᴄᴏᴍʙᴀᴛ ᴛᴀɢɢᴇᴅ — sʜᴀʀᴅ ʙᴏʀᴅᴇʀ ʟᴏᴄᴋᴇᴅ";
            } else if (neighbor != null && !neighbor.equalsIgnoreCase(plugin.getShardId())
                    && plugin.getGridManager().isMaintenance(neighbor)) {
                reason = MSG_MAINTENANCE;
            } else {
                reason = GlotianCorePlugin.toSmallCaps("Neighbor Shard Offline Or Full");
            }

            player.sendActionBar(plugin.parseMiniMessage("<#FF2222>" + reason));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }

        Entity damager = event.getDamager();
        if (damager instanceof Player attacker && !attacker.getUniqueId().equals(victim.getUniqueId())) {
            tagPlayer(victim);
            tagPlayer(attacker);
            return;
        }

        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            if (!shooter.getUniqueId().equals(victim.getUniqueId())) {
                tagPlayer(victim);
                tagPlayer(shooter);
            }
            return;
        }

        if (damager instanceof EnderCrystal) {
            tagPlayer(victim);
            return;
        }

        if (damager instanceof TNTPrimed tnt && tnt.getSource() instanceof Player igniter) {
            tagPlayer(victim);
            if (!igniter.getUniqueId().equals(victim.getUniqueId())) {
                tagPlayer(igniter);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamageByBlock(EntityDamageByBlockEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        Block damagerBlock = event.getDamager();
        if (damagerBlock != null && damagerBlock.getType() == Material.RESPAWN_ANCHOR) {
            tagPlayer(victim);
        } else if (event.getDamagerBlockState() != null
                && event.getDamagerBlockState().getType() == Material.RESPAWN_ANCHOR) {
            tagPlayer(victim);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleportAcrossSeam(PlayerTeleportEvent event) {
        PlayerTeleportEvent.TeleportCause cause = event.getCause();
        if (cause != PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                && cause != PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to != null && plugin.getGridManager().crossesSeam(from, to)) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(plugin.parseMiniMessage(
                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Teleportation across shard seams is blocked.")
            ));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onWindChargeHitNearSeam(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof WindCharge charge)) {
            return;
        }
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(charge.getLocation());
        if (probe.nearSeam() && probe.distanceToSeam() <= 6.0) {
            event.setCancelled(true);
            charge.remove();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onWindChargeExplodeNearSeam(EntityExplodeEvent event) {
        if (event.getEntity() instanceof WindCharge charge) {
            GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(charge.getLocation());
            if (probe.nearSeam() && probe.distanceToSeam() <= 6.0) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRiptideInteractNearSeam(PlayerInteractEvent event) {
        ItemStack item = event.getItem();
        if (item == null || item.getType() != Material.TRIDENT) {
            return;
        }
        if (!item.containsEnchantment(Enchantment.RIPTIDE)) {
            return;
        }
        Player player = event.getPlayer();
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(player.getLocation());
        if (probe.nearSeam() && probe.distanceToSeam() <= 12.0) {
            event.setCancelled(true);
            player.sendActionBar(plugin.parseMiniMessage(
                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Riptide blocked near shard seam.")
            ));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRiptideLaunch(PlayerRiptideEvent event) {
        Player player = event.getPlayer();
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(player.getLocation());
        if (probe.nearSeam() && probe.distanceToSeam() <= 14.0) {
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline()) {
                    applyRedWallPushback(player, player.getLocation());
                }
            }, null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonExtendAcrossSeam(BlockPistonExtendEvent event) {
        Block piston = event.getBlock();
        Location origin = piston.getLocation();
        var dir = event.getDirection();

        Location headDest = piston.getRelative(dir).getLocation();
        if (plugin.getGridManager().crossesSeam(origin, headDest)) {
            event.setCancelled(true);
            return;
        }
        List<Block> blocks = event.getBlocks();
        for (Block moved : blocks) {
            Location dest = moved.getRelative(dir).getLocation();
            if (plugin.getGridManager().crossesSeam(moved.getLocation(), dest)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonRetractAcrossSeam(BlockPistonRetractEvent event) {
        var dir = event.getDirection();
        for (Block moved : event.getBlocks()) {
            Location dest = moved.getRelative(dir).getLocation();
            if (plugin.getGridManager().crossesSeam(moved.getLocation(), dest)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onContainerOpenNearSeamDuringLock(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        Location invLoc = event.getInventory().getLocation();
        if (invLoc == null) {
            return;
        }
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(invLoc);
        if (!probe.nearSeam() || probe.distanceToSeam() > containerLockDistance) {
            return;
        }

        if (plugin.getAtomicTransferEngine().isTransferLocked(player.getUniqueId())) {
            event.setCancelled(true);
            player.sendMessage(plugin.parseMiniMessage(
                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Containers near seam are locked during transfer.")
            ));
        }
    }

    private Color parseHexColor(String hex, Color fallback) {
        try {
            String clean = hex.startsWith("#") ? hex.substring(1) : hex;
            int rgb = Integer.parseInt(clean, 16);
            return Color.fromRGB((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
        } catch (Exception ex) {
            return fallback;
        }
    }
}
