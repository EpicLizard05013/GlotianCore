package dev.glotian.core.social;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.ghost.PacketEventsGhostMirror;
import dev.glotian.core.grid.GridManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class ClusterSocialAndCommands implements Listener {

    private static final class ShardGuiHolder implements InventoryHolder {
        private final Map<Integer, String> slotToShard = new ConcurrentHashMap<>();
        private Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }

        void setInventory(Inventory inv) {
            this.inventory = inv;
        }
    }

    private final GlotianCorePlugin plugin;
    private final Set<UUID> debugHudPlayers = ConcurrentHashMap.newKeySet();
    private ScheduledTask debugTask;

    public ClusterSocialAndCommands(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        registerCommands();

        this.debugTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> tickDebugHud(),
                250L,
                250L,
                TimeUnit.MILLISECONDS
        );
    }

    public void shutdown() {
        if (debugTask != null) {
            debugTask.cancel();
        }
        debugHudPlayers.clear();
    }

    private void registerCommands() {
        // Main Cluster Command: /glotian, /goliath, /goltian
        plugin.registerCommand(new GlotianCommand("glotian", "GlotianCore cluster manager", List.of("goliath", "goltian"), "glotian.admin", (sender, label, args) -> {
            if (args.length > 0) {
                String sub = args[0].toLowerCase(Locale.ROOT);

                if (sub.equals("reload")) {
                    plugin.reloadConfig();
                    plugin.getGridManager().loadGridConfig();
                    plugin.getSeamBoundaryEngine().reloadSettings();
                    sender.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("GlotianCore configuration reloaded.")));
                    return true;
                }

                if (sub.equals("maintenance")) {
                    if (args.length < 2) {
                        sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /") + label + " maintenance <shard-id>"));
                        return true;
                    }
                    String targetShard = args[1].toLowerCase(Locale.ROOT);
                    boolean state = plugin.getGridManager().toggleMaintenance(targetShard);
                    sender.sendMessage(plugin.parseMiniMessage(
                            "<yellow>" + GlotianCorePlugin.toSmallCaps("Shard '") + targetShard + "' "
                                    + (state
                                    ? "<#FF2222>" + GlotianCorePlugin.toSmallCaps("is now in MAINTENANCE MODE (Border locked red).")
                                    : "<#00FF55>" + GlotianCorePlugin.toSmallCaps("is now ACTIVE (Border unlocked)."))
                    ));
                    return true;
                }

                if (sub.equals("test")) {
                    String targetShard = (args.length > 1) ? args[1].toLowerCase(Locale.ROOT) : plugin.getShardId().toLowerCase(Locale.ROOT);
                    runDiagnosticTest(sender, targetShard);
                    return true;
                }

                if (sub.equals("debug") && sender instanceof Player player) {
                    UUID id = player.getUniqueId();
                    if (debugHudPlayers.remove(id)) {
                        player.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Glotian Debug HUD Disabled")));
                    } else {
                        debugHudPlayers.add(id);
                        player.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Glotian Debug HUD Enabled")));
                    }
                    return true;
                }
            }

            sender.sendMessage(plugin.parseMiniMessage(
                    "<#00FF55>" + GlotianCorePlugin.toSmallCaps("GlotianCore Cluster Engine") + " <gray>[" + plugin.getShardId() + "]\n"
                            + "<gray>• <white>/" + label + " reload <gray>— Reload spatial configuration\n"
                            + "<gray>• <white>/" + label + " maintenance <shard> <gray>— Lock/unlock shard for maintenance\n"
                            + "<gray>• <white>/" + label + " test <shard> <gray>— Test Redis link & heartbeat\n"
                            + "<gray>• <white>/" + label + " debug <gray>— Toggle live boundary actionbar HUD"
            ));
            return true;
        }));

        // /shard & /shards GUI
        plugin.registerCommand(new GlotianCommand("shard", "Open the Glotian shard cluster GUI", List.of("shards"), "glotian.shards.gui", (sender, label, args) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Players only.");
                return true;
            }
            openShardGui(player);
            return true;
        }));
    }

    private void runDiagnosticTest(CommandSender sender, String targetShard) {
        sender.sendMessage(plugin.parseMiniMessage("<yellow>" + GlotianCorePlugin.toSmallCaps("Pinging Redis cluster for shard '") + targetShard + "'..."));

        long start = System.nanoTime();
        plugin.getRedisAsync().get(GridManager.HEARTBEAT_KEY_PREFIX + targetShard).thenAccept(rawJson -> {
            long ping = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);

            if (rawJson == null) {
                sender.sendMessage(plugin.parseMiniMessage(
                        "<#FF2222>✖ " + GlotianCorePlugin.toSmallCaps("Heartbeat MISSING for shard '") + targetShard + "'!\n"
                                + "<gray>• Key checked: <white>" + GridManager.HEARTBEAT_KEY_PREFIX + targetShard + "\n"
                                + "<gray>• Reason: Shard is offline or shard.id does not match config.yml."
                ));
                return;
            }

            GridManager.ShardHeartbeat hb = plugin.getGson().fromJson(rawJson, GridManager.ShardHeartbeat.class);
            long ageMs = System.currentTimeMillis() - hb.timestampMs();
            boolean maint = plugin.getGridManager().isMaintenance(targetShard);

            sender.sendMessage(plugin.parseMiniMessage(
                    "<#00FF55>✔ " + GlotianCorePlugin.toSmallCaps("Shard '") + targetShard + "' " + GlotianCorePlugin.toSmallCaps("is ONLINE & REGISTERED") + "!\n"
                            + "<gray>• Redis Ping: <#00FF55>" + ping + "ms\n"
                            + "<gray>• Maintenance Mode: " + (maint ? "<#FF2222>ENABLED" : "<#00FF55>DISABLED") + "\n"
                            + "<gray>• Heartbeat Age: <white>" + ageMs + "ms ago\n"
                            + "<gray>• Players: <white>" + hb.playerCount() + "/" + hb.maxPlayers() + "\n"
                            + "<gray>• Regional TPS: <#00FF55>" + String.format("%.2f", hb.tps()) + " <dark_gray>| <gray>MSPT: <aqua>" + String.format("%.2fms", hb.mspt())
            ));
        }).exceptionally(ex -> {
            sender.sendMessage(plugin.parseMiniMessage("<#FF2222>Redis Error: " + ex.getMessage()));
            return null;
        });
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        debugHudPlayers.remove(event.getPlayer().getUniqueId());
    }

    public boolean isDebugEnabled(UUID uuid) {
        return debugHudPlayers.contains(uuid);
    }

    private void tickDebugHud() {
        for (UUID uuid : debugHudPlayers) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) {
                continue;
            }
            if (plugin.getSeamBoundaryEngine().isCombatTagged(uuid)) {
                continue;
            }
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline() && !plugin.getSeamBoundaryEngine().isCombatTagged(uuid)) {
                    sendDebugActionBar(player);
                }
            }, null);
        }
    }

    public void sendDebugActionBar(Player player) {
        GridManager.SeamProbe probe = plugin.getGridManager().probeNearestSeam(player.getLocation());
        String distText = probe.nearSeam() ? String.format("%.1fᴍ", probe.distanceToSeam()) : ">256ᴍ";
        long redisMs = plugin.getRedisPingMs();
        int ghosts = plugin.getPacketEventsGhostMirror().getActiveGhostCountForViewer(player.getUniqueId());

        String text = "<gradient:#00FF55:#00AAFF>" + GlotianCorePlugin.toSmallCaps("Shard")
                + ": " + GlotianCorePlugin.toSmallCaps(plugin.getShardId()) + "</gradient>"
                + " <dark_gray>| <gray>" + GlotianCorePlugin.toSmallCaps("Seam") + ": <white>" + distText
                + " <dark_gray>| <gray>" + GlotianCorePlugin.toSmallCaps("Redis") + ": <#00FF55>" + redisMs + "ᴍs"
                + " <dark_gray>| <gray>" + GlotianCorePlugin.toSmallCaps("Ghosts") + ": <aqua>" + ghosts;

        player.sendActionBar(plugin.parseMiniMessage(text));
    }

    public void openShardGui(Player player) {
        ShardGuiHolder holder = new ShardGuiHolder();
        Inventory gui = Bukkit.createInventory(
                holder,
                27,
                plugin.parseMiniMessage("<gradient:#00FF55:#00AAFF>" + GlotianCorePlugin.toSmallCaps("Glotian Cluster Shards") + "</gradient>")
        );
        holder.setInventory(gui);

        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        fillerMeta.displayName(Component.text(" "));
        filler.setItemMeta(fillerMeta);
        for (int i = 0; i < 27; i++) {
            gui.setItem(i, filler);
        }

        List<String> shards = new ArrayList<>(plugin.getGridManager().getConfiguredShardIds());
        var statuses = plugin.getGridManager().getShardStatuses();
        long ttlMs = plugin.getGridManager().getHeartbeatTtlMs();
        long now = System.currentTimeMillis();

        int[] centerSlots = {10, 12, 14, 16, 11, 13, 15, 19, 21, 23, 25};
        int idx = 0;

        for (String shardId : shards) {
            if (idx >= centerSlots.length) break;
            int slot = centerSlots[idx++];

            String sid = shardId.toLowerCase(Locale.ROOT);
            GridManager.ShardHeartbeat hb = statuses.get(sid);
            boolean maint = plugin.getGridManager().isMaintenance(sid);
            boolean healthy = (sid.equalsIgnoreCase(plugin.getShardId()) || (hb != null && hb.isHealthy(now, ttlMs))) && !maint;
            boolean current = sid.equalsIgnoreCase(plugin.getShardId());

            Optional<GridManager.GridRegion> regionOpt = plugin.getGridManager().getRegionsForWorld(player.getWorld().getName())
                    .stream().filter(r -> r.shardId().equalsIgnoreCase(sid)).findFirst();

            Material mat = current ? Material.LIME_CONCRETE : (healthy ? Material.LIGHT_BLUE_CONCRETE : Material.RED_CONCRETE);
            ItemStack item = new ItemStack(mat);
            ItemMeta meta = item.getItemMeta();

            String titleColor = current ? "<#00FF55>" : (healthy ? "<#55FFFF>" : "<#FF2222>");
            meta.displayName(plugin.parseMiniMessage(titleColor + GlotianCorePlugin.toSmallCaps(shardId)
                    + (current ? " <dark_gray>(<#00FF55>" + GlotianCorePlugin.toSmallCaps("Current") + "<dark_gray>)" : "")));

            List<Component> lore = new ArrayList<>();
            if (maint) {
                lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("Status") + ": <#FF2222>" + GlotianCorePlugin.toSmallCaps("Maintenance")));
            } else {
                lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("Status") + ": "
                        + (healthy ? "<#00FF55>" + GlotianCorePlugin.toSmallCaps("Online") : "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Offline"))));
            }

            if (hb != null) {
                lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("Players") + ": <white>"
                        + hb.playerCount() + "<dark_gray>/<white>" + hb.maxPlayers()));
                lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("TPS") + ": <#00FF55>"
                        + String.format("%.2f", hb.tps()) + " <dark_gray>| <gray>" + GlotianCorePlugin.toSmallCaps("MSPT") + ": <aqua>"
                        + String.format("%.2fᴍs", hb.mspt())));
            }

            if (regionOpt.isPresent()) {
                var r = regionOpt.get();
                lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("Bounds X") + ": <white>"
                        + (long) r.minX() + " <gray>→ <white>" + (long) r.maxX()));
                lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("Bounds Z") + ": <white>"
                        + (long) r.minZ() + " <gray>→ <white>" + (long) r.maxZ()));
            }

            lore.add(Component.empty());
            lore.add(plugin.parseMiniMessage(current
                    ? "<#00FF55>" + GlotianCorePlugin.toSmallCaps("You are connected here")
                    : (healthy
                    ? "<yellow>" + GlotianCorePlugin.toSmallCaps("Click to transfer to this shard")
                    : "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Shard unavailable"))));

            meta.lore(lore);
            item.setItemMeta(meta);

            gui.setItem(slot, item);
            holder.slotToShard.put(slot, sid);
        }

        player.openInventory(gui);
    }

    @EventHandler
    public void onShardGuiClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof ShardGuiHolder holder)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        String clickedShard = holder.slotToShard.get(event.getRawSlot());
        if (clickedShard == null || clickedShard.equalsIgnoreCase(plugin.getShardId())) {
            return;
        }

        if (!plugin.getGridManager().isShardHealthyAndOpen(clickedShard)) {
            player.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Target shard is offline, full, or in maintenance.")));
            return;
        }

        if (plugin.getSeamBoundaryEngine().isCombatTagged(player.getUniqueId())) {
            player.sendMessage(plugin.parseMiniMessage("<#FF2222>ᴄᴏᴍʙᴀᴛ ᴛᴀɢɢᴇᴅ — sʜᴀʀᴅ ʙᴏʀᴅᴇʀ ʟᴏᴄᴋᴇᴅ"));
            return;
        }

        player.closeInventory();
        Location cur = player.getLocation();
        Optional<GridManager.GridRegion> regionOpt = plugin.getGridManager().getRegionsForWorld(cur.getWorld().getName())
                .stream().filter(r -> r.shardId().equalsIgnoreCase(clickedShard)).findFirst();

        Location dest = cur.clone();
        if (regionOpt.isPresent()) {
            var r = regionOpt.get();
            double safeX = Math.max(r.minX() + 32.0, Math.min(r.maxX() - 32.0, cur.getX()));
            double safeZ = Math.max(r.minZ() + 32.0, Math.min(r.maxZ() - 32.0, cur.getZ()));
            dest.setX(safeX);
            dest.setZ(safeZ);
        }

        plugin.getAtomicTransferEngine().initiateAtomicTransfer(player, dest, clickedShard);
    }

    @FunctionalInterface
    private interface CommandAction {
        boolean execute(CommandSender sender, String label, String[] args);
    }

    private static final class GlotianCommand extends Command {
        private final CommandAction action;

        GlotianCommand(String name, String description, List<String> aliases, String permission, CommandAction action) {
            super(name, description, "/" + name, aliases);
            setPermission(permission);
            this.action = action;
        }

        @Override
        public boolean execute(CommandSender sender, String commandLabel, String[] args) {
            if (getPermission() != null && !sender.hasPermission(getPermission())) {
                sender.sendMessage(GlotianCorePlugin.toSmallCaps("No permission."));
                return true;
            }
            return action.execute(sender, commandLabel, args);
        }
    }
}
