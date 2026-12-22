package dev.glotian.core.grid;

import dev.glotian.core.GlotianCorePlugin;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

public final class GridManager implements Listener {

    public static final String HEARTBEAT_KEY_PREFIX = "shard:heartbeat:";
    public static final String MAINTENANCE_KEY_PREFIX = "shard:maintenance:";

    public record GridRegion(
            String shardId,
            String worldName,
            double minX,
            double maxX,
            double minZ,
            double maxZ
    ) {
        public boolean contains(double x, double z) {
            return x >= minX && x < maxX && z >= minZ && z < maxZ;
        }

        public double centerX() {
            return (minX + maxX) * 0.5;
        }

        public double centerZ() {
            return (minZ + maxZ) * 0.5;
        }

        public double distanceSquaredTo(double x, double z) {
            double dx = 0.0;
            if (x < minX) dx = minX - x;
            else if (x > maxX) dx = x - maxX;

            double dz = 0.0;
            if (z < minZ) dz = minZ - z;
            else if (z > maxZ) dz = z - maxZ;

            return (dx * dx) + (dz * dz);
        }
    }

    public record ShardHeartbeat(
            String shardId,
            boolean online,
            int playerCount,
            int maxPlayers,
            double tps,
            double mspt,
            long usedRamMb,
            long maxRamMb,
            long timestampMs
    ) {
        public boolean isHealthy(long nowMs, long ttlMs) {
            return online && (nowMs - timestampMs) <= (ttlMs + 4000L);
        }

        public boolean isFull() {
            return playerCount >= maxPlayers;
        }
    }

    public record SeamProbe(
            boolean nearSeam,
            String neighborShardId,
            double distanceToSeam,
            Axis axis,
            double seamCoordinate,
            double outwardNormal
    ) {
        public enum Axis {
            X, Z
        }
    }

    private record Seam(
            SeamProbe.Axis axis,
            double coordinate,
            double outwardNormal,
            String neighborShardId,
            double rangeMin,
            double rangeMax
    ) {
    }

    private record WorldGrid(List<GridRegion> regions, GridRegion own, List<Seam> seams) {
    }

    private static final SeamProbe NO_SEAM = new SeamProbe(false, null, Double.MAX_VALUE, SeamProbe.Axis.X, 0.0, 0.0);
    private static final WorldGrid EMPTY_GRID = new WorldGrid(List.of(), null, List.of());

    private final GlotianCorePlugin plugin;
    private final ConcurrentHashMap<String, WorldGrid> worldGridCache = new ConcurrentHashMap<>();
    private final Map<String, List<GridRegion>> regionsByWorld = new HashMap<>();
    private final Set<String> ignoredWorlds = new HashSet<>();
    private final Set<String> configuredShardIds = new LinkedHashSet<>();
    private final ConcurrentHashMap<String, ShardHeartbeat> shardStatuses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> maintenanceModes = new ConcurrentHashMap<>();
    private final AtomicInteger localPlayerCount = new AtomicInteger(0);

    private boolean autoScaleNether;
    private double netherRatio;
    private long heartbeatIntervalMs;
    private long heartbeatTtlMs;
    private int maxPlayers;
    private ScheduledTask heartbeatTask;

    public GridManager(GlotianCorePlugin plugin) {
        this.plugin = plugin;
        loadGridConfig();
    }

