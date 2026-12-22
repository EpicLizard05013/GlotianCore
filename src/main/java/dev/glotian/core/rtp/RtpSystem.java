package dev.glotian.core.rtp;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import dev.glotian.core.transfer.AtomicTransferEngine;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.potion.PotionEffect;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

public final class RtpSystem implements Listener {

    private static final LegacyComponentSerializer AMPERSAND = LegacyComponentSerializer.legacyAmpersand();
    private static final List<String> DIMENSIONS = List.of("overworld", "nether", "end");
    private static final String REDIS_CD_PREFIX = "glotian:rtp:cd:";

    private enum MenuType {
        RTP, QUEUE, TEST
    }

    private record DimBounds(String worldName, double minX, double maxX, int minY, int maxY, double minZ, double maxZ) {
    }

    private static final class MenuHolder implements InventoryHolder {
        final MenuType type;
        Inventory inventory;

        MenuHolder(MenuType type) {
            this.type = type;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final GlotianCorePlugin plugin;
    private final Set<UUID> runningRtp = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Map<String, Long>> localCooldowns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UUID> queues = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> menuRefreshTasks = new ConcurrentHashMap<>();

    public RtpSystem(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        registerCommands();
    }

    public void shutdown() {
        for (ScheduledTask task : menuRefreshTasks.values()) {
            task.cancel();
        }
        menuRefreshTasks.clear();
        runningRtp.clear();
        queues.clear();
        localCooldowns.clear();
    }

    private void registerCommands() {
        plugin.registerCommand(new Command("rtp", "Instant random teleport", "/rtp [overworld|nether|end]", List.of("wild")) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("rtp.enabled", true)) {
                    sender.sendMessage(color("&cRTP is currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.rtp")) {
                    sender.sendMessage(color("&cNo permission."));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(color("&cOnly players can use /rtp."));
                    return true;
                }
                player.getScheduler().run(plugin, t -> {
                    if (player.isOnline()) {
                        handleRtpCommand(player, args);
                    }
                }, null);
                return true;
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                return tabDimensions(args);
            }
        });

