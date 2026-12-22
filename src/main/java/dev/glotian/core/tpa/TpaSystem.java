package dev.glotian.core.tpa;

import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.seam.SeamBoundaryEngine;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

public final class TpaSystem implements Listener {

    private static final LegacyComponentSerializer AMPERSAND = LegacyComponentSerializer.legacyAmpersand();
    private static final String PREFIX = "&8[&bᴛᴘᴀ&8] &7";
    private static final String REDIS_ONLINE_PREFIX = "glotian:tpa:online:";
    private static final String REDIS_LASTLOC_PREFIX = "glotian:tpa:lastloc:";
    private static final String REDIS_REQ_PREFIX = "glotian:tpa:req:";
    private static final String REDIS_ACTIVE_PREFIX = "glotian:tpa:active:";
    private static final Set<String> LOCKED_CMDS = Set.of("spawn", "afk", "home", "rtp", "warp", "back", "tpa", "tpahere");

    public record OnlinePresence(
            String uuid,
            String name,
            String shardId,
            String worldName,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            boolean flying
    ) {
    }

    public record TpaRequest(
            String requesterUuid,
            String requesterName,
            String requesterShard,
            String receiverUuid,
            String receiverName,
            String receiverShard,
            String kind,
            String token
    ) {
    }

    public record TpaPubSubMessage(
            String action,
            String targetUuid,
            String actorUuid,
            String actorName,
            String actorShard,
            String kind,
            String token,
            String worldName,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            boolean flying
    ) {
    }

    private enum MenuType {
        CONFIRM_SEND, CONFIRM_REQUEST
    }

    private static final class TpaMenuHolder implements InventoryHolder {
        final MenuType type;
        final OnlinePresence targetPresence;
        final String kind;
        Inventory inventory;

        TpaMenuHolder(MenuType type, OnlinePresence targetPresence, String kind) {
            this.type = type;
            this.targetPresence = targetPresence;
            this.kind = kind;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final GlotianCorePlugin plugin;
    private final Object fileLock = new Object();
    private final Set<UUID> teleportingPlayers = ConcurrentHashMap.newKeySet();
    private ScheduledTask presenceTask;

    public TpaSystem(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        ensureStorageFile();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        registerCommands();

        this.presenceTask = Bukkit.getAsyncScheduler().runAtFixedRate(plugin, task -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                publishPresence(p, false);
            }
        }, 500L, 2000L, TimeUnit.MILLISECONDS);
    }

