package dev.glotian.core;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.glotian.core.ghost.PacketEventsGhostMirror;
import dev.glotian.core.grid.GridManager;
import dev.glotian.core.home.HomeSystem;
import dev.glotian.core.mirror.BorderBlockMirror;
import dev.glotian.core.rtp.RtpSystem;
import dev.glotian.core.seam.SeamBoundaryEngine;
import dev.glotian.core.seam.SeamPacketInterceptor;
import dev.glotian.core.social.ClusterSocialAndCommands;
import dev.glotian.core.tpa.TpaSystem;
import dev.glotian.core.transfer.AtomicTransferEngine;
import dev.glotian.core.transfer.PlayerStateSerializer;
import dev.glotian.core.update.UpdateChecker;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

public final class GlotianCorePlugin extends JavaPlugin {

    public static final String CHANNEL_BUNGEECORD = "BungeeCord";
    public static final String PUBSUB_BLOCKS = "glotian:blocks";
    public static final String PUBSUB_GHOSTS = "glotian:ghosts";
    public static final String PUBSUB_CONTROL = "glotian:control";
    public static final String PUBSUB_TPA = "glotian:tpa";

    private static final Map<Character, Character> SMALL_CAPS_MAP = Map.ofEntries(
            Map.entry('a', 'ᴀ'), Map.entry('b', 'ʙ'), Map.entry('c', 'ᴄ'),
            Map.entry('d', 'ᴅ'), Map.entry('e', 'ᴇ'), Map.entry('f', 'ꜰ'),
            Map.entry('g', 'ɢ'), Map.entry('h', 'ʜ'), Map.entry('i', 'ɪ'),
            Map.entry('j', 'ᴊ'), Map.entry('k', 'ᴋ'), Map.entry('l', 'ʟ'),
            Map.entry('m', 'ᴍ'), Map.entry('n', 'ɴ'), Map.entry('o', 'ᴏ'),
            Map.entry('p', 'ᴘ'), Map.entry('q', 'ǫ'), Map.entry('r', 'ʀ'),
            Map.entry('s', 's'), Map.entry('t', 'ᴛ'), Map.entry('u', 'ᴜ'),
            Map.entry('v', 'ᴠ'), Map.entry('w', 'ᴡ'), Map.entry('x', 'x'),
            Map.entry('y', 'ʏ'), Map.entry('z', 'ᴢ')
    );

    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final AtomicLong redisPingMs = new AtomicLong(0L);

    private String shardId;
    private volatile boolean packetEventsReady;
    private RedisClient redisClient;
    private StatefulRedisConnection<String, String> redisConnection;
    private StatefulRedisPubSubConnection<String, String> pubSubConnection;