    public synchronized void loadGridConfig() {
        regionsByWorld.clear();
        ignoredWorlds.clear();
        configuredShardIds.clear();
        worldGridCache.clear();

        var cfg = plugin.getConfig();
        this.autoScaleNether = cfg.getBoolean("grid.auto-scale-nether", true);
        this.netherRatio = cfg.getDouble("grid.nether-ratio", 8.0);
        this.heartbeatIntervalMs = cfg.getLong("balancer.heartbeat-interval-ms", 500L);
        this.heartbeatTtlMs = Math.max(6000L, cfg.getLong("balancer.heartbeat-ttl-seconds", 6L) * 1000L);
        this.maxPlayers = cfg.getInt("shard.max-players", 200);

        // Always treat spawn/afk/lobby as unsharded unless explicitly added under grid.worlds
        ignoredWorlds.add("spawn");
        ignoredWorlds.add("afk");
        ignoredWorlds.add("lobby");
        for (String w : cfg.getStringList("grid.ignored-worlds")) {
            if (w != null && !w.isBlank()) {
                ignoredWorlds.add(w.trim().toLowerCase(Locale.ROOT));
            }
        }

        ConfigurationSection worldsSection = cfg.getConfigurationSection("grid.worlds");
        if (worldsSection != null) {
            for (String worldName : worldsSection.getKeys(false)) {
                ConfigurationSection worldSec = worldsSection.getConfigurationSection(worldName);
                if (worldSec == null) continue;

                List<GridRegion> list = new ArrayList<>();
                for (String shardKey : worldSec.getKeys(false)) {
                    ConfigurationSection box = worldSec.getConfigurationSection(shardKey);
                    if (box == null) continue;

                    String normalizedShardId = shardKey.trim().toLowerCase(Locale.ROOT);
                    GridRegion region = new GridRegion(
                            normalizedShardId,
                            worldName,
                            box.getDouble("minX"),
                            box.getDouble("maxX"),
                            box.getDouble("minZ"),
                            box.getDouble("maxZ")
                    );
                    list.add(region);
                    configuredShardIds.add(normalizedShardId);
                }
                regionsByWorld.put(worldName.toLowerCase(Locale.ROOT), Collections.unmodifiableList(list));
            }
        }
        configuredShardIds.add(plugin.getShardId().toLowerCase(Locale.ROOT));
    }

