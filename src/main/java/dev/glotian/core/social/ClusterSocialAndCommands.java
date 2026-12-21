package dev.glotian.core.social;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.ghost.PacketEventsGhostMirror;
import dev.glotian.core.grid.GridManager;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.milkbowl.vault.chat.Chat;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class ClusterSocialAndCommands implements Listener {

    public static final String DIRECTORY_HASH_KEY = "glotian:directory";

    private record SocialPacket(
            String type,
            String sourceShard,
            String senderUuid,
            String senderName,
            String targetName,
            String formattedMiniMessage
    ) {
    }

    private record TpaPacket(
            String type,
            String sourceShard,
            String targetShard,
            String requesterUuid,
            String requesterName,
            String targetName,
            boolean tpaHere,
            String worldName,
            double x,
            double y,
            double z,
            float yaw,
            float pitch
    ) {
    }

    private record PendingTpa(
            UUID requesterUuid,
            String requesterName,
            String requesterShard,
            boolean tpaHere,
            long expiresAtMs
    ) {
    }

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
    private final ConcurrentHashMap<UUID, PendingTpa> pendingTpaByTarget = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> lastMessagedName = new ConcurrentHashMap<>();
    private Chat vaultChat;
    private ScheduledTask debugTask;

    public ClusterSocialAndCommands(GlotianCorePlugin plugin) {
        this.plugin = plugin;
        hookVaultChat();
    }

    private void hookVaultChat() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) {
            return;
        }
        RegisteredServiceProvider<Chat> rsp = Bukkit.getServicesManager().getRegistration(Chat.class);
        if (rsp != null) {
            this.vaultChat = rsp.getProvider();
        }
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);

        for (Player online : Bukkit.getOnlinePlayers()) {
            plugin.getRedisAsync().hset(DIRECTORY_HASH_KEY, online.getName().toLowerCase(Locale.ROOT), plugin.getShardId().toLowerCase(Locale.ROOT));
        }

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
        for (Player online : Bukkit.getOnlinePlayers()) {
            try {
                plugin.getRedisSync().hdel(DIRECTORY_HASH_KEY, online.getName().toLowerCase(Locale.ROOT));
            } catch (Exception ignored) {
            }
        }
        debugHudPlayers.clear();
        pendingTpaByTarget.clear();
        lastMessagedName.clear();
    }

    private void registerCommands() {
        // Core cluster command (/glotian and /goliath)
        plugin.registerCommand(new GlotianCommand("glotian", "GlotianCore cluster manager", List.of("goliath"), "glotian.admin", (sender, label, args) -> {
            if (args.length > 0) {
                String sub = args[0].toLowerCase(Locale.ROOT);

                if (sub.equals("reload")) {
                    plugin.reloadConfig();
                    plugin.getGridManager().loadGridConfig();
                    plugin.getSeamBoundaryEngine().reloadSettings();
                    sender.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("GlotianCore cluster configuration reloaded.")));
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
                    "<#00FF55>" + GlotianCorePlugin.toSmallCaps("GlotianCore Cluster") + " <gray>[" + plugin.getShardId() + "]\n"
                            + "<gray>• <white>/glotian reload <gray>— Reload config & bounds\n"
                            + "<gray>• <white>/glotian test <shard> <gray>— Diagnose heartbeat & Redis link\n"
                            + "<gray>• <white>/glotian debug <gray>— Toggle actionbar HUD"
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

        // Teleportation System
        plugin.registerCommand(new GlotianCommand("tpa", "Request cross-shard teleport to a player", List.of(), "glotian.tpa", (sender, label, args) -> {
            if (!(sender instanceof Player player) || args.length < 1) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /tpa <player>")));
                return true;
            }
            sendTpaRequest(player, args[0], false);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("tpahere", "Request a player teleport to you across shards", List.of(), "glotian.tpa", (sender, label, args) -> {
            if (!(sender instanceof Player player) || args.length < 1) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /tpahere <player>")));
                return true;
            }
            sendTpaRequest(player, args[0], true);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("tpaccept", "Accept a pending cross-shard TPA request", List.of(), "glotian.tpa", (sender, label, args) -> {
            if (!(sender instanceof Player player)) {
                return true;
            }
            acceptPendingTpa(player);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("tp", "Admin cross-shard teleport", List.of(), "glotian.tp", (sender, label, args) -> {
            if (!(sender instanceof Player player) || args.length < 1) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /tp <player>")));
                return true;
            }
            adminCrossShardTp(player, args[0]);
            return true;
        }));

        // Messaging
        plugin.registerCommand(new GlotianCommand("msg", "Send a cross-shard private message", List.of("tell", "w"), "glotian.msg", (sender, label, args) -> {
            if (!(sender instanceof Player player) || args.length < 2) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /msg <player> <message>")));
                return true;
            }
            String target = args[0];
            String msg = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
            sendPrivateMessage(player, target, msg);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("r", "Reply to the last private message", List.of("reply"), "glotian.msg", (sender, label, args) -> {
            if (!(sender instanceof Player player) || args.length < 1) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /r <message>")));
                return true;
            }
            String target = lastMessagedName.get(player.getUniqueId());
            if (target == null) {
                player.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("No one to reply to.")));
                return true;
            }
            sendPrivateMessage(player, target, String.join(" ", args));
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("near", "List nearby local and cross-seam ghost players", List.of(), "glotian.near", (sender, label, args) -> {
            if (!(sender instanceof Player player)) {
                return true;
            }
            showNearbyPlayers(player);
            return true;
        }));

        // Essentials Commands Suite
        plugin.registerCommand(new GlotianCommand("spawn", "Teleport to your shard's spawn point", List.of(), "glotian.spawn", (sender, label, args) -> {
            if (!(sender instanceof Player player)) return true;
            Location spawnLoc = player.getWorld().getSpawnLocation();
            player.teleportAsync(spawnLoc);
            player.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Teleported to spawn.")));
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("fly", "Toggle flight mode", List.of(), "glotian.fly", (sender, label, args) -> {
            if (!(sender instanceof Player player)) return true;
            player.getScheduler().run(plugin, task -> {
                boolean state = !player.getAllowFlight();
                player.setAllowFlight(state);
                player.setFlying(state);
                player.sendMessage(plugin.parseMiniMessage(state
                        ? "<#00FF55>" + GlotianCorePlugin.toSmallCaps("Flight enabled.")
                        : "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Flight disabled.")));
            }, null);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("heal", "Heal player to maximum health", List.of(), "glotian.heal", (sender, label, args) -> {
            Player target = (args.length > 0) ? Bukkit.getPlayer(args[0]) : (sender instanceof Player p ? p : null);
            if (target == null) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Player not found.")));
                return true;
            }
            target.getScheduler().run(plugin, task -> {
                AttributeInstance maxHp = target.getAttribute(Attribute.MAX_HEALTH);
                double max = maxHp != null ? maxHp.getValue() : 20.0;
                target.setHealth(max);
                target.setFoodLevel(20);
                target.setFireTicks(0);
                target.getActivePotionEffects().forEach(e -> target.removePotionEffect(e.getType()));
                target.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("You have been restored to full health.")));
            }, null);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("feed", "Satisfy hunger", List.of(), "glotian.feed", (sender, label, args) -> {
            if (!(sender instanceof Player player)) return true;
            player.getScheduler().run(plugin, task -> {
                player.setFoodLevel(20);
                player.setSaturation(20.0f);
                player.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Your hunger has been satisfied.")));
            }, null);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("speed", "Set walk or fly speed (1-10)", List.of(), "glotian.speed", (sender, label, args) -> {
            if (!(sender instanceof Player player) || args.length < 1) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Usage: /speed <1-10>")));
                return true;
            }
            try {
                int parsed = Integer.parseInt(args[0]);
                final int finalVal = Math.max(1, Math.min(10, parsed));
                final float spd = finalVal / 10.0f;
                player.getScheduler().run(plugin, task -> {
                    if (player.isFlying()) {
                        player.setFlySpeed(spd);
                        player.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Fly speed set to ") + finalVal));
                    } else {
                        player.setWalkSpeed(spd);
                        player.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Walk speed set to ") + finalVal));
                    }
                }, null);
            } catch (NumberFormatException ex) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Invalid number.")));
            }
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("craft", "Open a virtual workbench", List.of("wb", "workbench"), "glotian.craft", (sender, label, args) -> {
            if (!(sender instanceof Player player)) return true;
            player.getScheduler().run(plugin, task -> player.openWorkbench(null, true), null);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("enderchest", "Open your ender chest", List.of("ec"), "glotian.ec", (sender, label, args) -> {
            if (!(sender instanceof Player player)) return true;
            player.getScheduler().run(plugin, task -> player.openInventory(player.getEnderChest()), null);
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
                                + "<gray>• Reason: Shard is either down or using a different shard.id in config.yml."
                ));
                return;
            }

            GridManager.ShardHeartbeat hb = plugin.getGson().fromJson(rawJson, GridManager.ShardHeartbeat.class);
            long ageMs = System.currentTimeMillis() - hb.timestampMs();

            sender.sendMessage(plugin.parseMiniMessage(
                    "<#00FF55>✔ " + GlotianCorePlugin.toSmallCaps("Shard '") + targetShard + "' " + GlotianCorePlugin.toSmallCaps("is ONLINE & REGISTERED") + "!\n"
                            + "<gray>• Redis Ping: <#00FF55>" + ping + "ms\n"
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
    public void onPlayerJoin(PlayerJoinEvent event) {
        String key = event.getPlayer().getName().toLowerCase(Locale.ROOT);
        plugin.getRedisAsync().hset(DIRECTORY_HASH_KEY, key, plugin.getShardId().toLowerCase(Locale.ROOT));
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        debugHudPlayers.remove(uuid);
        pendingTpaByTarget.remove(uuid);
        lastMessagedName.remove(uuid);
        String key = event.getPlayer().getName().toLowerCase(Locale.ROOT);
        plugin.getRedisAsync().hdel(DIRECTORY_HASH_KEY, key);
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

            GridManager.ShardHeartbeat hb = statuses.get(shardId.toLowerCase(Locale.ROOT));
            boolean healthy = shardId.equalsIgnoreCase(plugin.getShardId()) || (hb != null && hb.isHealthy(now, ttlMs));
            boolean current = shardId.equalsIgnoreCase(plugin.getShardId());

            Optional<GridManager.GridRegion> regionOpt = plugin.getGridManager().getRegionsForWorld(player.getWorld().getName())
                    .stream().filter(r -> r.shardId().equalsIgnoreCase(shardId)).findFirst();

            Material mat = current ? Material.LIME_CONCRETE : (healthy ? Material.LIGHT_BLUE_CONCRETE : Material.RED_CONCRETE);
            ItemStack item = new ItemStack(mat);
            ItemMeta meta = item.getItemMeta();

            String titleColor = current ? "<#00FF55>" : (healthy ? "<#55FFFF>" : "<#FF2222>");
            meta.displayName(plugin.parseMiniMessage(titleColor + GlotianCorePlugin.toSmallCaps(shardId)
                    + (current ? " <dark_gray>(<#00FF55>" + GlotianCorePlugin.toSmallCaps("Current") + "<dark_gray>)" : "")));

            List<Component> lore = new ArrayList<>();
            lore.add(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("Status") + ": "
                    + (healthy ? "<#00FF55>" + GlotianCorePlugin.toSmallCaps("Online") : "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Offline"))));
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
            holder.slotToShard.put(slot, shardId);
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
            player.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("Target shard is offline or full.")));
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

    private void sendTpaRequest(Player requester, String targetName, boolean tpaHere) {
        Player local = Bukkit.getPlayerExact(targetName);
        if (local != null && local.isOnline()) {
            if (local.getUniqueId().equals(requester.getUniqueId())) {
                requester.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("You cannot TPA to yourself.")));
                return;
            }
            deliverTpaPrompt(local, requester.getUniqueId(), requester.getName(), plugin.getShardId(), tpaHere);
            requester.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Teleport request sent to ") + local.getName()));
            return;
        }

        plugin.getRedisAsync().hget(DIRECTORY_HASH_KEY, targetName.toLowerCase(Locale.ROOT)).thenAccept(targetShard -> {
            if (targetShard == null || targetShard.isEmpty()) {
                requester.getScheduler().run(plugin, t -> requester.sendMessage(plugin.parseMiniMessage(
                        "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Player not found across cluster: ") + targetName
                )), null);
                return;
            }

            TpaPacket pkt = new TpaPacket(
                    "TPA_REQUEST",
                    plugin.getShardId(),
                    targetShard,
                    requester.getUniqueId().toString(),
                    requester.getName(),
                    targetName,
                    tpaHere,
                    "", 0, 0, 0, 0, 0
            );
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(pkt));
        });
    }

    private void acceptPendingTpa(Player target) {
        PendingTpa req = pendingTpaByTarget.remove(target.getUniqueId());
        if (req == null || System.currentTimeMillis() > req.expiresAtMs()) {
            target.sendMessage(plugin.parseMiniMessage("<#FF2222>" + GlotianCorePlugin.toSmallCaps("No active teleport request.")));
            return;
        }

        if (plugin.getSeamBoundaryEngine().isCombatTagged(target.getUniqueId())) {
            target.sendMessage(plugin.parseMiniMessage("<#FF2222>ᴄᴏᴍʙᴀᴛ ᴛᴀɢɢᴇᴅ — sʜᴀʀᴅ ʙᴏʀᴅᴇʀ ʟᴏᴄᴋᴇᴅ"));
            return;
        }

        Location targetLoc = target.getLocation();
        if (req.tpaHere()) {
            if (req.requesterShard().equalsIgnoreCase(plugin.getShardId())) {
                Player requester = Bukkit.getPlayer(req.requesterUuid());
                if (requester != null && requester.isOnline()) {
                    target.teleportAsync(requester.getLocation());
                }
            } else {
                TpaPacket lookup = new TpaPacket(
                        "ADMIN_TP_LOOKUP",
                        plugin.getShardId(),
                        req.requesterShard(),
                        target.getUniqueId().toString(),
                        target.getName(),
                        req.requesterName(),
                        false,
                        "", 0, 0, 0, 0, 0
                );
                plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(lookup));
            }
            return;
        }

        if (req.requesterShard().equalsIgnoreCase(plugin.getShardId())) {
            Player requester = Bukkit.getPlayer(req.requesterUuid());
            if (requester != null && requester.isOnline()) {
                requester.teleportAsync(targetLoc);
            }
        } else {
            TpaPacket exec = new TpaPacket(
                    "TPA_EXECUTE",
                    plugin.getShardId(),
                    req.requesterShard(),
                    req.requesterUuid().toString(),
                    req.requesterName(),
                    target.getName(),
                    false,
                    targetLoc.getWorld().getName(),
                    targetLoc.getX(),
                    targetLoc.getY(),
                    targetLoc.getZ(),
                    targetLoc.getYaw(),
                    targetLoc.getPitch()
            );
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(exec));
        }
        target.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Teleport request accepted.")));
    }

    private void adminCrossShardTp(Player admin, String targetName) {
        Player local = Bukkit.getPlayerExact(targetName);
        if (local != null && local.isOnline()) {
            admin.teleportAsync(local.getLocation());
            admin.sendMessage(plugin.parseMiniMessage("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Teleported to ") + local.getName()));
            return;
        }

        plugin.getRedisAsync().hget(DIRECTORY_HASH_KEY, targetName.toLowerCase(Locale.ROOT)).thenAccept(targetShard -> {
            if (targetShard == null || targetShard.isEmpty()) {
                admin.getScheduler().run(plugin, t -> admin.sendMessage(plugin.parseMiniMessage(
                        "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Player not found across cluster: ") + targetName
                )), null);
                return;
            }
            TpaPacket lookup = new TpaPacket(
                    "ADMIN_TP_LOOKUP",
                    plugin.getShardId(),
                    targetShard,
                    admin.getUniqueId().toString(),
                    admin.getName(),
                    targetName,
                    false,
                    "", 0, 0, 0, 0, 0
            );
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(lookup));
        });
    }

    private void deliverTpaPrompt(Player target, UUID requesterUuid, String requesterName, String requesterShard, boolean tpaHere) {
        pendingTpaByTarget.put(target.getUniqueId(), new PendingTpa(
                requesterUuid, requesterName, requesterShard, tpaHere, System.currentTimeMillis() + 60_000L
        ));
        String actionText = tpaHere
                ? requesterName + " " + GlotianCorePlugin.toSmallCaps("wants you to teleport to them")
                : requesterName + " " + GlotianCorePlugin.toSmallCaps("wants to teleport to you");

        target.sendMessage(plugin.parseMiniMessage(
                "<aqua>" + actionText
                        + " <dark_gray>[<click:run_command:'/tpaccept'><#00FF55><b>"
                        + GlotianCorePlugin.toSmallCaps("Accept")
                        + "</b></click><dark_gray>]"
        ));
    }

    public void handleIncomingTpa(String json) {
        final TpaPacket pkt;
        try {
            pkt = plugin.getGson().fromJson(json, TpaPacket.class);
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Invalid TPA packet", ex);
            return;
        }
        if (pkt == null || !plugin.getShardId().equalsIgnoreCase(pkt.targetShard())) {
            return;
        }

        switch (pkt.type()) {
            case "TPA_REQUEST" -> {
                Player target = Bukkit.getPlayerExact(pkt.targetName());
                if (target == null || !target.isOnline()) return;
                target.getScheduler().run(plugin, task -> {
                    if (!target.isOnline()) return;
                    deliverTpaPrompt(target, UUID.fromString(pkt.requesterUuid()), pkt.requesterName(), pkt.sourceShard(), pkt.tpaHere());
                    TpaPacket ack = new TpaPacket(
                            "TPA_ACK", plugin.getShardId(), pkt.sourceShard(),
                            pkt.requesterUuid(), pkt.requesterName(), target.getName(),
                            pkt.tpaHere(), "", 0, 0, 0, 0, 0
                    );
                    plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(ack));
                }, null);
            }
            case "TPA_ACK" -> {
                Player requester = Bukkit.getPlayer(UUID.fromString(pkt.requesterUuid()));
                if (requester != null && requester.isOnline()) {
                    requester.getScheduler().run(plugin, task -> requester.sendMessage(plugin.parseMiniMessage(
                            "<#00FF55>" + GlotianCorePlugin.toSmallCaps("Teleport request sent to ") + pkt.targetName()
                    )), null);
                }
            }
            case "ADMIN_TP_LOOKUP" -> {
                Player target = Bukkit.getPlayerExact(pkt.targetName());
                if (target == null || !target.isOnline()) return;
                target.getScheduler().run(plugin, task -> {
                    if (!target.isOnline()) return;
                    Location loc = target.getLocation();
                    TpaPacket exec = new TpaPacket(
                            "TPA_EXECUTE", plugin.getShardId(), pkt.sourceShard(),
                            pkt.requesterUuid(), pkt.requesterName(), target.getName(),
                            false, loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch()
                    );
                    plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(exec));
                }, null);
            }
            case "TPA_EXECUTE" -> {
                Player traveler = Bukkit.getPlayer(UUID.fromString(pkt.requesterUuid()));
                if (traveler == null || !traveler.isOnline()) return;
                traveler.getScheduler().run(plugin, task -> {
                    if (!traveler.isOnline()) return;
                    World w = Bukkit.getWorld(pkt.worldName());
                    if (w == null) w = Bukkit.getWorlds().getFirst();
                    Location dest = new Location(w, pkt.x(), pkt.y(), pkt.z(), pkt.yaw(), pkt.pitch());
                    if (pkt.sourceShard().equalsIgnoreCase(plugin.getShardId())) {
                        traveler.teleportAsync(dest);
                    } else {
                        plugin.getAtomicTransferEngine().initiateAtomicTransfer(traveler, dest, pkt.sourceShard());
                    }
                }, null);
            }
            default -> {
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGlobalChat(AsyncChatEvent event) {
        Player sender = event.getPlayer();
        String plainMsg = PlainTextComponentSerializer.plainText().serialize(event.message());
        String displayMini = buildFormattedDisplayName(sender);
        String fullMini = "<dark_gray>[<aqua>" + plugin.getShardId() + "<dark_gray>] " + displayMini + "<gray>: <white>" + escapeMiniMessage(plainMsg);

        event.renderer((source, sourceDisplayName, message, viewer) -> plugin.parseMiniMessage(fullMini));

        SocialPacket packet = new SocialPacket(
                "CHAT",
                plugin.getShardId(),
                sender.getUniqueId().toString(),
                sender.getName(),
                "",
                fullMini
        );
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_SOCIAL, plugin.getGson().toJson(packet));
    }

    private void sendPrivateMessage(Player sender, String targetName, String rawMessage) {
        String escaped = escapeMiniMessage(rawMessage);
        Player local = Bukkit.getPlayerExact(targetName);
        if (local != null && local.isOnline()) {
            lastMessagedName.put(sender.getUniqueId(), local.getName());
            lastMessagedName.put(local.getUniqueId(), sender.getName());
            sender.sendMessage(plugin.parseMiniMessage("<light_purple>[" + GlotianCorePlugin.toSmallCaps("To") + " " + local.getName() + "] <white>" + escaped));
            local.getScheduler().run(plugin, t -> local.sendMessage(plugin.parseMiniMessage(
                    "<light_purple>[" + GlotianCorePlugin.toSmallCaps("From") + " " + sender.getName() + "] <white>" + escaped
            )), null);
            return;
        }

        plugin.getRedisAsync().hget(DIRECTORY_HASH_KEY, targetName.toLowerCase(Locale.ROOT)).thenAccept(targetShard -> {
            if (targetShard == null || targetShard.isEmpty()) {
                sender.getScheduler().run(plugin, t -> sender.sendMessage(plugin.parseMiniMessage(
                        "<#FF2222>" + GlotianCorePlugin.toSmallCaps("Player offline: ") + targetName
                )), null);
                return;
            }
            lastMessagedName.put(sender.getUniqueId(), targetName);
            sender.getScheduler().run(plugin, t -> sender.sendMessage(plugin.parseMiniMessage(
                    "<light_purple>[" + GlotianCorePlugin.toSmallCaps("To") + " " + targetName + " <gray>(" + targetShard + ")<light_purple>] <white>" + escaped
            )), null);

            SocialPacket msgPacket = new SocialPacket(
                    "PRIVATE_MSG",
                    plugin.getShardId(),
                    sender.getUniqueId().toString(),
                    sender.getName(),
                    targetName,
                    escaped
            );
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_SOCIAL, plugin.getGson().toJson(msgPacket));
        });
    }

    public void handleIncomingSocial(String json) {
        final SocialPacket pkt;
        try {
            pkt = plugin.getGson().fromJson(json, SocialPacket.class);
        } catch (Exception ex) {
            return;
        }
        if (pkt == null || plugin.getShardId().equalsIgnoreCase(pkt.sourceShard())) {
            return;
        }

        if ("CHAT".equals(pkt.type())) {
            Component comp = plugin.parseMiniMessage(pkt.formattedMiniMessage());
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                viewer.getScheduler().run(plugin, t -> viewer.sendMessage(comp), null);
            }
        } else if ("PRIVATE_MSG".equals(pkt.type())) {
            Player target = Bukkit.getPlayerExact(pkt.targetName());
            if (target != null && target.isOnline()) {
                lastMessagedName.put(target.getUniqueId(), pkt.senderName());
                target.getScheduler().run(plugin, t -> target.sendMessage(plugin.parseMiniMessage(
                        "<light_purple>[" + GlotianCorePlugin.toSmallCaps("From") + " " + pkt.senderName()
                                + " <gray>(" + pkt.sourceShard() + ")<light_purple>] <white>" + pkt.formattedMiniMessage()
                )), null);
            }
        }
    }

    private void showNearbyPlayers(Player player) {
        double radius = 200.0;
        Location pLoc = player.getLocation();
        record NearEntry(String name, String shard, double distance, boolean ghost) {
        }

        List<NearEntry> entries = new ArrayList<>();
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (other.getUniqueId().equals(player.getUniqueId())) continue;
            if (!other.getWorld().equals(pLoc.getWorld())) continue;
            double dist = other.getLocation().distance(pLoc);
            if (dist <= radius) {
                entries.add(new NearEntry(other.getName(), plugin.getShardId(), dist, false));
            }
        }

        for (PacketEventsGhostMirror.NearGhostInfo ghost : plugin.getPacketEventsGhostMirror().getGhostPlayersNear(pLoc, radius)) {
            entries.add(new NearEntry(ghost.username(), ghost.shardId(), ghost.distance(), true));
        }

        entries.sort(Comparator.comparingDouble(NearEntry::distance));
        if (entries.isEmpty()) {
            player.sendMessage(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("No players within 200 blocks.")));
            return;
        }

        StringBuilder sb = new StringBuilder("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Nearby Players") + "<gray>: ");
        for (int i = 0; i < entries.size(); i++) {
            NearEntry e = entries.get(i);
            if (i > 0) sb.append("<dark_gray>, ");
            sb.append(e.ghost() ? "<aqua>" : "<white>").append(e.name())
                    .append(" <gray>(").append(String.format("%.1fᴍ", e.distance()))
                    .append(e.ghost() ? " · " + e.shard() : "").append(")");
        }
        player.sendMessage(plugin.parseMiniMessage(sb.toString()));
    }

    private String buildFormattedDisplayName(Player player) {
        if (vaultChat != null) {
            String prefix = vaultChat.getPlayerPrefix(player);
            String suffix = vaultChat.getPlayerSuffix(player);
            String legacy = (prefix != null ? prefix : "") + player.getName() + (suffix != null ? suffix : "");
            Component legacyComp = LegacyComponentSerializer.legacyAmpersand().deserialize(legacy);
            return plugin.getMiniMessage().serialize(legacyComp);
        }
        return "<white>" + player.getName();
    }

    private String escapeMiniMessage(String input) {
        return input.replace("<", "\\<").replace(">", "\\>");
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
