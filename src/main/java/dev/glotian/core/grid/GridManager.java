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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

public final class GridManager implements Listener {

    public static final String HEARTBEAT_KEY_PREFIX = "shard:heartbeat:";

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
            return online && (nowMs - timestampMs) <= ttlMs;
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

    public void loadGridConfig() {
        regionsByWorld.clear();
        configuredShardIds.clear();

        var cfg = plugin.getConfig();
        this.autoScaleNether = cfg.getBoolean("grid.auto-scale-nether", true);
        this.netherRatio = cfg.getDouble("grid.nether-ratio", 8.0);
        this.heartbeatIntervalMs = cfg.getLong("balancer.heartbeat-interval-ms", 500L);
        this.heartbeatTtlMs = cfg.getLong("balancer.heartbeat-ttl-seconds", 3L) * 1000L;
        this.maxPlayers = cfg.getInt("shard.max-players", 200);

        ConfigurationSection worldsSection = cfg.getConfigurationSection("grid.worlds");
        if (worldsSection != null) {
            for (String worldName : worldsSection.getKeys(false)) {
                ConfigurationSection worldSec = worldsSection.getConfigurationSection(worldName);
                if (worldSec == null) continue;

                List<GridRegion> list = new ArrayList<>();
                for (String shardId : worldSec.getKeys(false)) {
                    ConfigurationSection box = worldSec.getConfigurationSection(shardId);
                    if (box == null) continue;

                    GridRegion region = new GridRegion(
                            shardId,
                            worldName,
                            box.getDouble("minX"),
                            box.getDouble("maxX"),
                            box.getDouble("minZ"),
                            box.getDouble("maxZ")
                    );
                    list.add(region);
                    configuredShardIds.add(shardId);
                }
                regionsByWorld.put(worldName, Collections.unmodifiableList(list));
            }
        }
        configuredShardIds.add(plugin.getShardId());
    }

    public void start() {
        this.localPlayerCount.set(Bukkit.getOnlinePlayers().size());
        Bukkit.getPluginManager().registerEvents(this, plugin);

        this.heartbeatTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> publishAndRefreshHeartbeats(),
                50L,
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
                    HEARTBEAT_KEY_PREFIX + plugin.getShardId(),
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

            ShardHeartbeat self = new ShardHeartbeat(
                    plugin.getShardId(),
                    true,
                    localPlayerCount.get(),
                    maxPlayers,
                    tps,
                    mspt,
                    usedMb,
                    maxMb,
                    now
            );
            shardStatuses.put(plugin.getShardId(), self);

            String selfKey = HEARTBEAT_KEY_PREFIX + plugin.getShardId();
            String selfJson = plugin.getGson().toJson(self);
            long ttlSec = Math.max(1L, heartbeatTtlMs / 1000L);

            long pingStart = System.nanoTime();
            plugin.getRedisSync().setex(selfKey, ttlSec, selfJson);
            plugin.setRedisPingMs(Math.max(1L, (System.nanoTime() - pingStart) / 1_000_000L));

            List<String> keys = configuredShardIds.stream()
                    .map(id -> HEARTBEAT_KEY_PREFIX + id)
                    .toList();
            if (!keys.isEmpty()) {
                var values = plugin.getRedisSync().mget(keys.toArray(String[]::new));
                for (var kv : values) {
                    String shard = kv.getKey().substring(HEARTBEAT_KEY_PREFIX.length());
                    if (kv.hasValue() && kv.getValue() != null) {
                        ShardHeartbeat parsed = plugin.getGson().fromJson(kv.getValue(), ShardHeartbeat.class);
                        if (parsed != null) {
                            shardStatuses.put(shard, parsed);
                        }
                    } else if (!shard.equals(plugin.getShardId())) {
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

    public List<GridRegion> getRegionsForWorld(String worldName) {
        List<GridRegion> direct = regionsByWorld.get(worldName);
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
                                worldName,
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
        for (GridRegion region : getRegionsForWorld(worldName)) {
            if (region.shardId().equals(plugin.getShardId())) {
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
                    ShardHeartbeat status = shardStatuses.get(r.shardId());
                    return status != null && status.isHealthy(now, heartbeatTtlMs) && !status.isFull();
                })
                .min(Comparator.comparingDouble((GridRegion r) -> r.distanceSquaredTo(x, z))
                        .thenComparingInt(r -> shardStatuses.get(r.shardId()).playerCount()))
                .map(GridRegion::shardId);
    }

    public Optional<String> selectBestHealthyShard() {
        long now = System.currentTimeMillis();
        return configuredShardIds.stream()
                .map(shardStatuses::get)
                .filter(s -> s != null && s.isHealthy(now, heartbeatTtlMs) && !s.isFull())
                .min(Comparator.comparingInt(ShardHeartbeat::playerCount)
                        .thenComparingDouble(ShardHeartbeat::mspt))
                .map(ShardHeartbeat::shardId);
    }

    public boolean isShardOnline(String shardId) {
        if (shardId.equals(plugin.getShardId())) {
            return true;
        }
        ShardHeartbeat hb = shardStatuses.get(shardId);
        return hb != null && hb.isHealthy(System.currentTimeMillis(), heartbeatTtlMs);
    }

    public boolean isShardHealthyAndOpen(String shardId) {
        if (shardId.equals(plugin.getShardId())) {
            return localPlayerCount.get() < maxPlayers;
        }
        ShardHeartbeat hb = shardStatuses.get(shardId);
        return hb != null && hb.isHealthy(System.currentTimeMillis(), heartbeatTtlMs) && !hb.isFull();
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
            if (other.shardId().equals(own.shardId())) {
                continue;
            }
            // Check shared X seam (West or East)
            if (z >= Math.max(own.minZ(), other.minZ()) - 24.0 && z <= Math.min(own.maxZ(), other.maxZ()) + 24.0) {
                if (Math.abs(own.maxX() - other.minX()) < 0.01) {
                    double dist = Math.abs(own.maxX() - x);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.X, own.maxX(), -1.0);
                    }
                }
                if (Math.abs(own.minX() - other.maxX()) < 0.01) {
                    double dist = Math.abs(x - own.minX());
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.X, own.minX(), 1.0);
                    }
                }
            }
            // Check shared Z seam (North or South)
            if (x >= Math.max(own.minX(), other.minX()) - 24.0 && x <= Math.min(own.maxX(), other.maxX()) + 24.0) {
                if (Math.abs(own.maxZ() - other.minZ()) < 0.01) {
                    double dist = Math.abs(own.maxZ() - z);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestProbe = new SeamProbe(true, other.shardId(), dist, SeamProbe.Axis.Z, own.maxZ(), -1.0);
                    }
                }
                if (Math.abs(own.minZ() - other.maxZ()) < 0.01) {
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
        return dest.isPresent() && !dest.get().shardId().equals(plugin.getShardId());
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
