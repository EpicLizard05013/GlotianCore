package dev.glotian.core.mirror;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityExplodeEvent;

import java.util.ArrayList;
import java.util.List;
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

    private boolean isWithinBorderMirrorRange(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return false;
        }
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(loc);
        return probe.nearSeam() && probe.distanceToSeam() <= mirrorRange;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        if (!isWithinBorderMirrorRange(block.getLocation())) {
            return;
        }
        publishSingle(block.getLocation(), block.getBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (!isWithinBorderMirrorRange(block.getLocation())) {
            return;
        }
        publishSingle(block.getLocation(), Material.AIR.createBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        Block block = event.getBlock();
        if (!isWithinBorderMirrorRange(block.getLocation())) {
            return;
        }
        publishSingle(block.getLocation(), Material.AIR.createBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent event) {
        Block block = event.getBlock();
        if (!isWithinBorderMirrorRange(block.getLocation())) {
            return;
        }
        publishSingle(block.getLocation(), Material.AIR.createBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) {
        Block toBlock = event.getToBlock();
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
        publishExplosionBatch(event.getBlock().getWorld(), event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        publishExplosionBatch(event.getLocation().getWorld(), event.blockList());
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

        if (packet == null || plugin.getShardId().equals(packet.sourceShard()) || packet.changes() == null) {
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