    private GridManager gridManager;
    private PlayerStateSerializer stateSerializer;
    private SeamBoundaryEngine seamBoundaryEngine;
    private SeamPacketInterceptor seamPacketInterceptor;
    private AtomicTransferEngine atomicTransferEngine;
    private BorderBlockMirror borderBlockMirror;
    private PacketEventsGhostMirror packetEventsGhostMirror;
    private ClusterSocialAndCommands clusterSocialAndCommands;
    private RtpSystem rtpSystem;
    private HomeSystem homeSystem;
    private TpaSystem tpaSystem;
    private UpdateChecker updateChecker;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.shardId = getConfig().getString("shard.id", "shard-1");

        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL_BUNGEECORD);

        if (!initRedis()) {
            getLogger().severe("Failed to establish Redis connection! Disabling GlotianCore.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.packetEventsReady = checkPacketEventsReady();
        verifyWorldSeeds();

        this.gridManager = new GridManager(this);
        this.stateSerializer = new PlayerStateSerializer(this);
        this.seamBoundaryEngine = new SeamBoundaryEngine(this);
        this.seamPacketInterceptor = new SeamPacketInterceptor(this);
        this.atomicTransferEngine = new AtomicTransferEngine(this);
        this.borderBlockMirror = new BorderBlockMirror(this);
        this.packetEventsGhostMirror = new PacketEventsGhostMirror(this);
        this.clusterSocialAndCommands = new ClusterSocialAndCommands(this);
        this.rtpSystem = new RtpSystem(this);
        this.homeSystem = new HomeSystem(this);
        this.tpaSystem = new TpaSystem(this);

        this.gridManager.start();
        this.seamBoundaryEngine.start();
        if (this.packetEventsReady) {
            this.seamPacketInterceptor.register();
        }
        this.atomicTransferEngine.start();
        this.borderBlockMirror.start();
        this.packetEventsGhostMirror.start();
        this.clusterSocialAndCommands.start();
        this.rtpSystem.start();
        this.homeSystem.start();
        this.tpaSystem.start();

        subscribePubSubChannels();

        this.updateChecker = new UpdateChecker(this);
        getServer().getPluginManager().registerEvents(updateChecker, this);
        this.updateChecker.start();

        getLogger().info("GlotianCore enabled on shard '" + shardId + "' (PacketEvents: "
                + (packetEventsReady ? "ACTIVE" : "DEGRADED") + ").");
    }

    @Override
    public void onDisable() {
        if (updateChecker != null) {
            updateChecker.shutdown();
        }
        if (seamPacketInterceptor != null && packetEventsReady) {
            seamPacketInterceptor.unregister();
        }
        if (tpaSystem != null) {
            tpaSystem.shutdown();
        }
        if (homeSystem != null) {
            homeSystem.shutdown();
        }
        if (rtpSystem != null) {
            rtpSystem.shutdown();
        }
        if (clusterSocialAndCommands != null) {
            clusterSocialAndCommands.shutdown();
        }
        if (packetEventsGhostMirror != null) {
            packetEventsGhostMirror.shutdown();
        }
        if (borderBlockMirror != null) {
            borderBlockMirror.shutdown();
        }
        if (atomicTransferEngine != null) {
            atomicTransferEngine.shutdown();
        }
        if (seamBoundaryEngine != null) {
            seamBoundaryEngine.shutdown();
        }
        if (gridManager != null) {
            gridManager.shutdown();
        }

        Bukkit.getAsyncScheduler().cancelTasks(this);
        Bukkit.getGlobalRegionScheduler().cancelTasks(this);

        if (pubSubConnection != null) {
            try {
                pubSubConnection.close();
            } catch (Exception ignored) {
            }
        }
        if (redisConnection != null) {
            try {
                redisConnection.close();
            } catch (Exception ignored) {
            }
        }
        if (redisClient != null) {
            try {
                redisClient.shutdown();
            } catch (Exception ignored) {
            }
        }

        getServer().getMessenger().unregisterOutgoingPluginChannel(this, CHANNEL_BUNGEECORD);
        getLogger().info("GlotianCore disabled cleanly for shard '" + shardId + "'.");
    }

    private boolean checkPacketEventsReady() {
        try {
            var api = PacketEvents.getAPI();
            if (api == null || !api.isInitialized()) {
                getLogger().severe("PacketEvents is not initialized! Ghost mirroring & packet seam blocking disabled.");
                return false;
            }
            ServerVersion version = api.getServerManager().getVersion();
            if (version == null || version == ServerVersion.ERROR || version.getProtocolVersion() <= 0) {
                getLogger().severe("PacketEvents could not detect this Minecraft server version ("
                        + Bukkit.getMinecraftVersion() + "). Update the PacketEvents plugin JAR for 1.21.11 - 26.5 support!");
                return false;
            }
            getLogger().info("PacketEvents detected MC " + version.getReleaseName()
                    + " (protocol " + version.getProtocolVersion() + ") — multi-version packet support ready.");
            return true;
        } catch (Throwable ex) {
            getLogger().log(Level.SEVERE, "Failed to verify PacketEvents compatibility", ex);
            return false;
        }
    }

    public boolean isPacketEventsReady() {
        if (!packetEventsReady) {
            return false;
        }
        try {
            var api = PacketEvents.getAPI();
            return api != null && api.isInitialized();
        } catch (Throwable ex) {
            return false;
        }
    }

    private boolean initRedis() {
        try {
            String host = getConfig().getString("redis.host", "127.0.0.1");
            int port = getConfig().getInt("redis.port", 6379);
            String password = getConfig().getString("redis.password", "");
            int database = getConfig().getInt("redis.database", 0);
            boolean ssl = getConfig().getBoolean("redis.ssl", false);
            long timeoutMs = getConfig().getLong("redis.timeout-ms", 2500L);

            RedisURI.Builder uriBuilder = RedisURI.builder()
                    .withHost(host)
                    .withPort(port)
                    .withDatabase(database)
                    .withSsl(ssl)
                    .withTimeout(Duration.ofMillis(timeoutMs));

            if (password != null && !password.isEmpty()) {
                uriBuilder.withPassword(password.toCharArray());
            }

            this.redisClient = RedisClient.create(uriBuilder.build());
            this.redisConnection = redisClient.connect();
            this.pubSubConnection = redisClient.connectPubSub();

            long start = System.nanoTime();
            String pong = redisConnection.sync().ping();
            long elapsedMs = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);
            this.redisPingMs.set(elapsedMs);

            getLogger().info("Connected to Redis at " + host + ":" + port + " (" + pong + ", " + elapsedMs + "ms).");
            return true;
        } catch (Exception ex) {
            getLogger().log(Level.SEVERE, "Redis initialization failed", ex);
            return false;
        }
    }

    private void subscribePubSubChannels() {
        pubSubConnection.addListener(new RedisPubSubAdapter<>() {
            @Override
            public void message(String channel, String message) {
                switch (channel) {
                    case PUBSUB_BLOCKS -> {
                        if (borderBlockMirror != null) {
                            borderBlockMirror.handleIncomingDelta(message);
                        }
                    }
                    case PUBSUB_GHOSTS -> {
                        if (packetEventsGhostMirror != null) {
                            packetEventsGhostMirror.handleIncomingGhostPacket(message);
                        }
                    }
                    case PUBSUB_CONTROL -> {
                        if (gridManager != null) {
                            gridManager.handleControlMessage(message);
                        }
                    }
                    case PUBSUB_TPA -> {
                        if (tpaSystem != null) {
                            tpaSystem.handlePubSubMessage(message);
                        }
                    }
                    default -> {
                    }
                }
            }
        });

        pubSubConnection.async().subscribe(PUBSUB_BLOCKS, PUBSUB_GHOSTS, PUBSUB_CONTROL, PUBSUB_TPA);
    }

    private void verifyWorldSeeds() {
        long expectedSeed = getConfig().getLong("shard.expected-seed", 0L);
        if (expectedSeed == 0L) {
            return;
        }
        for (World world : Bukkit.getWorlds()) {
            if (world.getSeed() != expectedSeed) {
                getLogger().severe("=================================================================");
                getLogger().severe("SEED MISMATCH DETECTED IN WORLD '" + world.getName() + "'!");
                getLogger().severe("Expected seed: " + expectedSeed + " | Actual seed: " + world.getSeed());
                getLogger().severe("=================================================================");
            }
        }
    }

    public String readBridgeSetting(String key) {
        String path = getConfig().getString("settings-bridge-file", "plugins/MeteorSMP/settings.txt");
        File file = new File(path);
        if (!file.exists()) {
            return "";
        }
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                int idx = line.indexOf('=');
                if (idx > 0 && line.substring(0, idx).trim().equals(key)) {
                    return line.substring(idx + 1).trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public void sendVelocityTransfer(Player player, String targetServerId) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(baos)) {
            out.writeUTF("Connect");
            out.writeUTF(targetServerId);
            player.sendPluginMessage(this, CHANNEL_BUNGEECORD, baos.toByteArray());
        } catch (IOException ex) {
            getLogger().log(Level.SEVERE, "Failed to encode Velocity Connect plugin message for " + player.getName(), ex);
        }
    }

    public void publishRedis(String channel, String payload) {
        if (redisConnection == null || !redisConnection.isOpen()) {
            return;
        }
        redisConnection.async().publish(channel, payload);
    }

    public void registerCommand(Command command) {
        Bukkit.getCommandMap().register("glotiancore", command);
    }

    public Component parseMiniMessage(String text) {
        return miniMessage.deserialize(text);
    }

    public static String toSmallCaps(String plain) {
        if (plain == null || plain.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(plain.length());
        for (int i = 0; i < plain.length(); i++) {
            char c = plain.charAt(i);
            char lower = Character.toLowerCase(c);
            sb.append(SMALL_CAPS_MAP.getOrDefault(lower, c));
        }
        return sb.toString();
    }

    public String getShardId() {
        return shardId;
    }

    public Gson getGson() {
        return gson;
    }

    public MiniMessage getMiniMessage() {
        return miniMessage;
    }

    public RedisCommands<String, String> getRedisSync() {
        return redisConnection.sync();
    }

    public RedisAsyncCommands<String, String> getRedisAsync() {
        return redisConnection.async();
    }

    public long getRedisPingMs() {
        return redisPingMs.get();
    }

    public void setRedisPingMs(long pingMs) {
        this.redisPingMs.set(pingMs);
    }

    public GridManager getGridManager() {
        return gridManager;
    }

    public PlayerStateSerializer getStateSerializer() {
        return stateSerializer;
    }

    public SeamBoundaryEngine getSeamBoundaryEngine() {
        return seamBoundaryEngine;
    }

    public SeamPacketInterceptor getSeamPacketInterceptor() {
        return seamPacketInterceptor;
    }

    public AtomicTransferEngine getAtomicTransferEngine() {
        return atomicTransferEngine;
    }

    public BorderBlockMirror getBorderBlockMirror() {
        return borderBlockMirror;
    }

    public PacketEventsGhostMirror getPacketEventsGhostMirror() {
        return packetEventsGhostMirror;
    }

    public ClusterSocialAndCommands getClusterSocialAndCommands() {
        return clusterSocialAndCommands;
    }

    public RtpSystem getRtpSystem() {
        return rtpSystem;
    }

    public HomeSystem getHomeSystem() {
        return homeSystem;
    }

    public TpaSystem getTpaSystem() {
        return tpaSystem;
    }

    public UpdateChecker getUpdateChecker() {
        return updateChecker;
    }
}