    public void shutdown() {
        if (presenceTask != null) {
            presenceTask.cancel();
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                plugin.getRedisSync().del(REDIS_ONLINE_PREFIX + p.getName().toLowerCase(Locale.ROOT));
            } catch (Exception ignored) {
            }
        }
        teleportingPlayers.clear();
    }

    private File storageFile() {
        String rel = plugin.getConfig().getString("tpa.storage-file", "Data/tpa.txt");
        return new File(plugin.getDataFolder(), rel);
    }

    private void ensureStorageFile() {
        synchronized (fileLock) {
            try {
                File file = storageFile();
                if (file.getParentFile() != null && !file.getParentFile().exists()) {
                    file.getParentFile().mkdirs();
                }
                if (!file.exists()) {
                    Files.writeString(file.toPath(), "", StandardCharsets.UTF_8);
                }
            } catch (Exception ignored) {
            }
        }
    }

    private String getFileProp(String key) {
        ensureStorageFile();
        synchronized (fileLock) {
            try {
                for (String line : Files.readAllLines(storageFile().toPath(), StandardCharsets.UTF_8)) {
                    int idx = line.indexOf('=');
                    if (idx > 0 && line.substring(0, idx).equals(key)) {
                        return line.substring(idx + 1);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    private void setFileProp(String key, String val) {
        ensureStorageFile();
        synchronized (fileLock) {
            try {
                File file = storageFile();
                List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
                List<String> out = new ArrayList<>(lines.size() + 1);
                boolean found = false;
                for (String line : lines) {
                    int idx = line.indexOf('=');
                    if (idx > 0 && line.substring(0, idx).equals(key)) {
                        out.add(key + "=" + val);
                        found = true;
                    } else if (!line.isEmpty()) {
                        out.add(line);
                    }
                }
                if (!found) {
                    out.add(key + "=" + val);
                }
                Files.writeString(file.toPath(), String.join("\n", out), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
        }
    }

    private void registerCommands() {
        plugin.registerCommand(new Command("tpa", "Send a teleport request", "/tpa <player>", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("tpa.enabled", true)) {
                    sender.sendMessage(color("&cTPA is currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.tpa") || !(sender instanceof Player player)) {
                    return true;
                }
                if (args.length < 1) {
                    player.sendMessage(color(PREFIX + "&cUsage: /tpa <player>"));
                    return true;
                }
                player.getScheduler().run(plugin, t -> startRequestFlow(player, args[0], "tpa"), null);
                return true;
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                return tabPlayers(args);
            }
        });

        plugin.registerCommand(new Command("tpahere", "Ask a player to teleport to you", "/tpahere <player>", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("tpa.enabled", true)) {
                    sender.sendMessage(color("&cTPA is currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.tpa") || !(sender instanceof Player player)) {
                    return true;
                }
                if (args.length < 1) {
                    player.sendMessage(color(PREFIX + "&cUsage: /tpahere <player>"));
                    return true;
                }
                player.getScheduler().run(plugin, t -> startRequestFlow(player, args[0], "tpahere"), null);
                return true;
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                return tabPlayers(args);
            }
        });

        plugin.registerCommand(new Command("tpaccept", "Accept pending teleport request", "/tpaccept [player]", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!sender.hasPermission("glotian.tpa") || !(sender instanceof Player player)) {
                    return true;
                }
                player.getScheduler().run(plugin, t -> openPendingRequestGui(player), null);
                return true;
            }
        });

        plugin.registerCommand(new Command("tpadeny", "Deny pending teleport request", "/tpadeny [player]", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!sender.hasPermission("glotian.tpa") || !(sender instanceof Player player)) {
                    return true;
                }
                player.getScheduler().run(plugin, t -> denyPendingRequest(player), null);
                return true;
            }
        });

        plugin.registerCommand(new Command("lastlocation", "Check a player's last known location", "/lastlocation <player>", List.of("ll")) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!sender.hasPermission("staff.lastlocation")) {
                    sender.sendMessage(color("&cYou do not have permission to use this command."));
                    return true;
                }
                if (args.length < 1) {
                    sender.sendMessage(color(PREFIX + "&cUsage: /lastlocation <player>"));
                    return true;
                }
                OfflinePlayer target = Bukkit.getOfflinePlayer(args[0]);
                String u = target.getUniqueId().toString();
                Bukkit.getAsyncScheduler().runNow(plugin, task -> {
                    String raw = getLastLocationRaw(u);
                    if (raw.isEmpty()) {
                        sender.sendMessage(color(PREFIX + "&cNo last location found for &e" + args[0] + "&c."));
                        return;
                    }
                    String[] p = raw.split(",");
                    if (p.length < 6) {
                        sender.sendMessage(color(PREFIX + "&cNo last location found for &e" + args[0] + "&c."));
                        return;
                    }
                    long x = Math.round(Double.parseDouble(p[1]));
                    long y = Math.round(Double.parseDouble(p[2]));
                    long z = Math.round(Double.parseDouble(p[3]));
                    sender.sendMessage(color(PREFIX + "&aLast location of &e" + args[0]
                            + "&a: World: &f" + p[0] + " &aX: &f" + x + " &aY: &f" + y + " &aZ: &f" + z));
                });
                return true;
            }
        });
    }

    private List<String> tabPlayers(String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                names.add(p.getName());
            }
        }
        try {
            for (String key : plugin.getRedisSync().keys(REDIS_ONLINE_PREFIX + prefix + "*")) {
                String raw = plugin.getRedisSync().get(key);
                if (raw != null) {
                    OnlinePresence op = plugin.getGson().fromJson(raw, OnlinePresence.class);
                    if (op != null && !names.contains(op.name())) {
                        names.add(op.name());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return names;
    }

    private OnlinePresence resolvePresence(String name) {
        Player local = Bukkit.getPlayerExact(name);
        if (local == null) {
            local = Bukkit.getPlayer(name);
        }
        if (local != null && local.isOnline()) {
            Location l = local.getLocation();
            return new OnlinePresence(
                    local.getUniqueId().toString(),
                    local.getName(),
                    plugin.getShardId().toLowerCase(Locale.ROOT),
                    l.getWorld().getName(),
                    l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch(),
                    local.isFlying()
            );
        }
        try {
            String raw = plugin.getRedisSync().get(REDIS_ONLINE_PREFIX + name.toLowerCase(Locale.ROOT));
            if (raw != null && !raw.isEmpty()) {
                return plugin.getGson().fromJson(raw, OnlinePresence.class);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void publishPresence(Player p, boolean sync) {
        Location l = p.getLocation();
        if (l.getWorld() == null) return;
        OnlinePresence op = new OnlinePresence(
                p.getUniqueId().toString(),
                p.getName(),
                plugin.getShardId().toLowerCase(Locale.ROOT),
                l.getWorld().getName(),
                l.getX(), l.getY(), l.getZ(), l.getYaw(), l.getPitch(),
                p.isFlying()
        );
        String key = REDIS_ONLINE_PREFIX + p.getName().toLowerCase(Locale.ROOT);
        String json = plugin.getGson().toJson(op);
        try {
            if (sync) {
                plugin.getRedisSync().setex(key, 6L, json);
            } else {
                plugin.getRedisAsync().setex(key, 6L, json);
            }
        } catch (Exception ignored) {
        }
    }

    // =========================================================================
    // REQUEST / ACCEPT / DENY FLOW
    // =========================================================================

    private void startRequestFlow(Player requester, String targetName, String kind) {
        Bukkit.getAsyncScheduler().runNow(plugin, t -> {
            OnlinePresence target = resolvePresence(targetName);
            requester.getScheduler().run(plugin, rt -> {
                if (!requester.isOnline()) return;
                if (target == null) {
                    requester.sendMessage(color(PREFIX + "&cThat player is not online."));
                    return;
                }
                if (!canSend(requester, target, kind)) {
                    return;
                }
                openConfirmSendGui(requester, target, kind);
            }, null);
        });
    }

    private boolean canSend(Player requester, OnlinePresence receiver, String kind) {
        if (requester.getUniqueId().toString().equals(receiver.uuid())) {
            requester.sendMessage(color(PREFIX + "&cʏᴏᴜ ᴄᴀɴɴᴏᴛ ѕᴇɴᴅ ᴀ ᴛᴇʟᴇᴘᴏʀᴛ ʀᴇǫᴜᴇѕᴛ ᴛᴏ ʏᴏᴜʀѕᴇʟꜰ!"));
            return false;
        }
        try {
            if ("true".equals(plugin.getRedisSync().get(REDIS_ACTIVE_PREFIX + requester.getUniqueId()))) {
                requester.sendMessage(color(PREFIX + "&cʏᴏᴜ ᴀʟʀᴇᴀᴅʏ ʜᴀᴠᴇ ᴀ ᴘᴇɴᴅɪɴɢ ᴛᴇʟᴇᴘᴏʀᴛ ʀᴇǫᴜᴇѕᴛ! ᴘʟᴇᴀѕᴇ ᴡᴀɪᴛ ꜰᴏʀ ɪᴛ ᴛᴏ ᴇxᴘɪʀᴇ."));
                return false;
            }
        } catch (Exception ignored) {
        }

        String modeKey = "tpahere".equals(kind) ? ("tpahere_mode." + receiver.uuid()) : ("tpa_mode." + receiver.uuid());
        String mode = plugin.readBridgeSetting(modeKey);
        if (mode.isEmpty()) mode = "request";
        if ("off".equalsIgnoreCase(mode) || "false".equalsIgnoreCase(mode)) {
            requester.sendMessage(color(PREFIX + "&c" + receiver.name() + " ʜᴀѕ ᴅɪѕᴀʙʟᴇᴅ " + labelFor(kind) + " ʀᴇǫᴜᴇѕᴛѕ!"));
            return false;
        }
        return true;
    }

    private void dispatchRequest(Player requester, OnlinePresence receiver, String kind) {
        if (!canSend(requester, receiver, kind)) {
            return;
        }
        long expireSec = Math.max(5L, plugin.getConfig().getLong("tpa.expire-seconds", 30L));
        String token = System.currentTimeMillis() + "-" + ThreadLocalRandom.current().nextInt(1, 999999);
        TpaRequest req = new TpaRequest(
                requester.getUniqueId().toString(),
                requester.getName(),
                plugin.getShardId().toLowerCase(Locale.ROOT),
                receiver.uuid(),
                receiver.name(),
                receiver.shardId(),
                kind,
                token
        );

        String modeKey = "tpahere".equals(kind) ? ("tpahere_mode." + receiver.uuid()) : ("tpa_mode." + receiver.uuid());
        String mode = plugin.readBridgeSetting(modeKey);
        if ("auto".equalsIgnoreCase(mode)) {
            notifyAccepted(requester.getUniqueId(), requester.getName(), receiver.name(), kind);
            triggerExecution(req);
            return;
        }

        try {
            plugin.getRedisSync().setex(REDIS_REQ_PREFIX + receiver.uuid(), expireSec, plugin.getGson().toJson(req));
            plugin.getRedisSync().setex(REDIS_ACTIVE_PREFIX + requester.getUniqueId(), expireSec, "true");
        } catch (Exception ex) {
            requester.sendMessage(color(PREFIX + "&cUnable to send request right now."));
            return;
        }

        requester.sendMessage(color(PREFIX + "&7ѕᴇɴᴛ ᴀ " + labelFor(kind) + " ʀᴇǫᴜᴇѕᴛ ᴛᴏ &b" + receiver.name() + "&7."));

        Location rLoc = requester.getLocation();
        TpaPubSubMessage notify = new TpaPubSubMessage(
                "INCOMING", receiver.uuid(),
                requester.getUniqueId().toString(), requester.getName(), plugin.getShardId().toLowerCase(Locale.ROOT),
                kind, token, rLoc.getWorld().getName(),
                rLoc.getX(), rLoc.getY(), rLoc.getZ(), rLoc.getYaw(), rLoc.getPitch(),
                requester.isFlying()
        );
        handleOrPublish(notify, receiver.uuid());

        Bukkit.getAsyncScheduler().runDelayed(plugin, t -> {
            try {
                String currentRaw = plugin.getRedisSync().get(REDIS_REQ_PREFIX + receiver.uuid());
                if (currentRaw == null) return;
                TpaRequest current = plugin.getGson().fromJson(currentRaw, TpaRequest.class);
                if (current != null && token.equals(current.token())) {
                    plugin.getRedisSync().del(REDIS_REQ_PREFIX + receiver.uuid());
                    plugin.getRedisSync().del(REDIS_ACTIVE_PREFIX + requester.getUniqueId());
                    handleOrPublish(new TpaPubSubMessage("EXPIRED", receiver.uuid(), requester.getUniqueId().toString(),
                            requester.getName(), current.requesterShard(), kind, token, "", 0, 0, 0, 0, 0, false), receiver.uuid());
                    handleOrPublish(new TpaPubSubMessage("EXPIRED_SENDER", requester.getUniqueId().toString(), receiver.uuid(),
                            receiver.name(), current.receiverShard(), kind, token, "", 0, 0, 0, 0, 0, false), requester.getUniqueId().toString());
                }
            } catch (Exception ignored) {
            }
        }, expireSec, TimeUnit.SECONDS);
    }

    private void openPendingRequestGui(Player receiver) {
        TpaRequest req = readRequest(receiver.getUniqueId().toString());
        if (req == null) {
            receiver.sendMessage(color(PREFIX + "&cʏᴏᴜ ʜᴀᴠᴇ ɴᴏ ᴘᴇɴᴅɪɴɢ ᴛᴇʟᴇᴘᴏʀᴛ ʀᴇǫᴜᴇѕᴛѕ."));
            return;
        }
        OnlinePresence requesterPresence = resolvePresence(req.requesterName());
        if (requesterPresence == null) {
            receiver.sendMessage(color(PREFIX + "&cᴛʜᴇ ᴘʟᴀʏᴇʀ ᴡʜᴏ ѕᴇɴᴛ ᴛʜᴇ ʀᴇǫᴜᴇѕᴛ ɪѕ ɴᴏ ʟᴏɴɢᴇʀ ᴏɴʟɪɴᴇ."));
            clearRequest(req);
            return;
        }
        openConfirmRequestGui(receiver, requesterPresence, req.kind());
    }

    private void acceptPendingRequest(Player receiver) {
        TpaRequest req = readRequest(receiver.getUniqueId().toString());
        if (req == null) {
            receiver.sendMessage(color(PREFIX + "&cʏᴏᴜ ʜᴀᴠᴇ ɴᴏ ᴘᴇɴᴅɪɴɢ ᴛᴇʟᴇᴘᴏʀᴛ ʀᴇǫᴜᴇѕᴛѕ."));
            return;
        }
        OnlinePresence requesterPresence = resolvePresence(req.requesterName());
        if (requesterPresence == null) {
            receiver.sendMessage(color(PREFIX + "&cᴛʜᴇ ᴘʟᴀʏᴇʀ ᴡʜᴏ ѕᴇɴᴛ ᴛʜᴇ ʀᴇǫᴜᴇѕᴛ ɪѕ ɴᴏ ʟᴏɴɢᴇʀ ᴏɴʟɪɴᴇ."));
            clearRequest(req);
            return;
        }
        clearRequest(req);
        notifyAccepted(UUID.fromString(req.requesterUuid()), req.requesterName(), receiver.getName(), req.kind());
        receiver.playSound(receiver.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f, 1.5f);
        triggerExecution(req);
    }

    private void denyPendingRequest(Player receiver) {
        TpaRequest req = readRequest(receiver.getUniqueId().toString());
        if (req == null) {
            receiver.sendMessage(color(PREFIX + "&cʏᴏᴜ ʜᴀᴠᴇ ɴᴏ ᴘᴇɴᴅɪɴɢ ᴛᴇʟᴇᴘᴏʀᴛ ʀᴇǫᴜᴇѕᴛѕ."));
            return;
        }
        clearRequest(req);
        receiver.sendMessage(color(PREFIX + "&cʏᴏᴜ ᴅᴇɴɪᴇᴅ ᴛʜᴇ ᴛᴇʟᴇᴘᴏʀᴛ ʀᴇǫᴜᴇѕᴛ."));
        handleOrPublish(new TpaPubSubMessage("DENIED", req.requesterUuid(), receiver.getUniqueId().toString(),
                receiver.getName(), plugin.getShardId(), req.kind(), req.token(), "", 0, 0, 0, 0, 0, false), req.requesterUuid());
    }

    private void triggerExecution(TpaRequest req) {
        boolean moveReceiver = "tpahere".equals(req.kind());
        String movingUuid = moveReceiver ? req.receiverUuid() : req.requesterUuid();
        String targetUuid = moveReceiver ? req.requesterUuid() : req.receiverUuid();
        String targetName = moveReceiver ? req.requesterName() : req.receiverName();

        handleOrPublish(new TpaPubSubMessage(
                "EXECUTE", movingUuid, targetUuid, targetName, "", req.kind(), req.token(),
                "", 0, 0, 0, 0, 0, false
        ), movingUuid);
    }

    private void executeTpaLocal(Player movingPlayer, String targetName) {
        UUID movingUuid = movingPlayer.getUniqueId();
        Location startLoc = movingPlayer.getLocation().clone();
        teleportingPlayers.add(movingUuid);

        int seconds = Math.max(1, plugin.getConfig().getInt("tpa.countdown-seconds", 5));
        movingPlayer.sendMessage(color(PREFIX + "&7Teleporting in " + seconds + " seconds... Do not move!"));
        final int[] countdown = {seconds};

        movingPlayer.getScheduler().runAtFixedRate(plugin, task -> {
            if (!movingPlayer.isOnline()) {
                teleportingPlayers.remove(movingUuid);
                task.cancel();
                return;
            }
            if (!movingPlayer.getWorld().equals(startLoc.getWorld())
                    || movingPlayer.getLocation().distanceSquared(startLoc) > 0.25) {
                teleportingPlayers.remove(movingUuid);
                movingPlayer.sendMessage(color(PREFIX + "&cTeleportation cancelled because you moved!"));
                movingPlayer.sendActionBar(color("&c✖ Teleport cancelled!"));
                task.cancel();
                return;
            }

            if (countdown[0] <= 0) {
                teleportingPlayers.remove(movingUuid);
                task.cancel();
                finishTpaTeleport(movingPlayer, targetName);
                return;
            }

            movingPlayer.sendActionBar(color("&e⚡ Teleporting in &c" + countdown[0] + " &eseconds..."));
            movingPlayer.playSound(movingPlayer.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
            countdown[0]--;
        }, () -> teleportingPlayers.remove(movingUuid), 1L, 20L);
    }

    private void finishTpaTeleport(Player movingPlayer, String targetName) {
        OnlinePresence target = resolvePresence(targetName);
        if (target == null) {
            movingPlayer.sendMessage(color(PREFIX + "&cTarget player went offline."));
            return;
        }
        setLastLocation(movingPlayer.getUniqueId().toString(), movingPlayer.getLocation());

        Player localTarget = Bukkit.getPlayer(UUID.fromString(target.uuid()));
        if (localTarget != null && localTarget.isOnline()) {
            Location dest = localTarget.getLocation();
            dest.getWorld().getChunkAtAsync(dest.getBlockX() >> 4, dest.getBlockZ() >> 4).thenAccept(chunk -> {
                if (!movingPlayer.isOnline()) return;
                movingPlayer.teleportAsync(dest).thenAccept(ok -> {
                    if (movingPlayer.isOnline()) {
                        movingPlayer.getScheduler().run(plugin, t -> {
                            movingPlayer.playSound(movingPlayer.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.0f);
                            movingPlayer.sendActionBar(color("&a✔ Teleported successfully!"));
                            movingPlayer.sendMessage(color(PREFIX + "&aᴛᴇʟᴇᴘᴏʀᴛᴇᴅ ѕᴜᴄᴄᴇѕѕꜰᴜʟʟʏ!"));
                        }, null);
                    }
                    if (localTarget.isOnline()) {
                        localTarget.getScheduler().run(plugin, t ->
                                localTarget.sendMessage(color(PREFIX + "&aᴛᴇʟᴇᴘᴏʀᴛ ᴄᴏᴍᴘʟᴇᴛᴇ!")), null);
                    }
                });
            });
            return;
        }

        String targetShard = target.shardId();
        if (plugin.getGridManager().isMaintenance(targetShard)
                && !movingPlayer.hasPermission(SeamBoundaryEngine.PERM_MAINT_BYPASS)) {
            movingPlayer.sendMessage(plugin.parseMiniMessage("<#FF2222>" + SeamBoundaryEngine.MSG_MAINTENANCE));
            return;
        }

        World w = Bukkit.getWorld(target.worldName());
        if (w == null) w = Bukkit.getWorlds().getFirst();
        Location remoteDest = new Location(w, target.x(), target.y(), target.z(), target.yaw(), target.pitch());
        handleOrPublish(new TpaPubSubMessage("COMPLETE_TARGET", target.uuid(), movingPlayer.getUniqueId().toString(),
                movingPlayer.getName(), plugin.getShardId(), "", "", "", 0, 0, 0, 0, 0, false), target.uuid());
        plugin.getAtomicTransferEngine().initiateAtomicTransfer(movingPlayer, remoteDest, targetShard);
    }

    // =========================================================================
    // PUBSUB DISPATCHER FOR CROSS-SHARD TPA
    // =========================================================================

    private void handleOrPublish(TpaPubSubMessage msg, String targetUuidStr) {
        UUID targetUuid = UUID.fromString(targetUuidStr);
        Player local = Bukkit.getPlayer(targetUuid);
        if (local != null && local.isOnline()) {
            handleLocalMessage(local, msg);
            return;
        }
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_TPA, plugin.getGson().toJson(msg));
    }

    public void handlePubSubMessage(String json) {
        TpaPubSubMessage msg;
        try {
            msg = plugin.getGson().fromJson(json, TpaPubSubMessage.class);
        } catch (Exception ex) {
            return;
        }
        if (msg == null || msg.targetUuid() == null) return;
        Player local = Bukkit.getPlayer(UUID.fromString(msg.targetUuid()));
        if (local != null && local.isOnline()) {
            handleLocalMessage(local, msg);
        }
    }

    private void handleLocalMessage(Player target, TpaPubSubMessage msg) {
        target.getScheduler().run(plugin, t -> {
            if (!target.isOnline()) return;
            switch (msg.action()) {
                case "INCOMING" -> {
                    String label = labelFor(msg.kind());
                    target.sendActionBar(color("&e" + msg.actorName() + " &7ѕᴇɴᴛ ʏᴏᴜ ᴀ &b" + label + " &7ʀᴇǫᴜᴇѕᴛ"));
                    Component clickable = color("&b[" + label + "] ʀᴇǫᴜᴇѕᴛ &e" + msg.actorName() + " &8| &a&l[ᴄʟɪᴄᴋ ʜᴇʀᴇ]")
                            .clickEvent(ClickEvent.runCommand("/tpaccept"))
                            .hoverEvent(HoverEvent.showText(color("&aᴄʟɪᴄᴋ ᴛᴏ ᴏᴘᴇɴ ᴛʜᴇ ᴍᴇɴᴜ!")));
                    target.sendMessage(clickable);
                    target.playSound(target.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);

                    if (plugin.getConfig().getBoolean("tpa.auto-open-menu", true)) {
                        OnlinePresence reqPresence = new OnlinePresence(
                                msg.actorUuid(), msg.actorName(), msg.actorShard(),
                                msg.worldName(), msg.x(), msg.y(), msg.z(), msg.yaw(), msg.pitch(), msg.flying()
                        );
                        openConfirmRequestGui(target, reqPresence, msg.kind());
                    }
                }
                case "ACCEPTED" -> {
                    String label = labelFor(msg.kind());
                    target.sendActionBar(color("&a✔ &e" + msg.actorName() + " &aʜᴀѕ ᴀᴄᴄᴇᴘᴛᴇᴅ ᴛʜᴇ " + label));
                    target.sendMessage(color(PREFIX + "&e" + msg.actorName() + " &aʜᴀѕ ᴀᴄᴄᴇᴘᴛᴇᴅ ᴛʜᴇ " + label + "!"));
                    target.playSound(target.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f, 1.5f);
                }
                case "DENIED" -> {
                    String label = labelFor(msg.kind());
                    target.sendMessage(color(PREFIX + "&cʏᴏᴜʀ " + label + " ʀᴇǫᴜᴇѕᴛ ᴡᴀѕ ᴅᴇɴɪᴇᴅ ʙʏ &b" + msg.actorName() + "&c."));
                    target.sendActionBar(color("&c✖ &e" + msg.actorName() + " &cʜᴀѕ ᴅᴇɴɪᴇᴅ ᴛʜᴇ " + label));
                    target.playSound(target.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1.0f, 0.7f);
                }
                case "EXPIRED" -> {
                    if (target.getOpenInventory().getTopInventory().getHolder() instanceof TpaMenuHolder holder
                            && holder.type == MenuType.CONFIRM_REQUEST) {
                        target.closeInventory();
                    }
                    target.sendMessage(color(PREFIX + "&cᴛʜᴇ " + labelFor(msg.kind()) + " ʀᴇǫᴜᴇѕᴛ ꜰʀᴏᴍ &b" + msg.actorName() + " &cʜᴀѕ ᴇxᴘɪʀᴇᴅ."));
                }
                case "EXPIRED_SENDER" ->
                        target.sendMessage(color(PREFIX + "&cʏᴏᴜʀ " + labelFor(msg.kind()) + " ʀᴇǫᴜᴇѕᴛ ᴛᴏ &b" + msg.actorName() + " &cʜᴀѕ ᴇxᴘɪʀᴇᴅ."));
                case "EXECUTE" -> executeTpaLocal(target, msg.actorName());
                case "COMPLETE_TARGET" -> target.sendMessage(color(PREFIX + "&aᴛᴇʟᴇᴘᴏʀᴛ ᴄᴏᴍᴘʟᴇᴛᴇ!"));
            }
        }, null);
    }

    private void notifyAccepted(UUID requesterUuid, String requesterName, String accepterName, String kind) {
        handleOrPublish(new TpaPubSubMessage("ACCEPTED", requesterUuid.toString(), "", accepterName,
                plugin.getShardId(), kind, "", "", 0, 0, 0, 0, 0, false), requesterUuid.toString());
    }

    // =========================================================================
    // MENUS
    // =========================================================================

    private void openConfirmSendGui(Player requester, OnlinePresence receiver, String kind) {
        TpaMenuHolder holder = new TpaMenuHolder(MenuType.CONFIRM_SEND, receiver, kind);
        Inventory inv = Bukkit.createInventory(holder, 27, color("ᴄᴏɴꜰɪʀᴍ ѕᴇɴᴅ"));
        holder.inventory = inv;

        inv.setItem(10, makeItem(Material.RED_WOOL, "&c&lᴄᴀɴᴄᴇʟ", List.of("&7ᴄʟɪᴄᴋ ᴛᴏ ᴄᴀɴᴄᴇʟ.")));
        inv.setItem(12, makeDimensionItem(receiver.worldName(), "&7" + receiver.name() + " ɪѕ ɪɴ: &f"));
        inv.setItem(13, makeHead(receiver.uuid(), receiver.name(), "&b&l" + receiver.name(), "&7ᴛᴀʀɢᴇᴛ ᴘʟᴀʏᴇʀ"));
        inv.setItem(14, makeItem(Material.FEATHER, "&f&lꜰʟɪɢʜᴛ ѕᴛᴀᴛᴜѕ",
                List.of("&7" + receiver.name() + ": " + (receiver.flying() ? "&aꜰʟʏɪɴɢ" : "&cɴᴏᴛ ꜰʟʏɪɴɢ"))));
        inv.setItem(16, makeItem(Material.LIME_WOOL, "&a&lᴄᴏɴꜰɪʀᴍ", List.of("&7ᴄʟɪᴄᴋ ᴛᴏ ѕᴇɴᴅ ᴛʜᴇ ʀᴇǫᴜᴇѕᴛ.")));

        requester.openInventory(inv);
    }

    private void openConfirmRequestGui(Player receiver, OnlinePresence requester, String kind) {
        TpaMenuHolder holder = new TpaMenuHolder(MenuType.CONFIRM_REQUEST, requester, kind);
        Inventory inv = Bukkit.createInventory(holder, 27, color("ᴄᴏɴꜰɪʀᴍ ʀᴇǫᴜᴇѕᴛ"));
        holder.inventory = inv;

        inv.setItem(10, makeItem(Material.RED_WOOL, "&c&lᴅᴇɴʏ", List.of("&7ᴄʟɪᴄᴋ ᴛᴏ ᴅᴇɴʏ.")));
        inv.setItem(12, makeDimensionItem(requester.worldName(), "&7ᴅɪᴍᴇɴѕɪᴏɴ: &f"));
        inv.setItem(13, makeHead(requester.uuid(), requester.name(), "&b&l" + requester.name(), "&7ᴄʜᴇᴄᴋ ʀᴇǫᴜᴇѕᴛ ᴅᴇᴛᴀɪʟѕ!"));
        inv.setItem(14, makeItem(Material.FEATHER, "&f&lꜰʟɪɢʜᴛ ѕᴛᴀᴛᴜѕ",
                List.of("&7ѕᴛᴀᴛᴜѕ: " + (requester.flying() ? "&aꜰʟʏɪɴɢ" : "&cɴᴏᴛ ꜰʟʏɪɴɢ"))));
        inv.setItem(16, makeItem(Material.LIME_WOOL, "&a&lᴀᴄᴄᴇᴘᴛ", List.of("&7ᴄʟɪᴄᴋ ᴛᴏ ᴀᴄᴄᴇᴘᴛ.")));

        receiver.openInventory(inv);
    }

    private ItemStack makeDimensionItem(String worldName, String lorePrefix) {
        String lower = worldName.toLowerCase(Locale.ROOT);
        Material mat;
        String dimName;
        if (lower.equals("afk")) {
            mat = Material.AMETHYST_BLOCK;
            dimName = "&5&lᴀꜰᴋ ᴢᴏɴᴇ";
        } else if (lower.contains("spawn")) {
            mat = Material.IRON_BLOCK;
            dimName = "&fѕᴘᴀᴡɴ";
        } else if (lower.contains("nether")) {
            mat = Material.NETHERRACK;
            dimName = "&cɴᴇᴛʜᴇʀ";
        } else if (lower.contains("end")) {
            mat = Material.END_STONE;
            dimName = "&5ᴛʜᴇ ᴇɴᴅ";
        } else {
            mat = Material.GRASS_BLOCK;
            dimName = "&aᴏᴠᴇʀᴡᴏʀʟᴅ";
        }
        return makeItem(mat, "&a&lᴅɪᴍᴇɴѕɪᴏɴ", List.of(lorePrefix + dimName));
    }

    private ItemStack makeHead(String uuidStr, String name, String display, String loreLine) {
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        if (meta != null) {
            try {
                meta.setPlayerProfile(Bukkit.createProfile(UUID.fromString(uuidStr), name));
            } catch (Exception ignored) {
            }
            meta.displayName(color(display));
            meta.lore(List.of(color(loreLine)));
            head.setItemMeta(meta);
        }
        return head;
    }

    // =========================================================================
    // EVENTS & PERSISTENCE
    // =========================================================================

    @EventHandler
    public void onMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof TpaMenuHolder holder)) return;

        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;

        int slot = event.getSlot();
        if (holder.type == MenuType.CONFIRM_REQUEST) {
            if (slot == 10) {
                player.closeInventory();
                denyPendingRequest(player);
            } else if (slot == 16) {
                player.closeInventory();
                acceptPendingRequest(player);
            }
            return;
        }

        if (slot == 10) {
            player.closeInventory();
            player.sendMessage(color(PREFIX + "&cʀᴇǫᴜᴇѕᴛ ᴄᴀɴᴄᴇʟʟᴇᴅ."));
        } else if (slot == 16) {
            player.closeInventory();
            dispatchRequest(player, holder.targetPresence, holder.kind);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommandDuringCountdown(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!teleportingPlayers.contains(player.getUniqueId())) {
            return;
        }
        String raw = event.getMessage().toLowerCase(Locale.ROOT);
        String base = raw.startsWith("/") ? raw.substring(1) : raw;
        int space = base.indexOf(' ');
        String cmd = space > 0 ? base.substring(0, space) : base;
        for (String blocked : LOCKED_CMDS) {
            if (cmd.contains(blocked)) {
                event.setCancelled(true);
                player.sendMessage(color(PREFIX + "&cʏᴏᴜ ᴄᴀɴɴᴏᴛ ᴜѕᴇ &e/" + cmd + " &cwhile in teleportation countdown!"));
                return;
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        publishPresence(event.getPlayer(), false);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        teleportingPlayers.remove(uuid);
        setLastLocation(uuid.toString(), p.getLocation());
        try {
            plugin.getRedisAsync().del(REDIS_ONLINE_PREFIX + p.getName().toLowerCase(Locale.ROOT));
        } catch (Exception ignored) {
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        setLastLocation(victim.getUniqueId().toString(), victim.getLocation());
    }

    private void setLastLocation(String uuidStr, Location loc) {
        if (loc == null || loc.getWorld() == null) return;
        String val = loc.getWorld().getName() + "," + loc.getX() + "," + loc.getY() + "," + loc.getZ()
                + "," + loc.getYaw() + "," + loc.getPitch();
        Bukkit.getAsyncScheduler().runNow(plugin, t -> {
            setFileProp("lastloc." + uuidStr, val);
            try {
                plugin.getRedisSync().set(REDIS_LASTLOC_PREFIX + uuidStr, val);
            } catch (Exception ignored) {
            }
        });
    }

    private String getLastLocationRaw(String uuidStr) {
        try {
            String fromRedis = plugin.getRedisSync().get(REDIS_LASTLOC_PREFIX + uuidStr);
            if (fromRedis != null && !fromRedis.isEmpty()) {
                return fromRedis;
            }
        } catch (Exception ignored) {
        }
        return getFileProp("lastloc." + uuidStr);
    }

    private TpaRequest readRequest(String receiverUuid) {
        try {
            String raw = plugin.getRedisSync().get(REDIS_REQ_PREFIX + receiverUuid);
            return (raw == null || raw.isEmpty()) ? null : plugin.getGson().fromJson(raw, TpaRequest.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private void clearRequest(TpaRequest req) {
        try {
            plugin.getRedisSync().del(REDIS_REQ_PREFIX + req.receiverUuid(), REDIS_ACTIVE_PREFIX + req.requesterUuid());
        } catch (Exception ignored) {
        }
    }

    private static String labelFor(String kind) {
        return "tpahere".equalsIgnoreCase(kind) ? "ᴛᴘᴀʜᴇʀᴇ" : "ᴛᴘᴀ";
    }

    private ItemStack makeItem(Material mat, String name, List<String> loreLines) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(color(name));
            if (!loreLines.isEmpty()) {
                List<Component> lore = new ArrayList<>(loreLines.size());
                for (String line : loreLines) {
                    lore.add(color(line));
                }
                meta.lore(lore);
            }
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
