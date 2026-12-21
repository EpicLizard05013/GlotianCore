package dev.glotian.core.seam;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerAcknowledgeBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import java.util.Optional;

public final class SeamPacketInterceptor extends PacketListenerAbstract {

    private final GlotianCorePlugin plugin;

    public SeamPacketInterceptor(GlotianCorePlugin plugin) {
        super(PacketListenerPriority.LOWEST);
        this.plugin = plugin;
    }

    public void register() {
        PacketEvents.getAPI().getEventManager().registerListener(this);
    }

    public void unregister() {
        PacketEvents.getAPI().getEventManager().unregisterListener(this);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        Player player = (Player) event.getPlayer();
        if (player == null) {
            return;
        }

        // ---------------------------------------------------------------------
        // 1. Intercept Client-Side Digging Packets (Zero Breaking / Chipping)
        // ---------------------------------------------------------------------
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            WrapperPlayClientPlayerDigging dig = new WrapperPlayClientPlayerDigging(event);
            DiggingAction action = dig.getAction();

            if (action == DiggingAction.START_DIGGING
                    || action == DiggingAction.FINISHED_DIGGING
                    || action == DiggingAction.CANCELLED_DIGGING) {

                Vector3i pos = dig.getBlockPosition();
                if (isOutsideOwnShard(player.getWorld(), pos.getX(), pos.getZ())) {
                    // Drop packet at network level: server logic never sees digging
                    event.setCancelled(true);

                    // Acknowledge sequence to silence client prediction
                    WrapperPlayServerAcknowledgeBlockChange ack =
                            new WrapperPlayServerAcknowledgeBlockChange(dig.getSequence());
                    PacketEvents.getAPI().getPlayerManager().sendPacket(player, ack);

                    // Resend exact block state so client immediately stops animation
                    resyncBlockToClient(player, pos);
                }
            }
            return;
        }

        // ---------------------------------------------------------------------
        // 2. Intercept Client-Side Placement / Use Item Packets
        // ---------------------------------------------------------------------
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            WrapperPlayClientPlayerBlockPlacement place = new WrapperPlayClientPlayerBlockPlacement(event);
            Vector3i pos = place.getBlockPosition();

            // Calculate where the placed block would end up based on face clicked
            int targetX = pos.getX();
            int targetZ = pos.getZ();
            int targetY = pos.getY();

            switch (place.getFace()) {
                case DOWN -> targetY--;
                case UP -> targetY++;
                case NORTH -> targetZ--;
                case SOUTH -> targetZ++;
                case WEST -> targetX--;
                case EAST -> targetX++;
                default -> {}
            }

            if (isOutsideOwnShard(player.getWorld(), pos.getX(), pos.getZ())
                    || isOutsideOwnShard(player.getWorld(), targetX, targetZ)) {

                event.setCancelled(true);

                WrapperPlayServerAcknowledgeBlockChange ack =
                        new WrapperPlayServerAcknowledgeBlockChange(place.getSequence());
                PacketEvents.getAPI().getPlayerManager().sendPacket(player, ack);

                resyncBlockToClient(player, pos);
                resyncBlockToClient(player, new Vector3i(targetX, targetY, targetZ));
            }
        }
    }

    private boolean isOutsideOwnShard(World world, int x, int z) {
        if (world == null) {
            return false;
        }
        Optional<GridManager.GridRegion> own = plugin.getGridManager().getOwnRegion(world.getName());
        return own.map(r -> !r.contains(x, z)).orElse(false);
    }

    private void resyncBlockToClient(Player player, Vector3i pos) {
        Location loc = new Location(player.getWorld(), pos.getX(), pos.getY(), pos.getZ());
        Bukkit.getRegionScheduler().run(plugin, loc, scheduledTask -> {
            if (!player.isOnline()) {
                return;
            }
            Block block = player.getWorld().getBlockAt(pos.getX(), pos.getY(), pos.getZ());
            int globalId = SpigotConversionUtil.fromBukkitBlockData(block.getBlockData()).getGlobalId();

            WrapperPlayServerBlockChange blockChange = new WrapperPlayServerBlockChange(pos, globalId);
            PacketEvents.getAPI().getPlayerManager().sendPacket(player, blockChange);
        });
    }
}
