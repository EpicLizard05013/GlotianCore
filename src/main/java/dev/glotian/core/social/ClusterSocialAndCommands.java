package dev.glotian.core.social;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridCalculator;
import dev.glotian.core.grid.GridManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class ClusterSocialAndCommands implements Listener {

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
        plugin.registerCommand(new GlotianCommand("shards", "List all shards", List.of(), null, (sender, label, args) -> {
            sendShardList(sender);
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("shard", "Show your current shard", List.of(), null, (sender, label, args) -> {
            sender.sendMessage(plugin.parseMiniMessage("<gray>" + GlotianCorePlugin.toSmallCaps("You are on") + " <#00FF55>" + plugin.getShardId()));
            return true;
        }));

        plugin.registerCommand(new GlotianCommand("glotian", "GlotianCore cluster manager", List.of("goliath", "goltian"), "glotian.admin", (sender, label, args) -> {
            if (args.length > 0) {
                String sub = args[0].toLowerCase(Locale.ROOT);

                if (sub.equals("reload")) {
                    plugin.reloadConfig();
                    plugin.getGridManager().loadGridConfig();
                    plugin.getSeamBoundaryEngine().reloadSettings();
                    plugin.getUpdateChecker().start();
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

                if (sub.equals("update")) {
                    sender.sendMessage(plugin.parseMiniMessage("<yellow>" + GlotianCorePlugin.toSmallCaps("Checking for updates...")));
                    plugin.getUpdateChecker().check(sender);
                    return true;
                }

                if (sub.equals("calc")) {
                    runCalculator(sender, label, args);
                    return true;
                }

                if (sub.equals("where")) {
                    runWhere(sender, label, args);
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
                            + "<gray>• <white>/" + label + " debug <gray>— Toggle live boundary actionbar HUD\n"
                            + "<gray>• <white>/" + label + " update <gray>— Check Modrinth for a new version\n"
                            + "<gray>• <white>/" + label + " calc <size> [across] <gray>— Work out the coords for a grid\n"
                            + "<gray>• <white>/" + label + " where [x z] <gray>— Which shard owns a spot"
            ));
            return true;
        }));
    }

    private void runCalculator(CommandSender sender, String label, String[] args) {
        double size = args.length > 1 ? parseNumber(args[1]) : Double.NaN;
        double wanted = args.length > 2 ? parseNumber(args[2]) : 3;
        if (!(size >= 500 && size <= 1_000_000) || !(wanted >= 3 && wanted <= 15 && wanted % 2 == 1)) {
            sender.sendMessage(plugin.parseMiniMessage("<#FF2222>Usage: /" + label + " calc <size> [across] <gray>(size = width of one shard, across = 3, 5, 7 ... 15)"));
            return;
        }

        int across = (int) wanted;
        List<GridCalculator.Box> boxes = GridCalculator.squareLayout(size, across);
        double total = size * across;
        StringBuilder text = new StringBuilder(String.format(Locale.ROOT,
                "<#00FF55>%d x %d grid, %d shards of %.0f blocks\n<gray>Map: %.0f to %.0f on X and Z\n<gray>Spawn shard: <white>shard-%d\n<gray>World border width: <white>%.0f",
                across, across, boxes.size(), size, -total / 2, total / 2, (boxes.size() + 1) / 2, total));
        if (across == 3) {
            for (GridCalculator.Box box : boxes) {
                text.append(String.format(Locale.ROOT, "\n<white>%s <gray>X %.0f to %.0f, Z %.0f to %.0f",
                        box.shardId(), box.minX(), box.maxX(), box.minZ(), box.maxZ()));
            }
        }
        text.append(String.format(Locale.ROOT, "\n<yellow>Test a border: /tp %.0f ~ 0", size / 2 - 20));
        sender.sendMessage(plugin.parseMiniMessage(text.toString()));

        String yaml = GridCalculator.toYaml(boxes, plugin.getConfig().getDouble("grid.nether-ratio", 8.0));
        Path file = plugin.getDataFolder().toPath().resolve("grid-generated.yml");
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, yaml);
                sender.sendMessage(plugin.parseMiniMessage("<#00FF55>Saved grid-generated.yml <gray>— paste it over the grid section of config.yml on every shard."));
            } catch (IOException ex) {
                sender.sendMessage(plugin.parseMiniMessage("<#FF2222>Could not save grid-generated.yml: " + ex.getMessage()));
            }
        });
    }

    private void runWhere(CommandSender sender, String label, String[] args) {
        String world = "world";
        double x = Double.NaN;
        double z = Double.NaN;
        if (sender instanceof Player player) {
            Location location = player.getLocation();
            world = location.getWorld().getName();
            x = location.getX();
            z = location.getZ();
        }
        if (args.length >= 3) {
            x = parseNumber(args[1]);
            z = parseNumber(args[2]);
        }
        if (!Double.isFinite(x) || !Double.isFinite(z)) {
            sender.sendMessage(plugin.parseMiniMessage("<#FF2222>Usage: /" + label + " where <x> <z>"));
            return;
        }
        String owner = plugin.getGridManager().getRegionAt(world, x, z)
                .map(GridManager.GridRegion::shardId)
                .orElse("no shard");
        sender.sendMessage(plugin.parseMiniMessage(String.format(Locale.ROOT,
                "<gray>X %.0f, Z %.0f in %s belongs to <#00FF55>%s", x, z, world, owner)));
    }

    private static double parseNumber(String text) {
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ex) {
            return Double.NaN;
        }
    }

    private void sendShardList(CommandSender sender) {
        GridManager grid = plugin.getGridManager();
        StringBuilder text = new StringBuilder("<#00FF55>" + GlotianCorePlugin.toSmallCaps("Shards"));
        List<String> ids = grid.getConfiguredShardIds().stream()
                .sorted(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()))
                .toList();
        int hidden = 0;
        for (String id : ids) {
            if (ids.size() > 12 && !grid.isShardOnline(id) && !grid.isMaintenance(id)) {
                hidden++;
                continue;
            }
            GridManager.ShardHeartbeat status = grid.getShardStatuses().get(id);
            String state;
            if (grid.isMaintenance(id)) {
                state = "<yellow>Maintenance";
            } else if (status != null && grid.isShardOnline(id)) {
                state = "<#00FF55>Online <gray>(" + status.playerCount() + "/" + status.maxPlayers() + ")";
            } else {
                state = "<#FF2222>Offline";
            }
            text.append("\n<gray>• <white>").append(id).append(" ").append(state);
            if (id.equalsIgnoreCase(plugin.getShardId())) {
                text.append(" <aqua>← you");
            }
        }
        if (hidden > 0) {
            text.append("\n<gray>+ ").append(hidden).append(" offline shards");
        }
        sender.sendMessage(plugin.parseMiniMessage(text.toString()));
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
