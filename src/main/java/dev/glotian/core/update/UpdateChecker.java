package dev.glotian.core.update;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.glotian.core.GlotianCorePlugin;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class UpdateChecker implements Listener {

    private static final String API_URL = "https://api.modrinth.com/v2/project/glotiancore/version";
    private static final String PAGE_URL = "https://modrinth.com/plugin/glotiancore/versions";
    private static final Pattern NUMBERS = Pattern.compile("\\d+(\\.\\d+)*");

    private final GlotianCorePlugin plugin;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private ScheduledTask task;
    private volatile String newerVersion;

    public UpdateChecker(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    /** Safe to call again after a config reload. */
    public void start() {
        shutdown();
        if (!plugin.getConfig().getBoolean("update-checker.enabled", true)) {
            newerVersion = null;
            return;
        }
        long hours = Math.max(1L, plugin.getConfig().getLong("update-checker.interval-hours", 6L));
        task = Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin, t -> check(null), 5L, TimeUnit.HOURS.toSeconds(hours), TimeUnit.SECONDS);
    }

    public void shutdown() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    /** Runs a check now. If sender is not null, the result is always reported to them. */
    public void check(CommandSender sender) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(API_URL))
                .header("User-Agent", "GlotianCore/" + currentVersion() + " (" + PAGE_URL + ")")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenAccept(response -> {
                    if (response.statusCode() != 200) {
                        fail(sender, "Modrinth returned HTTP " + response.statusCode());
                        return;
                    }
                    handle(response.body(), sender);
                })
                .exceptionally(ex -> {
                    fail(sender, ex.getMessage());
                    return null;
                });
    }

    private void handle(String body, CommandSender sender) {
        boolean releaseOnly = plugin.getConfig().getBoolean("update-checker.release-only", false);
        JsonArray versions = JsonParser.parseString(body).getAsJsonArray();

        String latest = null;
        for (JsonElement element : versions) {
            JsonObject version = element.getAsJsonObject();
            if (releaseOnly && !"release".equals(version.get("version_type").getAsString())) {
                continue;
            }
            String number = version.get("version_number").getAsString();
            if (latest == null || compare(number, latest) > 0) {
                latest = number;
            }
        }

        if (latest != null && compare(latest, currentVersion()) > 0) {
            newerVersion = latest;
            plugin.getLogger().warning("A new version is available: " + latest
                    + " (you have " + currentVersion() + "). Download: " + PAGE_URL);
            if (sender != null) {
                notifyUpdate(sender);
            }
        } else {
            newerVersion = null;
            if (sender != null) {
                send(sender, "<#00FF55>GlotianCore is up to date (" + currentVersion() + ").");
            }
        }
    }

    private void fail(CommandSender sender, String reason) {
        plugin.getLogger().warning("Update check failed: " + reason);
        if (sender != null) {
            send(sender, "<#FF2222>Update check failed. See console.");
        }
    }

    private void notifyUpdate(CommandSender sender) {
        send(sender, "<yellow>GlotianCore " + newerVersion + " is available <gray>(you have "
                + currentVersion() + ")\n<click:open_url:'" + PAGE_URL + "'><aqua><underlined>"
                + "Click here to download</underlined></aqua></click>");
    }

    private void send(CommandSender sender, String message) {
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin,
                    t -> player.sendMessage(plugin.parseMiniMessage(message)), null);
        } else {
            sender.sendMessage(plugin.parseMiniMessage(message));
        }
    }

    private String currentVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    /** Compares the first dotted number in each string, so "v1.2" > "1.1.9-SNAPSHOT". */
    static int compare(String a, String b) {
        String[] left = numbers(a).split("\\.");
        String[] right = numbers(b).split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int x = i < left.length ? Integer.parseInt(left[i]) : 0;
            int y = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static String numbers(String version) {
        Matcher matcher = NUMBERS.matcher(version);
        return matcher.find() ? matcher.group() : "0";
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (newerVersion != null && player.hasPermission("glotian.admin")) {
            notifyUpdate(player);
        }
    }
}
