package dev.glotian.core.mirror;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;

public final class BorderBlockMirror implements Listener {

    public record BlockChange(int x, int y, int z, String blockData) {
    }

    public record BlockDeltaPacket(
            String sourceShard,
            String worldName,
            List<BlockChange> changes
    ) {
    }

    private final GlotianCorePlugin plugin;
    private double mirrorRange;

    public BorderBlockMirror(GlotianCorePlugin plugin) {
        this.plugin = plugin;
        this.mirrorRange = plugin.getConfig().getDouble("seam.border-mirror-range-blocks", 256.0);
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void shutdown() {
    }

    /**
     * Checks if a block's coordinates strictly belong to this server's shard jurisdiction.
     */
    public boolean isBlockInsideOwnShard(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return false;
        }
        Optional<GridManager.GridRegion> own = plugin.getGridManager().getOwnRegion(loc.getWorld().getName());
        return own.map(gridRegion -> gridRegion.contains(loc.getBlockX(), loc.getBlockZ())).orElse(true);
    }

    private boolean isWithinBorderMirrorRange(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return false;
        }
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(loc);
        return probe.nearSeam() && probe.distanceToSeam() <= mirrorRange;
    }

    // -------------------------------------------------------------------------
    // ANTI-EXPLOIT: Block Breaking / Placing Across Seams
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreakAcrossSeam(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (!isBlockInsideOwnShard(block.getLocation())) {
            event.setCancelled(true);
            Player player = event.getPlayer();
            player.sendActionBar(plugin.parseMiniMessage(
                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("You cannot break blocks across the shard border.")
            ));
            return;
        }

        // If it's valid and inside our shard, publish to mirror
        if (isWithinBorderMirrorRange(block.getLocation())) {
            publishSingle(block.getLocation(), Material.AIR.createBlockData().getAsString());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockPlaceAcrossSeam(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (!isBlockInsideOwnShard(placed.getLocation())) {
            event.setCancelled(true);
            Player player = event.getPlayer();
            player.sendActionBar(plugin.parseMiniMessage(
                    "<#FF2222>" + GlotianCorePlugin.toSmallCaps("You cannot place blocks across the shard border.")
            ));
            return;
        }

        if (isWithinBorderMirrorRange(placed.getLocation())) {
            publishSingle(placed.getLocation(), placed.getBlockData().getAsString());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockDamageAcrossSeam(BlockDamageEvent event) {
        if (!isBlockInsideOwnShard(event.getBlock().getLocation())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerInteractAcrossSeam(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK && event.getAction() != Action.LEFT_CLICK_BLOCK) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null) {
            return;
        }

        // Prevent interacting with chests/doors/anchors or placing buckets across the seam
        if (!isBlockInsideOwnShard(clicked.getLocation())) {
            event.setCancelled(true);
            return;
        }

        // Prevent placing against a border block where the placed block ends up across the border
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK && event.getBlockFace() != null) {
            Block placedTarget = clicked.getRelative(event.getBlockFace());
            if (!isBlockInsideOwnShard(placedTarget.getLocation())) {
                event.setCancelled(true);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Environmental & Explosion Seam Mirroring
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        Block block = event.getBlock();
        if (!isBlockInsideOwnShard(block.getLocation())) {
            event.setCancelled(true);
            return;
        }
        if (isWithinBorderMirrorRange(block.getLocation())) {
            publishSingle(block.getLocation(), Material.AIR.createBlockData().getAsString());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent event) {
        Block block = event.getBlock();
        if (!isBlockInsideOwnShard(block.getLocation())) {
            event.setCancelled(true);
            return;
        }
        if (isWithinBorderMirrorRange(block.getLocation())) {
            publishSingle(block.getLocation(), Material.AIR.createBlockData().getAsString());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) {
        Block toBlock = event.getToBlock();
        // Disallow fluid flow from crossing over into neighbor shard bounds
        if (!isBlockInsideOwnShard(toBlock.getLocation())) {
            event.setCancelled(true);
            return;
        }
        if (!isWithinBorderMirrorRange(toBlock.getLocation())) {
            return;
        }
        Block source = event.getBlock();
        if (source.isLiquid()) {
            publishSingle(toBlock.getLocation(), source.getBlockData().getAsString());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        filterExplosionBlocks(event.blockList());
        publishExplosionBatch(event.getBlock().getWorld(), event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        filterExplosionBlocks(event.blockList());
        publishExplosionBatch(event.getLocation().getWorld(), event.blockList());
    }

    /**
     * Prevents explosions from removing blocks on the other side of the seam line.
     */
    private void filterExplosionBlocks(List<Block> blocks) {
        Iterator<Block> it = blocks.iterator();
        while (it.hasNext()) {
            Block b = it.next();
            if (!isBlockInsideOwnShard(b.getLocation())) {
                it.remove();
            }
        }
    }

    private void publishSingle(Location loc, String blockDataStr) {
        BlockDeltaPacket packet = new BlockDeltaPacket(
                plugin.getShardId(),
                loc.getWorld().getName(),
                List.of(new BlockChange(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), blockDataStr))
        );
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_BLOCKS, plugin.getGson().toJson(packet));
    }

    private void publishExplosionBatch(World world, List<Block> blocks) {
        if (world == null || blocks.isEmpty()) {
            return;
        }
        String air = Material.AIR.createBlockData().getAsString();
        List<BlockChange> changes = new ArrayList<>();
        for (Block b : blocks) {
            if (isWithinBorderMirrorRange(b.getLocation())) {
                changes.add(new BlockChange(b.getX(), b.getY(), b.getZ(), air));
            }
        }
        if (changes.isEmpty()) {
            return;
        }
        BlockDeltaPacket packet = new BlockDeltaPacket(plugin.getShardId(), world.getName(), changes);
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_BLOCKS, plugin.getGson().toJson(packet));
    }

    public void handleIncomingDelta(String json) {
        final BlockDeltaPacket packet;
        try {
            packet = plugin.getGson().fromJson(json, BlockDeltaPacket.class);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Invalid block delta packet received", ex);
            return;
        }

        if (packet == null || plugin.getShardId().equalsIgnoreCase(packet.sourceShard()) || packet.changes() == null) {
            return;
        }

        World world = Bukkit.getWorld(packet.worldName());
        if (world == null) {
            return;
        }

        for (BlockChange change : packet.changes()) {
            Location targetLoc = new Location(world, change.x(), change.y(), change.z());
            if (!isWithinBorderMirrorRange(targetLoc)) {
                continue;
            }

            // Folia Region Scheduler: update the mirrored buffer blocks on the neighboring shard thread
            Bukkit.getRegionScheduler().run(plugin, targetLoc, scheduledTask -> {
                try {
                    BlockData data = Bukkit.createBlockData(change.blockData());
                    world.getBlockAt(change.x(), change.y(), change.z()).setBlockData(data, false);
                } catch (Exception ex) {
                    plugin.getLogger().log(Level.WARNING, "Failed to apply mirrored BlockData: " + change.blockData(), ex);
                }
            });
        }
    }
}