    public void start() {
        this.localPlayerCount.set(Bukkit.getOnlinePlayers().size());
        Bukkit.getPluginManager().registerEvents(this, plugin);

        if (this.heartbeatTask != null) {
            this.heartbeatTask.cancel();
        }

        publishAndRefreshHeartbeats();

        this.heartbeatTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> publishAndRefreshHeartbeats(),
                heartbeatIntervalMs,
                heartbeatIntervalMs,
                TimeUnit.MILLISECONDS
        );
    }

    public void shutdown() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel();
        }
        try {
            String selfId = plugin.getShardId().toLowerCase(Locale.ROOT);
            ShardHeartbeat offline = new ShardHeartbeat(
                    plugin.getShardId(),
                    false,
                    0,
                    maxPlayers,
                    0.0,
                    0.0,
                    0L,
                    0L,
                    System.currentTimeMillis()
            );
            plugin.getRedisSync().setex(
                    HEARTBEAT_KEY_PREFIX + selfId,
                    1,
                    plugin.getGson().toJson(offline)
            );
            plugin.publishRedis(GlotianCorePlugin.PUBSUB_CONTROL, "OFFLINE:" + selfId);
        } catch (Exception ignored) {
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoinCount(PlayerJoinEvent event) {
        localPlayerCount.set(Bukkit.getOnlinePlayers().size());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuitCount(PlayerQuitEvent event) {
        localPlayerCount.set(Math.max(0, Bukkit.getOnlinePlayers().size() - 1));
    }

    private void publishAndRefreshHeartbeats() {
        try {
            long now = System.currentTimeMillis();
            double tps = readSafeTps();
            double mspt = readSafeMspt();

            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            long maxMb = rt.maxMemory() / (1024L * 1024L);

            String selfId = plugin.getShardId().toLowerCase(Locale.ROOT);
            ShardHeartbeat self = new ShardHeartbeat(
                    selfId,
                    true,
                    localPlayerCount.get(),
                    maxPlayers,
                    tps,
                    mspt,
                    usedMb,
                    maxMb,
                    now
            );
            shardStatuses.put(selfId, self);

            String selfKey = HEARTBEAT_KEY_PREFIX + selfId;
            String selfJson = plugin.getGson().toJson(self);
            long ttlSec = Math.max(6L, heartbeatTtlMs / 1000L);

            long pingStart = System.nanoTime();
            plugin.getRedisSync().setex(selfKey, ttlSec, selfJson);
            plugin.setRedisPingMs(Math.max(1L, (System.nanoTime() - pingStart) / 1_000_000L));

            List<String> keys = new ArrayList<>(configuredShardIds.size() * 2);
            for (String id : configuredShardIds) {
                keys.add(HEARTBEAT_KEY_PREFIX + id);
                keys.add(MAINTENANCE_KEY_PREFIX + id);
            }
            if (!keys.isEmpty()) {
                var values = plugin.getRedisSync().mget(keys.toArray(String[]::new));
                for (var kv : values) {
                    String key = kv.getKey();
                    if (key.startsWith(HEARTBEAT_KEY_PREFIX)) {
                        String shard = key.substring(HEARTBEAT_KEY_PREFIX.length()).toLowerCase(Locale.ROOT);
                        if (kv.hasValue() && kv.getValue() != null) {
                            ShardHeartbeat parsed = plugin.getGson().fromJson(kv.getValue(), ShardHeartbeat.class);
                            if (parsed != null) {
                                shardStatuses.put(shard, parsed);
                            }
                        } else if (!shard.equals(selfId)) {
                            shardStatuses.compute(shard, (k, existing) -> new ShardHeartbeat(
                                    shard,
                                    false,
                                    0,
                                    existing != null ? existing.maxPlayers() : maxPlayers,
                                    0.0,
                                    0.0,
                                    0L,
                                    0L,
                                    0L
                            ));
                        }
                    } else if (key.startsWith(MAINTENANCE_KEY_PREFIX)) {
                        String shard = key.substring(MAINTENANCE_KEY_PREFIX.length()).toLowerCase(Locale.ROOT);
                        maintenanceModes.put(shard, kv.hasValue() && "true".equalsIgnoreCase(kv.getValue()));
                    }
                }
            }

        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Failed to publish/refresh shard heartbeats", ex);
        }
    }

    private double readSafeTps() {
        try {
            double[] tps = Bukkit.getServer().getTPS();
            if (tps != null && tps.length > 0) {
                return Math.min(20.0, Math.round(tps[0] * 100.0) / 100.0);
            }
        } catch (UnsupportedOperationException ignored) {
        }
        return 20.0;
    }

    private double readSafeMspt() {
        try {
            double mspt = Bukkit.getServer().getAverageTickTime();
            return Math.round(mspt * 100.0) / 100.0;
        } catch (UnsupportedOperationException ignored) {
        }
        return 5.0;
    }

    public boolean isWorldIgnored(String rawWorldName) {
        if (rawWorldName == null) {
            return true;
        }
        String lower = rawWorldName.toLowerCase(Locale.ROOT);
        if (regionsByWorld.containsKey(lower)) {
            return false;
        }
        return ignoredWorlds.contains(lower);
    }

    public String normalizeWorldName(String rawWorldName) {
        if (rawWorldName == null) return "world";
        return rawWorldName.toLowerCase(Locale.ROOT);
    }

    public List<GridRegion> getRegionsForWorld(String worldName) {
        return worldGrid(worldName).regions();
    }

    private WorldGrid worldGrid(String worldName) {
        String key = worldName == null ? "world" : worldName;
        WorldGrid cached = worldGridCache.get(key);
        if (cached != null) {
            return cached;
        }
        WorldGrid built = buildWorldGrid(key);
        if (Bukkit.getWorld(key) != null) {
            worldGridCache.put(key, built);
        }
        return built;
    }

    private WorldGrid buildWorldGrid(String worldName) {
        List<GridRegion> regions = computeRegionsForWorld(worldName);
        if (regions.isEmpty()) {
            return EMPTY_GRID;
        }

        String self = plugin.getShardId().trim().toLowerCase(Locale.ROOT);
        GridRegion own = null;
        for (GridRegion region : regions) {
            if (region.shardId().equalsIgnoreCase(self)) {
                own = region;
                break;
            }
        }

        List<Seam> seams = new ArrayList<>();
        if (own != null) {
            for (GridRegion other : regions) {
                if (other.shardId().equalsIgnoreCase(own.shardId())) {
                    continue;
                }
                double zMin = Math.max(own.minZ(), other.minZ());
                double zMax = Math.min(own.maxZ(), other.maxZ());
                double xMin = Math.max(own.minX(), other.minX());
                double xMax = Math.min(own.maxX(), other.maxX());

                if (Math.abs(own.maxX() - other.minX()) < 1.0 && zMin < zMax) {
                    seams.add(new Seam(SeamProbe.Axis.X, own.maxX(), -1.0, other.shardId(), zMin, zMax));
                }
                if (Math.abs(own.minX() - other.maxX()) < 1.0 && zMin < zMax) {
                    seams.add(new Seam(SeamProbe.Axis.X, own.minX(), 1.0, other.shardId(), zMin, zMax));
                }
                if (Math.abs(own.maxZ() - other.minZ()) < 1.0 && xMin < xMax) {
                    seams.add(new Seam(SeamProbe.Axis.Z, own.maxZ(), -1.0, other.shardId(), xMin, xMax));
                }
                if (Math.abs(own.minZ() - other.maxZ()) < 1.0 && xMin < xMax) {
                    seams.add(new Seam(SeamProbe.Axis.Z, own.minZ(), 1.0, other.shardId(), xMin, xMax));
                }
            }
        }
        return new WorldGrid(regions, own, List.copyOf(seams));
    }

    private List<GridRegion> computeRegionsForWorld(String worldName) {
        if (worldName == null || isWorldIgnored(worldName)) {
            return List.of();
        }
        String lower = worldName.toLowerCase(Locale.ROOT);
        List<GridRegion> direct = regionsByWorld.get(lower);
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }

        // Only auto-scale genuine Nether worlds; never fall back custom worlds (spawn, afk, lobby) to "world"
        World world = Bukkit.getWorld(worldName);
        if (world != null && world.getEnvironment() == World.Environment.NETHER && autoScaleNether) {
            List<GridRegion> overworld = regionsByWorld.get("world");
            if (overworld != null) {
                return overworld.stream()
                        .map(r -> new GridRegion(
                                r.shardId(),
                                lower,
                                r.minX() / netherRatio,
                                r.maxX() / netherRatio,
                                r.minZ() / netherRatio,
                                r.maxZ() / netherRatio
                        ))
                        .toList();
            }
        }

        return List.of();
    }

    public Optional<GridRegion> getRegionAt(String worldName, double x, double z) {
        for (GridRegion region : getRegionsForWorld(worldName)) {
            if (region.contains(x, z)) {
                return Optional.of(region);
            }
        }
        return Optional.empty();
    }

    public Optional<GridRegion> getOwnRegion(String worldName) {
        return Optional.ofNullable(worldGrid(worldName).own());
    }

    public Optional<GridRegion> getRegionForShard(String worldName, String shardId) {
        if (shardId == null) {
            return Optional.empty();
        }
        for (GridRegion region : getRegionsForWorld(worldName)) {
            if (region.shardId().equalsIgnoreCase(shardId)) {
                return Optional.of(region);
            }
        }
        return Optional.empty();
    }

    public String resolveRegionShard(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return null;
        }
        Optional<GridRegion> exact = getRegionAt(loc.getWorld().getName(), loc.getX(), loc.getZ());
        if (exact.isPresent()) {
            return exact.get().shardId();
        }
        SeamProbe probe = probeNearestSeam(loc);
        return probe.nearSeam() ? probe.neighborShardId() : null;
    }

    public String resolveTargetShard(Location location) {
        if (location == null || location.getWorld() == null) {
            return plugin.getShardId();
        }
        String worldName = location.getWorld().getName();
        double x = location.getX();
        double z = location.getZ();

        Optional<GridRegion> exact = getRegionAt(worldName, x, z);
        if (exact.isPresent()) {
            String candidate = exact.get().shardId();
            if (isShardHealthyAndOpen(candidate)) {
                return candidate;
            }
            return selectNearestHealthyShard(worldName, x, z).orElse(candidate);
        }

        return selectNearestHealthyShard(worldName, x, z).orElse(plugin.getShardId());
    }

    public Optional<String> selectNearestHealthyShard(String worldName, double x, double z) {
        long now = System.currentTimeMillis();
        return getRegionsForWorld(worldName).stream()
                .filter(r -> {
                    String sid = r.shardId().toLowerCase(Locale.ROOT);
                    if (isMaintenance(sid)) return false;
                    ShardHeartbeat status = shardStatuses.get(sid);
                    return status != null && status.isHealthy(now, heartbeatTtlMs) && !status.isFull();
                })
                .min(Comparator.comparingDouble((GridRegion r) -> r.distanceSquaredTo(x, z))
                        .thenComparingInt(r -> shardStatuses.get(r.shardId().toLowerCase(Locale.ROOT)).playerCount()))
                .map(GridRegion::shardId);
    }

    public Optional<String> selectBestHealthyShard() {
        long now = System.currentTimeMillis();
        return configuredShardIds.stream()
                .map(id -> shardStatuses.get(id.toLowerCase(Locale.ROOT)))
                .filter(s -> s != null && !isMaintenance(s.shardId()) && s.isHealthy(now, heartbeatTtlMs) && !s.isFull())
                .min(Comparator.comparingInt(ShardHeartbeat::playerCount)
                        .thenComparingDouble(ShardHeartbeat::mspt))
                .map(ShardHeartbeat::shardId);
    }

    public boolean isShardOnline(String shardId) {
        if (shardId == null) return false;
        String sid = shardId.trim().toLowerCase(Locale.ROOT);
        if (sid.equalsIgnoreCase(plugin.getShardId())) {
            return true;
        }
        ShardHeartbeat hb = shardStatuses.get(sid);
        return hb != null && hb.isHealthy(System.currentTimeMillis(), heartbeatTtlMs);
    }

    public boolean isShardHealthyAndOpen(String shardId) {
        if (shardId == null) return false;
        String sid = shardId.trim().toLowerCase(Locale.ROOT);
        if (isMaintenance(sid)) {
            return false;
        }
        if (sid.equalsIgnoreCase(plugin.getShardId())) {
            return localPlayerCount.get() < maxPlayers;
        }
        ShardHeartbeat hb = shardStatuses.get(sid);
        return hb != null && hb.isHealthy(System.currentTimeMillis(), heartbeatTtlMs) && !hb.isFull();
    }

    public boolean isMaintenance(String shardId) {
        if (shardId == null) return false;
        return Boolean.TRUE.equals(maintenanceModes.get(shardId.trim().toLowerCase(Locale.ROOT)));
    }

    public boolean toggleMaintenance(String shardId) {
        String sid = shardId.trim().toLowerCase(Locale.ROOT);
        boolean current = isMaintenance(sid);
        boolean newState = !current;
        maintenanceModes.put(sid, newState);
        if (newState) {
            plugin.getRedisSync().set(MAINTENANCE_KEY_PREFIX + sid, "true");
        } else {
            plugin.getRedisSync().del(MAINTENANCE_KEY_PREFIX + sid);
        }
        plugin.publishRedis(GlotianCorePlugin.PUBSUB_CONTROL, "MAINT:" + sid + ":" + newState);
        return newState;
    }

    public void handleControlMessage(String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        if (message.startsWith("MAINT:")) {
            String[] parts = message.split(":", 3);
            if (parts.length == 3) {
                String sid = parts[1].trim().toLowerCase(Locale.ROOT);
                boolean enabled = Boolean.parseBoolean(parts[2]);
                maintenanceModes.put(sid, enabled);
            }
        } else if (message.startsWith("OFFLINE:")) {
            String sid = message.substring("OFFLINE:".length()).trim().toLowerCase(Locale.ROOT);
            if (!sid.equalsIgnoreCase(plugin.getShardId())) {
                shardStatuses.compute(sid, (k, existing) -> new ShardHeartbeat(
                        sid,
                        false,
                        0,
                        existing != null ? existing.maxPlayers() : maxPlayers,
                        0.0,
                        0.0,
                        0L,
                        0L,
                        0L
                ));
            }
        }
    }

    public double[] computeTerritoryLanding(GridRegion healthyRegion, Location currentLoc, double offsetBlocks) {
        SeamProbe probe = probeNearestSeam(currentLoc);
        double targetX = currentLoc.getX();
        double targetZ = currentLoc.getZ();

        if (probe.nearSeam()) {
            if (probe.axis() == SeamProbe.Axis.X) {
                targetX = probe.seamCoordinate() + (probe.outwardNormal() * offsetBlocks);
            } else {
                targetZ = probe.seamCoordinate() + (probe.outwardNormal() * offsetBlocks);
            }
        } else {
            double dx = healthyRegion.centerX() - targetX;
            double dz = healthyRegion.centerZ() - targetZ;
            double len = Math.hypot(dx, dz);
            if (len > 0.001) {
                targetX += (dx / len) * offsetBlocks;
                targetZ += (dz / len) * offsetBlocks;
            }
        }

        double margin = 4.0;
        targetX = Math.max(healthyRegion.minX() + margin, Math.min(healthyRegion.maxX() - margin, targetX));
        targetZ = Math.max(healthyRegion.minZ() + margin, Math.min(healthyRegion.maxZ() - margin, targetZ));
        return new double[]{targetX, targetZ};
    }

    public SeamProbe probeNearestSeam(Location location) {
        if (location == null || location.getWorld() == null) {
            return NO_SEAM;
        }
        WorldGrid grid = worldGrid(location.getWorld().getName());
        if (grid.own() == null || grid.seams().isEmpty()) {
            return NO_SEAM;
        }

        double x = location.getX();
        double z = location.getZ();

        double bestDist = Double.MAX_VALUE;
        Seam best = null;
        for (Seam seam : grid.seams()) {
            boolean xAxis = seam.axis() == SeamProbe.Axis.X;
            double along = xAxis ? z : x;
            if (along < seam.rangeMin() || along > seam.rangeMax()) {
                continue;
            }
            double dist = Math.abs(seam.coordinate() - (xAxis ? x : z));
            if (dist < bestDist) {
                bestDist = dist;
                best = seam;
            }
        }
        if (best == null) {
            return NO_SEAM;
        }
        return new SeamProbe(true, best.neighborShardId(), bestDist, best.axis(), best.coordinate(), best.outwardNormal());
    }

    public boolean crossesSeam(Location from, Location to) {
        if (from == null || to == null || to.getWorld() == null) {
            return false;
        }
        WorldGrid grid = worldGrid(to.getWorld().getName());
        if (grid.regions().isEmpty()) {
            return false;
        }
        if (grid.own() != null && grid.own().contains(to.getX(), to.getZ())) {
            return false;
        }
        for (GridRegion region : grid.regions()) {
            if (region.contains(to.getX(), to.getZ())) {
                return !region.shardId().equalsIgnoreCase(plugin.getShardId());
            }
        }
        return false;
    }

    public Map<String, ShardHeartbeat> getShardStatuses() {
        return Collections.unmodifiableMap(shardStatuses);
    }

    public Set<String> getConfiguredShardIds() {
        return Collections.unmodifiableSet(configuredShardIds);
    }

    public int getLocalPlayerCount() {
        return localPlayerCount.get();
    }

    public int getMaxPlayers() {
        return maxPlayers;
    }

    public long getHeartbeatTtlMs() {
        return heartbeatTtlMs;
    }
}
