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

    private final GlotianCorePlugin plugin;
    private final Map<String, List<GridRegion>> regionsByWorld = new HashMap<>();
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
        configuredShardIds.clear();

        var cfg = plugin.getConfig();
        this.autoScaleNether = cfg.getBoolean("grid.auto-scale-nether", true);
        this.netherRatio = cfg.getDouble("grid.nether-ratio", 8.0);
        this.heartbeatIntervalMs = cfg.getLong("balancer.heartbeat-interval-ms", 500L);
        this.heartbeatTtlMs = Math.max(6000L, cfg.getLong("balancer.heartbeat-ttl-seconds", 6L) * 1000L);
        this.maxPlayers = cfg.getInt("shard.max-players", 200);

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

        this.heartbeatTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> publishAndRefreshHeartbeats(),
                100L,
                heartbeatIntervalMs,
                TimeUnit.MILLISECONDS
        );
    }

    public void shutdown() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel();
        }
        try {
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
                    HEARTBEAT_KEY_PREFIX + plugin.getShardId().toLowerCase(Locale.ROOT),
                    1,
                    plugin.getGson().toJson(offline)
            );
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

            // Pull heartbeats and maintenance status for all shards
            List<String> keys = configuredShardIds.stream()
                    .map(id -> HEARTBEAT_KEY_PREFIX + id)
                    .toList();
            if (!keys.isEmpty()) {
                var values = plugin.getRedisSync().mget(keys.toArray(String[]::new));
                for (var kv : values) {
                    String shard = kv.getKey().substring(HEARTBEAT_KEY_PREFIX.length()).toLowerCase(Locale.ROOT);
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
                }
            }

            // Sync maintenance states
            for (String shard : configuredShardIds) {
                String maintVal = plugin.getRedisSync().get(MAINTENANCE_KEY_PREFIX + shard);
                maintenanceModes.put(shard, "true".equalsIgnoreCase(maintVal));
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

    public String normalizeWorldName(String rawWorldName) {
        if (rawWorldName == null) return "world";
        String lower = rawWorldName.toLowerCase(Locale.ROOT);
        if (lower.contains("nether")) return "world_nether";
        if (lower.contains("the_end") || lower.contains("end")) return "world_the_end";
        return "world";
    }

    public List<GridRegion> getRegionsForWorld(String worldName) {
        String normalized = normalizeWorldName(worldName);
        List<GridRegion> direct = regionsByWorld.get(normalized);
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }

        World world = Bukkit.getWorld(worldName);
        if (world != null && world.getEnvironment() == World.Environment.NETHER && autoScaleNether) {
            List<GridRegion> overworld = regionsByWorld.get("world");
            if (overworld != null) {
                return overworld.stream()
                        .map(r -> new GridRegion(
                                r.shardId(),
                                normalized,
                                r.minX() / netherRatio,
                                r.maxX() / netherRatio,
                                r.minZ() / netherRatio,
                                r.maxZ() / netherRatio
                        ))
                        .toList();
            }
        }

        return regionsByWorld.getOrDefault("world", List.of());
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
        String self = plugin.getShardId().trim().toLowerCase(Locale.ROOT);
        for (GridRegion region : getRegionsForWorld(worldName)) {
            if (region.shardId().equalsIgnoreCase(self)) {
                return Optional.of(region);
            }
        }
        return Optional.empty();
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
        return newState;
    }

    public SeamProbe probeNearestSeam(Location location) {
        if (location == null || location.getWorld() == null) {
            return new SeamProbe(false, null, Double.MAX_VALUE, SeamProbe.Axis.X, 0.0, 0.0);
        }
        String worldName = location.getWorld().getName();
        Optional<GridRegion> ownOpt = getOwnRegion(worldName);
        if (ownOpt.isEmpty()) {
            return new SeamProbe(false, null, Double.MAX_VALUE, SeamProbe.Axis.X, 0.0, 0.0);
        }

        GridRegion own = ownOpt.get();
        double x = location.getX();
        double z = location.getZ();

        double bestDist = Double.MAX_VALUE;
        SeamProbe bestProbe = new SeamProbe(false, null, Double.MAX_VALUE, SeamProbe.Axis.X, 0.0, 0.0);

        List<GridRegion> all = getRegionsForWorld(worldName);
        for (GridRegion other : all) {
            if (other.shardId().equalsIgnoreCase(own.shardId())) {
                continue;
            }

            // Shared X seam (East or West border)
            if (z >= (Math.min(own.minZ(), other.minZ()) - 32.0) && z <= (Math.max(own.maxZ(), other.maxZ()) + 32.0)) {
                if (Math.abs(own.maxX() - other.minX()) < 1.0) {
                    double dist = Math.abs(own.maxX() - x);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.X, own.maxX(), -1.0);
                    }
                }
                if (Math.abs(own.minX() - other.maxX()) < 1.0) {
                    double dist = Math.abs(x - own.minX());
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.X, own.minX(), 1.0);
                    }
                }
            }

            // Shared Z seam (South or North border)
            if (x >= (Math.min(own.minX(), other.minX()) - 32.0) && x <= (Math.max(own.maxX(), other.maxX()) + 32.0)) {
                if (Math.abs(own.maxZ() - other.minZ()) < 1.0) {
                    double dist = Math.abs(own.maxZ() - z);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.Z, own.maxZ(), -1.0);
                    }
                }
                if (Math.abs(own.minZ() - other.maxZ()) < 1.0) {
                    double dist = Math.abs(z - own.minZ());
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.Z, own.minZ(), 1.0);
                    }
                }
            }
        }
        return bestProbe;
    }

    public boolean crossesSeam(Location from, Location to) {
        if (from == null || to == null || to.getWorld() == null) {
            return false;
        }
        Optional<GridRegion> dest = getRegionAt(to.getWorld().getName(), to.getX(), to.getZ());
        return dest.isPresent() && !dest.get().shardId().equalsIgnoreCase(plugin.getShardId());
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