        plugin.registerCommand(new Command("rtpqueue", "RTP PvP duel queue", "/rtpqueue [overworld|nether|end]", List.of("rtpq")) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("rtp.enabled", true)) {
                    sender.sendMessage(color("&cRTP Queue is currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.rtp")) {
                    sender.sendMessage(color("&cNo permission."));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(color("&cOnly players can use /rtpqueue."));
                    return true;
                }
                player.getScheduler().run(plugin, t -> {
                    if (player.isOnline()) {
                        handleRtpQueueCommand(player, args);
                    }
                }, null);
                return true;
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                return tabDimensions(args);
            }
        });

        plugin.registerCommand(new Command(".", "Open the PVP duel queue test menu", "/.", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!sender.hasPermission("glotian.rtp")) {
                    sender.sendMessage(color("&cNo permission."));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(color("&cOnly players can use /."));
                    return true;
                }
                player.getScheduler().run(plugin, t -> {
                    if (player.isOnline()) {
                        openTestMenu(player);
                    }
                }, null);
                return true;
            }
        });
    }

    private List<String> tabDimensions(String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return DIMENSIONS.stream().filter(d -> d.startsWith(prefix)).toList();
        }
        return List.of();
    }

    // =========================================================================
    // /RTP COMMAND & GUI
    // =========================================================================

    private void handleRtpCommand(Player player, String[] args) {
        UUID uuid = player.getUniqueId();
        if (runningRtp.contains(uuid)) {
            player.sendMessage(color("&c[&8ʀᴛᴘ&c] &7You are already running an RTP command!"));
            return;
        }

        if (args.length == 0) {
            openRtpMenu(player);
            return;
        }

        String dim = args[0].toLowerCase(Locale.ROOT);
        if (!DIMENSIONS.contains(dim)) {
            player.sendMessage(color("&c[&8ʀᴛᴘ&c] &7Usage: &e/rtp [overworld|nether|end]"));
            return;
        }

        long cooldownMs = Math.max(0L, plugin.getConfig().getLong("rtp.cooldown-seconds", 150L)) * 1000L;
        if (cooldownMs > 0L) {
            long remainingMs = checkRemainingCooldownMs(uuid, dim, cooldownMs);
            if (remainingMs > 0L) {
                long totalSecs = Math.max(1L, remainingMs / 1000L);
                long mins = totalSecs / 60L;
                long secs = totalSecs % 60L;
                String timeLeft = mins > 0 ? (mins + "m " + secs + "s") : (secs + "s");
                player.sendMessage(color("&c[&8ʀᴛᴘ&c] &7You must wait &e" + timeLeft + " &7before using RTP in &e" + dim + " &7again!"));
                return;
            }
        }

        DimBounds cfgBounds = readDimensionBounds(dim);
        World targetWorld = Bukkit.getWorld(cfgBounds.worldName());
        if (targetWorld == null) {
            player.sendMessage(color("&c[&8ʀᴛᴘ&c] Error: Destination world '" + dim + "' not found!"));
            return;
        }

        if (!runningRtp.add(uuid)) {
            return;
        }

        player.sendMessage(color("&a[&8ʀᴛᴘ&a] &7Finding safe location in &e" + dim + "&7..."));

        GridManager grid = plugin.getGridManager();
        boolean allowCrossShard = plugin.getConfig().getBoolean("rtp.allow-cross-shard", true);
        int maxAttempts = Math.max(1, plugin.getConfig().getInt("rtp.max-attempts", 40));

        GridManager.GridRegion chosenRegion = null;
        if (allowCrossShard) {
            List<GridManager.GridRegion> healthyIntersecting = grid.getRegionsForWorld(targetWorld.getName()).stream()
                    .filter(r -> grid.isShardHealthyAndOpen(r.shardId()))
                    .filter(r -> regionsOverlap(r, cfgBounds))
                    .toList();
            if (!healthyIntersecting.isEmpty()) {
                chosenRegion = healthyIntersecting.get(ThreadLocalRandom.current().nextInt(healthyIntersecting.size()));
            }
        }
        if (chosenRegion == null) {
            chosenRegion = grid.getOwnRegion(targetWorld.getName()).orElse(null);
        }

        double[] searchBox = intersectRegionWithBounds(chosenRegion, cfgBounds);

        if (chosenRegion != null && allowCrossShard
                && !chosenRegion.shardId().equalsIgnoreCase(plugin.getShardId())
                && grid.isShardHealthyAndOpen(chosenRegion.shardId())) {
            double rx = ThreadLocalRandom.current().nextDouble(searchBox[0], searchBox[1]);
            double rz = ThreadLocalRandom.current().nextDouble(searchBox[2], searchBox[3]);
            Location remoteTarget = new Location(targetWorld, rx, AtomicTransferEngine.SENTINEL_SAFE_Y, rz,
                    player.getLocation().getYaw(), player.getLocation().getPitch());

            String targetShard = chosenRegion.shardId().toLowerCase(Locale.ROOT);
            player.sendMessage(color("&aꜰᴏᴜɴᴅ ᴀ ѕᴀꜰᴇ ѕᴘᴏᴛ ᴛᴇʟᴇᴘᴏʀᴛɪɴɢ..."));
            startRtpCountdown(player, dim, remoteTarget, targetShard, cooldownMs);
            return;
        }

        findSafeLocationAsync(targetWorld, dim, cfgBounds, searchBox, maxAttempts, 0, safeLoc -> {
            if (!player.isOnline()) {
                runningRtp.remove(uuid);
                return;
            }
            if (safeLoc == null) {
                runningRtp.remove(uuid);
                player.sendMessage(color("&cᴄᴏᴜʟᴅɴᴛ ꜰɪɴᴅ ᴀ ѕᴀꜰᴇ ѕᴘᴏᴛ."));
                return;
            }
            player.getScheduler().run(plugin, t -> {
                if (!player.isOnline()) {
                    runningRtp.remove(uuid);
                    return;
                }
                player.sendMessage(color("&aꜰᴏᴜɴᴅ ᴀ ѕᴀꜰᴇ ѕᴘᴏᴛ ᴛᴇʟᴇᴘᴏʀᴛɪɴɢ..."));
                startRtpCountdown(player, dim, safeLoc, null, cooldownMs);
            }, () -> runningRtp.remove(uuid));
        });
    }

    private void startRtpCountdown(Player player, String dim, Location destination, String remoteShardId, long cooldownMs) {
        UUID uuid = player.getUniqueId();
        Location startLoc = player.getLocation().clone();
        final int[] remaining = {Math.max(1, plugin.getConfig().getInt("rtp.countdown-seconds", 5))};

        player.getScheduler().runAtFixedRate(plugin, task -> {
            if (!player.isOnline()) {
                runningRtp.remove(uuid);
                task.cancel();
                return;
            }
            if (!player.getWorld().equals(startLoc.getWorld())
                    || player.getLocation().distanceSquared(startLoc) > 0.25) {
                runningRtp.remove(uuid);
                player.sendMessage(color("&c[&8ʀᴛᴘ&c] &7Teleportation cancelled because you moved!"));
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.5f, 0.5f);
                task.cancel();
                return;
            }

            if (remaining[0] <= 0) {
                task.cancel();
                performRtpTeleport(player, dim, destination, remoteShardId, cooldownMs);
                return;
            }

            player.sendActionBar(color("&cᴛᴇʟᴇᴘᴏʀᴛɪɴɢ ɪɴ " + remaining[0] + "ѕ:"));
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1.0f, 1.0f);
            remaining[0]--;
        }, () -> runningRtp.remove(uuid), 1L, 20L);
    }

    private void performRtpTeleport(Player player, String dim, Location destination, String remoteShardId, long cooldownMs) {
        UUID uuid = player.getUniqueId();
        for (PotionEffect effect : new ArrayList<>(player.getActivePotionEffects())) {
            player.removePotionEffect(effect.getType());
        }
        player.stopAllSounds();
        markCooldown(uuid, dim, cooldownMs);

        if (remoteShardId != null) {
            runningRtp.remove(uuid);
            plugin.getAtomicTransferEngine().initiateAtomicTransfer(player, destination, remoteShardId);
            return;
        }

        World destWorld = destination.getWorld();
        destWorld.getChunkAtAsync(destination.getBlockX() >> 4, destination.getBlockZ() >> 4).thenAccept(chunk -> {
            if (!player.isOnline()) {
                runningRtp.remove(uuid);
                return;
            }
            player.teleportAsync(destination).thenAccept(ok -> {
                runningRtp.remove(uuid);
                if (player.isOnline()) {
                    player.getScheduler().run(plugin, t -> {
                        player.setFallDistance(0.0f);
                        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.0f);
                        player.sendMessage(color("&a[&8ʀᴛᴘ&a] &7Successfully teleported to the &e" + dim + "&7 wilderness!"));
                    }, null);
                }
            });
        });
    }

    private long checkRemainingCooldownMs(UUID uuid, String dim, long cooldownMs) {
        long now = System.currentTimeMillis();
        Map<String, Long> map = localCooldowns.get(uuid);
        if (map != null) {
            Long last = map.get(dim);
            if (last != null) {
                long rem = cooldownMs - (now - last);
                if (rem > 0L) {
                    return rem;
                }
            }
        }
        try {
            String raw = plugin.getRedisSync().get(REDIS_CD_PREFIX + uuid + ":" + dim);
            if (raw != null) {
                long until = Long.parseLong(raw);
                if (until > now) {
                    localCooldowns.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>())
                            .put(dim, until - cooldownMs);
                    return until - now;
                }
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    private void markCooldown(UUID uuid, String dim, long cooldownMs) {
        if (cooldownMs <= 0L) {
            return;
        }
        long now = System.currentTimeMillis();
        localCooldowns.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>()).put(dim, now);
        try {
            long ttlSec = Math.max(1L, cooldownMs / 1000L);
            plugin.getRedisAsync().setex(REDIS_CD_PREFIX + uuid + ":" + dim, ttlSec, Long.toString(now + cooldownMs));
        } catch (Exception ignored) {
        }
    }

    // =========================================================================
    // /RTPQUEUE COMMAND & GUI
    // =========================================================================

    private void handleRtpQueueCommand(Player player, String[] args) {
        if (args.length == 0) {
            openQueueMenu(player);
            return;
        }

        String dim = args[0].toLowerCase(Locale.ROOT);
        if (!DIMENSIONS.contains(dim)) {
            player.sendMessage(color("&c[&8ʀᴛᴘǫᴜᴇᴜᴇ&c] &7Invalid dimension! Use &e/rtpqueue [overworld|nether|end]"));
            return;
        }

        UUID uuid = player.getUniqueId();
        UUID queuedId = queues.get(dim);
        if (uuid.equals(queuedId)) {
            queues.remove(dim, uuid);
            player.sendMessage(color("&c[&8ʀᴛᴘǫᴜᴇᴜᴇ&c] &7You have left the &e" + dim + " &7RTP duel queue."));
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.5f, 0.5f);
            return;
        }

        DimBounds cfgBounds = readDimensionBounds(dim);
        World targetWorld = Bukkit.getWorld(cfgBounds.worldName());
        if (targetWorld == null) {
            player.sendMessage(color("&c[&8ʀᴛᴘǫᴜᴇᴜᴇ&c] Error: The destination world for '" + dim + "' could not be found!"));
            return;
        }

        if (queuedId != null) {
            Player opponent = Bukkit.getPlayer(queuedId);
            if (opponent != null && opponent.isOnline() && queues.remove(dim, queuedId)) {
                startDuelSearch(player, opponent, dim, targetWorld, cfgBounds);
                return;
            }
            queues.remove(dim, queuedId);
        }

        queues.put(dim, uuid);

        for (Player p : Bukkit.getOnlinePlayers()) {
            if ("true".equalsIgnoreCase(plugin.readBridgeSetting("sword." + p.getUniqueId()))) {
                p.sendMessage(color("&e[&8ʀᴛᴘǫᴜᴇᴜᴇ&e] &b" + player.getName() + " &fhas joined the &e" + dim
                        + " &fRTP queue! Type &a/rtpqueue " + dim + " &fto duel them!"));
            }
        }

        player.sendMessage(color("&a[&8ʀᴛᴘǫᴜᴇᴜᴇ&a] &7You have been added to the &e" + dim + " &7RTP Duel Queue. Waiting for an opponent..."));
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f, 2.0f);
    }

    private void startDuelSearch(Player player, Player opponent, String dim, World targetWorld, DimBounds cfgBounds) {
        opponent.sendMessage(color("&a[&8ʀᴛᴘǫᴜᴇᴜᴇ&a] &e" + player.getName() + " &fhas joined your &e" + dim + " &fqueue! Finding arena & biome..."));
        player.sendMessage(color("&a[&8ʀᴛᴘǫᴜᴇᴜᴇ&a] &fMatch found against &e" + opponent.getName() + " &fin the &e" + dim + "&f! Finding arena & biome..."));

        GridManager.GridRegion ownRegion = plugin.getGridManager().getOwnRegion(targetWorld.getName()).orElse(null);
        double[] searchBox = intersectRegionWithBounds(ownRegion, cfgBounds);
        int maxAttempts = Math.max(1, plugin.getConfig().getInt("rtp.max-attempts", 40));

        findSafeLocationAsync(targetWorld, dim, cfgBounds, searchBox, maxAttempts, 0, arenaLoc -> {
            if (arenaLoc == null) {
                if (player.isOnline()) player.sendMessage(color("&cᴄᴏᴜʟᴅɴᴛ ꜰɪɴᴅ ᴀ ѕᴀꜰᴇ ѕᴘᴏᴛ."));
                if (opponent.isOnline()) opponent.sendMessage(color("&cᴄᴏᴜʟᴅɴᴛ ꜰɪɴᴅ ᴀ ѕᴀꜰᴇ ѕᴘᴏᴛ."));
                return;
            }

            Bukkit.getRegionScheduler().run(plugin, arenaLoc, regionTask -> {
                Biome biome = arenaLoc.getWorld().getBiome(arenaLoc);
                String biomeText = biome.getKey().getKey().replace('_', ' ');
                startDuelCountdown(player, opponent, dim, arenaLoc, biomeText);
            });
        });
    }

    private void startDuelCountdown(Player player, Player opponent, String dim, Location arenaLoc, String biomeText) {
        final int[] countdown = {Math.max(1, plugin.getConfig().getInt("rtp.queue-countdown-seconds", 10))};

        Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            if (!player.isOnline()) {
                if (opponent.isOnline()) {
                    opponent.sendMessage(color("&c[&8ʀᴛᴘǫᴜᴇᴜᴇ&c] &fYour opponent disconnected. Match cancelled."));
                }
                task.cancel();
                return;
            }
            if (!opponent.isOnline()) {
                player.sendMessage(color("&c[&8ʀᴛᴘǫᴜᴇᴜᴇ&c] &fYour opponent disconnected. Match cancelled."));
                task.cancel();
                return;
            }

            if (countdown[0] <= 0) {
                task.cancel();
                launchDuel(player, opponent, dim, arenaLoc, biomeText);
                return;
            }

            String msg = "&c[&8ʀᴛᴘǫᴜᴇᴜᴇ&c] &eBiome: &6" + biomeText + " &8| &eStarting in &f" + countdown[0] + " &eseconds...";
            player.sendMessage(color(msg));
            opponent.sendMessage(color(msg));

            player.getScheduler().run(plugin, t -> player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1.0f, 1.0f), null);
            opponent.getScheduler().run(plugin, t -> opponent.playSound(opponent.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1.0f, 1.0f), null);

            countdown[0]--;
        }, 1L, 20L);
    }

    private void launchDuel(Player player, Player opponent, String dim, Location arenaLoc, String biomeText) {
        Location loc1 = arenaLoc.clone().add(2.5, 0.0, 0.0);
        Location loc2 = arenaLoc.clone().add(-2.5, 0.0, 0.0);

        arenaLoc.getWorld().getChunkAtAsync(arenaLoc.getBlockX() >> 4, arenaLoc.getBlockZ() >> 4).thenAccept(chunk -> {
            teleportDuelist(player, loc1, dim, biomeText, Sound.MUSIC_DISC_PIGSTEP);
            teleportDuelist(opponent, loc2, dim, biomeText, Sound.MUSIC_DISC_OTHERSIDE);
        });
    }

    private void teleportDuelist(Player duelist, Location loc, String dim, String biomeText, Sound disc) {
        if (!duelist.isOnline()) {
            return;
        }
        duelist.getScheduler().run(plugin, t -> {
            for (PotionEffect effect : new ArrayList<>(duelist.getActivePotionEffects())) {
                duelist.removePotionEffect(effect.getType());
            }
            duelist.stopAllSounds();

            duelist.teleportAsync(loc).thenAccept(ok -> {
                if (!duelist.isOnline()) return;
                duelist.getScheduler().run(plugin, t2 -> {
                    duelist.setFallDistance(0.0f);
                    duelist.playSound(duelist.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.0f);
                    if ("true".equalsIgnoreCase(plugin.readBridgeSetting("jukebox." + duelist.getUniqueId()))) {
                        duelist.playSound(duelist.getLocation(), disc, 1.5f, 1.0f);
                    }
                    duelist.sendMessage(color("&c&lFIGHT! &7Teleported to a &e" + biomeText + " &7wilderness arena in &e" + dim + "&7!"));
                }, null);
            });
        }, null);
    }

    // =========================================================================
    // FOLIA-SAFE ASYNC SEARCH WITH MIN/MAX X, Y, Z CONFIG BOUNDS
    // =========================================================================

    private void findSafeLocationAsync(World world, String dim, DimBounds cfgBounds, double[] searchBox,
                                       int maxAttempts, int attempt, Consumer<Location> callback) {
        if (attempt >= maxAttempts) {
            callback.accept(null);
            return;
        }

        int rx = (int) Math.floor(ThreadLocalRandom.current().nextDouble(searchBox[0], searchBox[1]));
        int rz = (int) Math.floor(ThreadLocalRandom.current().nextDouble(searchBox[2], searchBox[3]));

        world.getChunkAtAsync(rx >> 4, rz >> 4).whenComplete((chunk, err) -> {
            if (err != null || chunk == null) {
                findSafeLocationAsync(world, dim, cfgBounds, searchBox, maxAttempts, attempt + 1, callback);
                return;
            }
            Location found = checkColumnSafe(world, dim, cfgBounds, rx, rz);
            if (found != null) {
                callback.accept(found);
            } else {
                findSafeLocationAsync(world, dim, cfgBounds, searchBox, maxAttempts, attempt + 1, callback);
            }
        });
    }

    private Location checkColumnSafe(World world, String dim, DimBounds cfgBounds, int x, int z) {
        int minY = Math.max(world.getMinHeight() + 1, cfgBounds.minY());
        int maxY = Math.min(world.getMaxHeight() - 2, cfgBounds.maxY());

        if ("nether".equals(dim)) {
            for (int y = maxY; y >= minY; y--) {
                Block ground = world.getBlockAt(x, y, z);
                if (ground.getType() == Material.NETHERRACK) {
                    Block feet = world.getBlockAt(x, y + 1, z);
                    Block head = world.getBlockAt(x, y + 2, z);
                    if (feet.isEmpty() && head.isEmpty() && isLavaFreeRadius2(world, x, y, z)) {
                        return new Location(world, x + 0.5, y + 1.0, z + 0.5);
                    }
                }
            }
            return null;
        }

        int topY = world.getHighestBlockYAt(x, z);
        if (topY < minY || topY > maxY) {
            return null;
        }
        Block highest = world.getBlockAt(x, topY, z);
        if ("end".equals(dim)) {
            return highest.getType() == Material.END_STONE
                    ? new Location(world, x + 0.5, topY + 1.0, z + 0.5)
                    : null;
        }

        Material mat = highest.getType();
        if (mat == Material.WATER || mat == Material.LAVA || highest.isLiquid()) {
            return null;
        }
        return new Location(world, x + 0.5, topY + 1.0, z + 0.5);
    }

    private boolean isLavaFreeRadius2(World world, int cx, int cy, int cz) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (world.getBlockAt(cx + dx, cy + dy, cz + dz).getType() == Material.LAVA) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private DimBounds readDimensionBounds(String dim) {
        String defaultWorld = switch (dim) {
            case "nether" -> "world_nether";
            case "end" -> "world_the_end";
            default -> "world";
        };
        double defMinXZ = switch (dim) {
            case "nether" -> -1500.0;
            case "end" -> -1250.0;
            default -> -18500.0;
        };
        double defMaxXZ = -defMinXZ;
        int defMinY = switch (dim) {
            case "nether" -> 35;
            case "end" -> 40;
            default -> -64;
        };
        int defMaxY = switch (dim) {
            case "nether" -> 90;
            case "end" -> 128;
            default -> 320;
        };

        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("rtp.dimensions." + dim);
        if (sec == null) {
            return new DimBounds(defaultWorld, defMinXZ, defMaxXZ, defMinY, defMaxY, defMinXZ, defMaxXZ);
        }
        return new DimBounds(
                sec.getString("world", defaultWorld),
                sec.getDouble("minX", defMinXZ),
                sec.getDouble("maxX", defMaxXZ),
                sec.getInt("minY", defMinY),
                sec.getInt("maxY", defMaxY),
                sec.getDouble("minZ", defMinXZ),
                sec.getDouble("maxZ", defMaxXZ)
        );
    }

    private boolean regionsOverlap(GridManager.GridRegion region, DimBounds bounds) {
        double margin = 24.0;
        return Math.max(region.minX() + margin, bounds.minX()) < Math.min(region.maxX() - margin, bounds.maxX())
                && Math.max(region.minZ() + margin, bounds.minZ()) < Math.min(region.maxZ() - margin, bounds.maxZ());
    }

    private double[] intersectRegionWithBounds(GridManager.GridRegion region, DimBounds bounds) {
        if (region == null) {
            return new double[]{bounds.minX(), bounds.maxX(), bounds.minZ(), bounds.maxZ()};
        }
        double margin = 24.0;
        double rMinX = region.minX() + margin;
        double rMaxX = region.maxX() - margin;
        double rMinZ = region.minZ() + margin;
        double rMaxZ = region.maxZ() - margin;

        double minX = Math.max(rMinX, bounds.minX());
        double maxX = Math.min(rMaxX, bounds.maxX());
        double minZ = Math.max(rMinZ, bounds.minZ());
        double maxZ = Math.min(rMaxZ, bounds.maxZ());

        if (minX >= maxX) {
            minX = rMinX;
            maxX = rMaxX;
        }
        if (minZ >= maxZ) {
            minZ = rMinZ;
            maxZ = rMaxZ;
        }
        return new double[]{minX, maxX, minZ, maxZ};
    }

    // =========================================================================
    // MENUS & CLICK HANDLERS
    // =========================================================================

    private void openRtpMenu(Player player) {
        MenuHolder holder = new MenuHolder(MenuType.RTP);
        Inventory inv = Bukkit.createInventory(holder, 27, color("&8ʀᴛᴘ ᴡᴏʀʟᴅ ꜱᴇʟᴇᴄᴛɪᴏɴ"));
        holder.inventory = inv;
        populateRtpMenu(player, inv);
        player.openInventory(inv);
        scheduleMenuRefresh(player, holder);
    }

    private void openQueueMenu(Player player) {
        MenuHolder holder = new MenuHolder(MenuType.QUEUE);
        Inventory inv = Bukkit.createInventory(holder, 27, color("&8ʀᴛᴘǫᴜᴇᴜᴇ"));
        holder.inventory = inv;
        populateQueueMenu(player, inv);
        player.openInventory(inv);
        scheduleMenuRefresh(player, holder);
    }

    private void openTestMenu(Player player) {
        MenuHolder holder = new MenuHolder(MenuType.TEST);
        Inventory inv = Bukkit.createInventory(holder, 27, color("&8ʀᴛᴘǫᴜᴇᴜᴇ &8(&cᴛᴇꜱᴛ&8)"));
        holder.inventory = inv;
        inv.setItem(11, makeItem(Material.GRASS_BLOCK, "&a&lOverworld Test", List.of("&7Instantly test Overworld RTP arena.")));
        inv.setItem(13, makeItem(Material.NETHERRACK, "&c&lNether Test", List.of("&7Instantly test Nether RTP arena.")));
        inv.setItem(15, makeItem(Material.END_STONE, "&e&lEnd Test", List.of("&7Instantly test End RTP arena.")));
        player.openInventory(inv);
    }

    private void scheduleMenuRefresh(Player player, MenuHolder holder) {
        UUID uuid = player.getUniqueId();
        ScheduledTask existing = menuRefreshTasks.remove(uuid);
        if (existing != null) {
            existing.cancel();
        }
        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, scheduled -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != holder) {
                menuRefreshTasks.remove(uuid);
                scheduled.cancel();
                return;
            }
            if (holder.type == MenuType.RTP) {
                populateRtpMenu(player, holder.inventory);
            } else if (holder.type == MenuType.QUEUE) {
                populateQueueMenu(player, holder.inventory);
            }
        }, () -> menuRefreshTasks.remove(uuid), 20L, 20L);

        if (task != null) {
            menuRefreshTasks.put(uuid, task);
        }
    }

    private void populateRtpMenu(Player player, Inventory inv) {
        int ping = player.getPing();
        int ow = worldCount(readDimensionBounds("overworld").worldName());
        int nether = worldCount(readDimensionBounds("nether").worldName());
        int end = worldCount(readDimensionBounds("end").worldName());

        inv.setItem(11, makeItem(Material.GRASS_BLOCK, "&b&lᴏᴠᴇʀᴡᴏʀʟᴅ", List.of(
                "&7Click to instantly teleport",
                "&7to the Overworld wild.",
                "",
                "&3ɴᴀ ᴡᴇѕᴛ (" + ping + "ᴍѕ)",
                "&3ɪɴ-ᴡᴏʀʟᴅ: " + ow + " ᴘʟᴀʏᴇʀѕ",
                "",
                "&a&l✔ &aClick to Teleport"
        )));
        inv.setItem(13, makeItem(Material.NETHERRACK, "&c&lɴᴇᴛʜᴇʀ", List.of(
                "&7Click to instantly teleport",
                "&7to the Nether wild.",
                "",
                "&3ɴᴀ ᴡᴇѕᴛ (" + ping + "ᴍѕ)",
                "&3ɪɴ-ᴡᴏʀʟᴅ: " + nether + " ᴘʟᴀʏᴇʀѕ",
                "",
                "&a&l✔ &aClick to Teleport"
        )));
        inv.setItem(15, makeItem(Material.END_STONE, "&5&lᴛʜᴇ ᴇɴᴅ", List.of(
                "&7Click to instantly teleport",
                "&7to The End wild.",
                "",
                "&3ɴᴀ ᴡᴇѕᴛ (" + ping + "ᴍѕ)",
                "&3ɪɴ-ᴡᴏʀʟᴅ: " + end + " ᴘʟᴀʏᴇʀѕ",
                "",
                "&a&l✔ &aClick to Teleport"
        )));
    }

    private void populateQueueMenu(Player player, Inventory inv) {
        int ping = player.getPing();
        int ow = worldCount(readDimensionBounds("overworld").worldName());
        int nether = worldCount(readDimensionBounds("nether").worldName());
        int end = worldCount(readDimensionBounds("end").worldName());

        inv.setItem(11, makeItem(Material.GRASS_BLOCK, "&b&lᴏᴠᴇʀᴡᴏʀʟᴅ", List.of(
                "&7Queue for an Overworld arena.",
                "",
                "&fᴄʟɪᴄᴋ ᴛᴏ ᴛᴇʟᴇᴘᴏʀᴛ ᴛᴏ ᴏᴠᴇʀᴡᴏʀʟᴅ",
                "",
                "&3ɴᴀ ᴡᴇѕᴛ (" + ping + "ᴍѕ)",
                "&3ɪɴ-ᴡᴏʀʟᴅ: " + ow + " ᴘʟᴀʏᴇʀѕ",
                "",
                queueStatus(player, "overworld")
        )));
        inv.setItem(13, makeItem(Material.NETHERRACK, "&c&lɴᴇᴛʜᴇʀ", List.of(
                "&7Queue for a Nether arena.",
                "",
                "&fᴄʟɪᴄᴋ ᴛᴏ ᴛᴇʟᴇᴘᴏʀᴛ ᴛᴏ ɴᴇᴛʜᴇʀ",
                "",
                "&3ɴᴀ ᴡᴇѕᴛ (" + ping + "ᴍѕ)",
                "&3ɪɴ-ᴡᴏʀʟᴅ: " + nether + " ᴘʟᴀʏᴇʀѕ",
                "",
                queueStatus(player, "nether")
        )));
        inv.setItem(15, makeItem(Material.END_STONE, "&5&lᴛʜᴇ ᴇɴᴅ", List.of(
                "&7Queue for an End arena.",
                "",
                "&fᴄʟɪᴄᴋ ᴛᴏ ᴛᴇʟᴇᴘᴏʀᴛ ᴛᴏ ᴇɴᴅ",
                "",
                "&3ɴᴀ ᴡᴇѕᴛ (" + ping + "ᴍѕ)",
                "&3ɪɴ-ᴡᴏʀʟᴅ: " + end + " ᴘʟᴀʏᴇʀѕ",
                "",
                queueStatus(player, "end")
        )));
    }

    private String queueStatus(Player viewer, String dim) {
        UUID queued = queues.get(dim);
        if (queued == null) {
            return "&eWaiting: &f0 players";
        }
        if (queued.equals(viewer.getUniqueId())) {
            return "&a&lYou are in this queue! &c(Click to leave)";
        }
        Player p = Bukkit.getPlayer(queued);
        if (p != null && p.isOnline()) {
            return "&eWaiting: &f1 player";
        }
        return "&eWaiting: &f0 players";
    }

    private int worldCount(String worldName) {
        World w = Bukkit.getWorld(worldName);
        return w == null ? 0 : w.getPlayerCount();
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (!(event.getView().getTopInventory().getHolder() instanceof MenuHolder holder)) {
            return;
        }
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) {
            return;
        }

        int slot = event.getSlot();
        if (slot != 11 && slot != 13 && slot != 15) {
            return;
        }

        player.closeInventory();
        String dim = switch (slot) {
            case 13 -> "nether";
            case 15 -> "end";
            default -> "overworld";
        };

        if (holder.type == MenuType.RTP || (holder.type == MenuType.TEST && slot == 11)) {
            handleRtpCommand(player, new String[]{dim});
        } else {
            handleRtpQueueCommand(player, new String[]{dim});
        }
    }

    @EventHandler
    public void onMenuClose(InventoryCloseEvent event) {
        ScheduledTask task = menuRefreshTasks.remove(event.getPlayer().getUniqueId());
        if (task != null) {
            task.cancel();
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        runningRtp.remove(uuid);
        ScheduledTask task = menuRefreshTasks.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        for (String dim : DIMENSIONS) {
            queues.remove(dim, uuid);
        }
    }

    private ItemStack makeItem(Material mat, String name, List<String> loreLines) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(color(name));
            List<Component> lore = new ArrayList<>(loreLines.size());
            for (String line : loreLines) {
                lore.add(color(line));
            }
            meta.lore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    private Component color(String legacyAmpersand) {
        if (legacyAmpersand == null || legacyAmpersand.isEmpty()) {
            return Component.empty();
        }
        return AMPERSAND.deserialize(legacyAmpersand).decoration(TextDecoration.ITALIC, false);
    }
}
