package dev.glotian.core.home;

import com.google.gson.reflect.TypeToken;
import dev.glotian.core.GlotianCorePlugin;
import dev.glotian.core.grid.GridManager;
import dev.glotian.core.seam.SeamBoundaryEngine;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.io.File;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class HomeSystem implements Listener {

    private static final LegacyComponentSerializer AMPERSAND = LegacyComponentSerializer.legacyAmpersand();
    private static final String REDIS_HOMES_PREFIX = "glotian:homes:";
    private static final Type HOMES_MAP_TYPE = new TypeToken<Map<Integer, HomeEntry>>() {}.getType();
    private static final List<String> RANK_5_PERMS = List.of(
            "donutsmp.homes.5", "glotian.homes.5", "glotian.admin",
            "group.owner", "group.manager", "group.sradmin", "group.senior_admin", "group.sradm",
            "group.admin", "group.administrator", "group.srmod", "group.senior_mod",
            "group.mod", "group.moderator", "group.inferno", "group.inferno+", "group.inferno++"
    );

    public record HomeEntry(
            double x,
            double y,
            double z,
            String worldName,
            float yaw,
            float pitch,
            String name,
            String shardId
    ) {
    }

    private enum MenuType {
        DASHBOARD, CONFIRM_DELETE
    }

    private static final class HomeMenuHolder implements InventoryHolder {
        final MenuType type;
        Inventory inventory;

        HomeMenuHolder(MenuType type) {
            this.type = type;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final GlotianCorePlugin plugin;
    private final Object fileLock = new Object();
    private final ConcurrentHashMap<UUID, Map<Integer, HomeEntry>> homesCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> pendingDelete = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> renamingSlot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> activeCountdowns = new ConcurrentHashMap<>();

    public HomeSystem(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        ensureStorageFile();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        registerCommands();
        for (Player online : Bukkit.getOnlinePlayers()) {
            loadHomesAsync(online.getUniqueId());
        }
    }

    public void shutdown() {
        for (ScheduledTask task : activeCountdowns.values()) {
            task.cancel();
        }
        activeCountdowns.clear();
        pendingDelete.clear();
        renamingSlot.clear();
        homesCache.clear();
    }

    private File storageFile() {
        String rel = plugin.getConfig().getString("homes.storage-file", "Data/home.txt");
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

    private Map<String, String> readAllFileProps() {
        ensureStorageFile();
        Map<String, String> props = new LinkedHashMap<>();
        synchronized (fileLock) {
            try {
                List<String> lines = Files.readAllLines(storageFile().toPath(), StandardCharsets.UTF_8);
                for (String line : lines) {
                    int idx = line.indexOf('=');
                    if (idx > 0) {
                        props.put(line.substring(0, idx), line.substring(idx + 1));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return props;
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

    private void removeFileProp(String key) {
        ensureStorageFile();
        synchronized (fileLock) {
            try {
                File file = storageFile();
                List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
                List<String> out = new ArrayList<>(lines.size());
                for (String line : lines) {
                    int idx = line.indexOf('=');
                    if (idx > 0 && line.substring(0, idx).equals(key)) {
                        continue;
                    }
                    if (!line.isEmpty()) {
                        out.add(line);
                    }
                }
                Files.writeString(file.toPath(), String.join("\n", out), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
        }
    }

    private void loadHomesAsync(UUID uuid) {
        Bukkit.getAsyncScheduler().runNow(plugin, task -> loadHomesBlocking(uuid));
    }

    private Map<Integer, HomeEntry> loadHomesBlocking(UUID uuid) {
        Map<Integer, HomeEntry> result = new ConcurrentHashMap<>();

        try {
            String raw = plugin.getRedisSync().get(REDIS_HOMES_PREFIX + uuid);
            if (raw != null && !raw.isEmpty()) {
                Map<Integer, HomeEntry> parsed = plugin.getGson().fromJson(raw, HOMES_MAP_TYPE);
                if (parsed != null) {
                    result.putAll(parsed);
                    syncMapToFile(uuid, result);
                    homesCache.put(uuid, result);
                    return result;
                }
            }
        } catch (Exception ignored) {
        }

        Map<String, String> fileProps = readAllFileProps();
        for (int id = 1; id <= 5; id++) {
            String locStr = fileProps.get("home." + uuid + "." + id);
            if (locStr != null && !locStr.isEmpty()) {
                String[] p = locStr.split(",");
                if (p.length >= 6) {
                    try {
                        double x = Double.parseDouble(p[0]);
                        double y = Double.parseDouble(p[1]);
                        double z = Double.parseDouble(p[2]);
                        String worldName = p[3];
                        float yaw = Float.parseFloat(p[4]);
                        float pitch = Float.parseFloat(p[5]);
                        String shard = p.length >= 7 ? p[6] : plugin.getShardId();
                        String hName = fileProps.getOrDefault("homename." + uuid + "." + id, "Home " + id);
                        result.put(id, new HomeEntry(x, y, z, worldName, yaw, pitch, hName, shard));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }

        homesCache.put(uuid, result);
        if (!result.isEmpty()) {
            saveMapToRedisAsync(uuid, result);
        }
        return result;
    }

    private Map<Integer, HomeEntry> getOrLoadHomes(UUID uuid) {
        Map<Integer, HomeEntry> cached = homesCache.get(uuid);
        if (cached != null) {
            return cached;
        }
        return loadHomesBlocking(uuid);
    }

    private void syncMapToFile(UUID uuid, Map<Integer, HomeEntry> map) {
        for (int id = 1; id <= 5; id++) {
            HomeEntry entry = map.get(id);
            if (entry != null) {
                String locData = entry.x() + "," + entry.y() + "," + entry.z() + ","
                        + entry.worldName() + "," + entry.yaw() + "," + entry.pitch() + "," + entry.shardId();
                setFileProp("home." + uuid + "." + id, locData);
                setFileProp("homename." + uuid + "." + id, entry.name());
            } else {
                removeFileProp("home." + uuid + "." + id);
                removeFileProp("homename." + uuid + "." + id);
            }
        }
    }

    private void saveMapToRedisAsync(UUID uuid, Map<Integer, HomeEntry> map) {
        try {
            plugin.getRedisAsync().set(REDIS_HOMES_PREFIX + uuid, plugin.getGson().toJson(map));
        } catch (Exception ignored) {
        }
    }

    private int getMaxHomes(Player player) {
        if (player.isOp()) {
            return 5;
        }
        for (String perm : RANK_5_PERMS) {
            if (player.hasPermission(perm)) {
                return 5;
            }
        }
        if (player.hasPermission("donutsmp.homes.4") || player.hasPermission("glotian.homes.4")) {
            return 4;
        }
        return Math.max(1, plugin.getConfig().getInt("homes.default-max", 3));
    }

    private void registerCommands() {
        plugin.registerCommand(new Command("home", "Open homes dashboard", "/home", List.of("homes")) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("homes.enabled", true)) {
                    sender.sendMessage(color("&cHomes are currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.home")) {
                    sender.sendMessage(color("&cNo permission."));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(color("&cOnly players can use /home."));
                    return true;
                }
                player.getScheduler().run(plugin, t -> {
                    if (player.isOnline()) {
                        handleHomeCommand(player, args);
                    }
                }, null);
                return true;
            }
        });

        plugin.registerCommand(new Command("sethome", "Set a home slot", "/sethome [1-5] [name]", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("homes.enabled", true)) {
                    sender.sendMessage(color("&cHomes are currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.home")) {
                    sender.sendMessage(color("&cNo permission."));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(color("&cOnly players can use /sethome."));
                    return true;
                }
                player.getScheduler().run(plugin, t -> {
                    if (player.isOnline()) {
                        handleSetHomeCommand(player, args);
                    }
                }, null);
                return true;
            }
        });

        plugin.registerCommand(new Command("delhome", "Delete a home slot", "/delhome <1-5>", List.of()) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!plugin.getConfig().getBoolean("homes.enabled", true)) {
                    sender.sendMessage(color("&cHomes are currently disabled."));
                    return true;
                }
                if (!sender.hasPermission("glotian.home")) {
                    sender.sendMessage(color("&cNo permission."));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(color("&cOnly players can use /delhome."));
                    return true;
                }
                player.getScheduler().run(plugin, t -> {
                    if (player.isOnline()) {
                        handleDelHomeCommand(player, args);
                    }
                }, null);
                return true;
            }
        });
    }

    private void handleHomeCommand(Player player, String[] args) {
        UUID uuid = player.getUniqueId();
        if (args.length >= 2 && "delete".equalsIgnoreCase(args[0]) && "confirm".equalsIgnoreCase(args[1])) {
            Integer id = pendingDelete.remove(uuid);
            if (id == null) {
                player.sendMessage(color("&cYou have no pending home deletion!"));
                return;
            }
            deleteHomeSlot(uuid, id);
            player.sendMessage(color("&c&lDELETED! &7Home " + id + " has been removed."));
            player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 0.5f, 1.0f);
            return;
        }
        openDashboard(player);
    }

    private void handleSetHomeCommand(Player player, String[] args) {
        UUID uuid = player.getUniqueId();
        int max = getMaxHomes(player);
        Map<Integer, HomeEntry> map = getOrLoadHomes(uuid);

        int target = 0;
        if (args.length >= 1) {
            try {
                int parsed = Integer.parseInt(args[0]);
                if (parsed >= 1 && parsed <= max) {
                    target = parsed;
                } else {
                    player.sendMessage(color("&cInvalid slot! Your rank max is " + max + "."));
                    return;
                }
            } catch (NumberFormatException ex) {
                player.sendMessage(color("&cUsage: /sethome [1-" + max + "] [name]"));
                return;
            }
        } else {
            for (int i = 1; i <= max; i++) {
                if (!map.containsKey(i)) {
                    target = i;
                    break;
                }
            }
            if (target == 0) {
                player.sendMessage(color("&cYou have reached your maximum home limit!"));
                return;
            }
        }

        String homeName;
        if (args.length >= 2) {
            homeName = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
        } else {
            HomeEntry prev = map.get(target);
            homeName = (prev != null && prev.name() != null) ? prev.name() : ("Home " + target);
        }

        Location loc = player.getLocation();
        HomeEntry entry = new HomeEntry(
                loc.getX(),
                loc.getY(),
                loc.getZ(),
                loc.getWorld().getName(),
                loc.getYaw(),
                loc.getPitch(),
                homeName,
                plugin.getShardId().toLowerCase(Locale.ROOT)
        );
        map.put(target, entry);

        String locData = entry.x() + "," + entry.y() + "," + entry.z() + ","
                + entry.worldName() + "," + entry.yaw() + "," + entry.pitch() + "," + entry.shardId();
        final int slot = target;
        Bukkit.getAsyncScheduler().runNow(plugin, t -> {
            setFileProp("home." + uuid + "." + slot, locData);
            setFileProp("homename." + uuid + "." + slot, homeName);
            saveMapToRedisAsync(uuid, map);
        });

        player.sendMessage(color("&a&lSUCCESS! &7Home " + target + " has been set."));
    }

    private void handleDelHomeCommand(Player player, String[] args) {
        if (args.length < 1) {
            player.sendMessage(color("&cUsage: /delhome <1-5>"));
            return;
        }
        int slot;
        try {
            slot = Integer.parseInt(args[0]);
        } catch (NumberFormatException ex) {
            player.sendMessage(color("&cUsage: /delhome <1-5>"));
            return;
        }
        UUID uuid = player.getUniqueId();
        Map<Integer, HomeEntry> map = getOrLoadHomes(uuid);
        HomeEntry entry = map.get(slot);
        if (entry == null) {
            player.sendMessage(color("&cYou don't have a home set at slot " + slot + "!"));
            return;
        }
        pendingDelete.put(uuid, slot);
        String name = entry.name() != null ? entry.name() : ("Home " + slot);
        player.sendMessage(color("&cAre you sure you want to delete &e" + name + "&c? Type &e/home delete confirm &cto confirm."));
    }

    private void deleteHomeSlot(UUID uuid, int id) {
        Map<Integer, HomeEntry> map = getOrLoadHomes(uuid);
        map.remove(id);
        Bukkit.getAsyncScheduler().runNow(plugin, t -> {
            removeFileProp("home." + uuid + "." + id);
            removeFileProp("homename." + uuid + "." + id);
            saveMapToRedisAsync(uuid, map);
        });
    }

    private void openDashboard(Player player) {
        UUID uuid = player.getUniqueId();
        Map<Integer, HomeEntry> map = getOrLoadHomes(uuid);
        int max = getMaxHomes(player);

        HomeMenuHolder holder = new HomeMenuHolder(MenuType.DASHBOARD);
        Inventory inv = Bukkit.createInventory(holder, 36, color("&8ʜᴏᴍᴇѕ"));
        holder.inventory = inv;

        inv.setItem(10, makeItem(Material.RED_BANNER, "&c&lᴛᴇᴀᴍ ʜᴏᴍᴇ", List.of("&7Click to teleport to your team home.")));
        inv.setItem(19, makeItem(Material.RED_DYE, "&c&lᴅᴇʟᴇᴛᴇ ᴛᴇᴀᴍ ʜᴏᴍᴇ", List.of("&7Click to delete your team home.")));

        int bedSlot = 12;
        int dyeSlot = 21;
        for (int id = 1; id <= 5; id++) {
            HomeEntry entry = map.get(id);
            String homeName = (entry != null && entry.name() != null) ? entry.name() : ("Home " + id);

            if (id <= max) {
                if (entry != null) {
                    inv.setItem(bedSlot, makeItem(Material.LIGHT_BLUE_BED, "&b&l" + homeName,
                            List.of("&7Left-Click: Teleport (5s Countdown)", "&7Right-Click: Rename")));
                    inv.setItem(dyeSlot, makeItem(Material.BLUE_DYE, "&c&lᴅᴇʟᴇᴛᴇ " + homeName, List.of()));
                } else {
                    inv.setItem(bedSlot, makeItem(Material.GRAY_BED, "&7&lѕᴇᴛ ʜᴏᴍᴇ " + id,
                            List.of("&7Click to set this home.")));
                    inv.setItem(dyeSlot, makeItem(Material.GRAY_DYE, "&7ᴇᴍᴘᴛʏ ѕʟᴏᴛ", List.of()));
                }
            } else {
                inv.setItem(bedSlot, makeItem(Material.GRAY_BED, "&c&lʟᴏᴄᴋᴇᴅ ʜᴏᴍᴇ " + id,
                        List.of("&7Requires a higher rank.")));
                inv.setItem(dyeSlot, makeItem(Material.GRAY_DYE, "&c&lʟᴏᴄᴋᴇᴅ", List.of()));
            }
            bedSlot++;
            dyeSlot++;
        }

        player.openInventory(inv);
    }

    private void openConfirmDeleteMenu(Player player, int id, String name) {
        HomeMenuHolder holder = new HomeMenuHolder(MenuType.CONFIRM_DELETE);
        Inventory inv = Bukkit.createInventory(holder, 27, color("&8Confirm Home Deletion"));
        holder.inventory = inv;

        ItemStack pane = makeItem(Material.GRAY_STAINED_GLASS_PANE, "&7", List.of());
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, pane);
        }

        inv.setItem(11, makeItem(Material.RED_WOOL, "&c&lCancel", List.of("&7Click to cancel and go back.")));
        inv.setItem(13, makeItem(Material.LIGHT_BLUE_BED, "&b&l" + name,
                List.of("&7Slot: &e" + id, "", "&cAre you sure you want to delete this home?")));
        inv.setItem(15, makeItem(Material.LIME_WOOL, "&a&lConfirm Deletion",
                List.of("&7Click to permanently delete &e" + name + "&7.", "", "&7Alternatively, type &e/home delete confirm")));

        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f, 1.0f);
        player.openInventory(inv);
    }

    private void startHomeTeleport(Player player, HomeEntry entry) {
        UUID uuid = player.getUniqueId();
        ScheduledTask existing = activeCountdowns.remove(uuid);
        if (existing != null) {
            existing.cancel();
        }

        String displayName = entry.name() != null ? entry.name() : "Home";
        Location startLoc = player.getLocation().clone();
        int seconds = Math.max(1, plugin.getConfig().getInt("homes.countdown-seconds", 5));
        final int[] remaining = {seconds};

        player.sendMessage(color("&a[Homes] &7Teleporting to &e" + displayName + " &7in &e" + seconds + " seconds&7. Do not move!"));

        ScheduledTask task = player.getScheduler().runAtFixedRate(plugin, scheduled -> {
            if (!player.isOnline()) {
                activeCountdowns.remove(uuid);
                scheduled.cancel();
                return;
            }
            if (!player.getWorld().equals(startLoc.getWorld())
                    || player.getLocation().distanceSquared(startLoc) > 0.25) {
                activeCountdowns.remove(uuid);
                player.sendMessage(color("&c[Homes] &7Teleportation cancelled because you moved!"));
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 0.5f, 1.0f);
                scheduled.cancel();
                return;
            }

            if (remaining[0] <= 0) {
                activeCountdowns.remove(uuid);
                scheduled.cancel();
                executeHomeTeleport(player, entry, displayName);
                return;
            }

            player.sendMessage(color("&7Teleporting in &e" + remaining[0] + "..."));
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f, 1.2f);
            remaining[0]--;
        }, () -> activeCountdowns.remove(uuid), 1L, 20L);

        if (task != null) {
            activeCountdowns.put(uuid, task);
        }
    }

    private void executeHomeTeleport(Player player, HomeEntry entry, String displayName) {
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            world = Bukkit.getWorlds().getFirst();
        }
        Location targetLoc = new Location(world, entry.x(), entry.y(), entry.z(), entry.yaw(), entry.pitch());

        GridManager grid = plugin.getGridManager();
        Optional<GridManager.GridRegion> region = grid.getRegionAt(world.getName(), entry.x(), entry.z());
        String targetShard = region.map(GridManager.GridRegion::shardId)
                .orElse(entry.shardId() != null ? entry.shardId() : plugin.getShardId());

        boolean differentShard = !targetShard.equalsIgnoreCase(plugin.getShardId())
                && (region.isPresent() || Bukkit.getWorld(entry.worldName()) == null);

        if (differentShard) {
            if (grid.isMaintenance(targetShard) && !player.hasPermission(SeamBoundaryEngine.PERM_MAINT_BYPASS)) {
                player.sendMessage(plugin.parseMiniMessage("<#FF2222>" + SeamBoundaryEngine.MSG_MAINTENANCE));
                return;
            }
            if (!grid.isShardOnline(targetShard)) {
                player.sendMessage(color("&c[Homes] Target shard &e" + targetShard + " &cis currently offline!"));
                return;
            }
            player.sendMessage(color("&a&lSUCCESS! &7Transferring to &e" + displayName + " &7on &b" + targetShard + "&7!"));
            plugin.getAtomicTransferEngine().initiateAtomicTransfer(
                    player, targetLoc, targetShard.toLowerCase(Locale.ROOT));
            return;
        }

        world.getChunkAtAsync(targetLoc.getBlockX() >> 4, targetLoc.getBlockZ() >> 4).thenAccept(chunk -> {
            if (!player.isOnline()) return;
            player.teleportAsync(targetLoc).thenAccept(ok -> {
                if (player.isOnline()) {
                    player.getScheduler().run(plugin, t -> {
                        player.setFallDistance(0.0f);
                        player.playSound(player.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.0f);
                        player.sendMessage(color("&a&lSUCCESS! &7Teleported to &e" + displayName + "&7!"));
                    }, null);
                }
            });
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        loadHomesAsync(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        ScheduledTask task = activeCountdowns.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        pendingDelete.remove(uuid);
        renamingSlot.remove(uuid);
        homesCache.remove(uuid);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChatRename(AsyncChatEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        Integer slot = renamingSlot.remove(uuid);
        if (slot == null) {
            return;
        }
        event.setCancelled(true);
        String msg = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();

        player.getScheduler().run(plugin, t -> {
            if (!player.isOnline()) return;
            if (msg.equalsIgnoreCase("cancel") || msg.equalsIgnoreCase("none") || msg.isEmpty()) {
                player.sendMessage(color("&7Renaming cancelled."));
            } else {
                Map<Integer, HomeEntry> map = getOrLoadHomes(uuid);
                HomeEntry existing = map.get(slot);
                if (existing != null) {
                    HomeEntry updated = new HomeEntry(existing.x(), existing.y(), existing.z(),
                            existing.worldName(), existing.yaw(), existing.pitch(), msg, existing.shardId());
                    map.put(slot, updated);
                    Bukkit.getAsyncScheduler().runNow(plugin, async -> {
                        setFileProp("homename." + uuid + "." + slot, msg);
                        saveMapToRedisAsync(uuid, map);
                    });
                    player.sendMessage(color("&a&lSUCCESS! &7Home " + slot + " has been renamed to &e" + msg + "&7."));
                }
            }
            openDashboard(player);
        }, null);
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (!(event.getView().getTopInventory().getHolder() instanceof HomeMenuHolder holder)) {
            return;
        }
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) {
            return;
        }

        UUID uuid = player.getUniqueId();
        int slot = event.getSlot();

        if (holder.type == MenuType.CONFIRM_DELETE) {
            Integer id = pendingDelete.get(uuid);
            if (slot == 11) {
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.5f, 0.5f);
                pendingDelete.remove(uuid);
                openDashboard(player);
            } else if (slot == 15) {
                if (id == null) {
                    player.closeInventory();
                    return;
                }
                pendingDelete.remove(uuid);
                deleteHomeSlot(uuid, id);
                player.sendMessage(color("&c&lDELETED! &7Home " + id + " removed."));
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 0.5f, 1.0f);
                player.closeInventory();
                player.getScheduler().runDelayed(plugin, t -> {
                    if (player.isOnline()) openDashboard(player);
                }, null, 1L);
            }
            return;
        }

        if (slot == 10) {
            player.closeInventory();
            player.performCommand("team home");
            return;
        }
        if (slot == 19) {
            player.closeInventory();
            player.performCommand("team delhome");
            return;
        }

        int max = getMaxHomes(player);
        Map<Integer, HomeEntry> map = getOrLoadHomes(uuid);

        if (slot >= 12 && slot <= 16) {
            int id = slot - 11;
            if (id > max) return;
            HomeEntry entry = map.get(id);
            if (entry != null) {
                player.closeInventory();
                if (event.getClick() == ClickType.RIGHT || event.getClick() == ClickType.SHIFT_RIGHT) {
                    renamingSlot.put(uuid, id);
                    player.sendMessage(color("&a[Homes] &7Type the new name for &eHome " + id + " &7in chat (&ccancel &7to abort):"));
                } else {
                    startHomeTeleport(player, entry);
                }
            } else {
                player.closeInventory();
                handleSetHomeCommand(player, new String[]{Integer.toString(id)});
            }
            return;
        }

        if (slot >= 21 && slot <= 25) {
            int id = slot - 20;
            if (id > max) return;
            HomeEntry entry = map.get(id);
            if (entry != null) {
                pendingDelete.put(uuid, id);
                String name = entry.name() != null ? entry.name() : ("Home " + id);
                player.closeInventory();
                openConfirmDeleteMenu(player, id, name);
            }
        }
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
