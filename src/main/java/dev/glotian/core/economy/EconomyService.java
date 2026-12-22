package dev.glotian.core.economy;

import dev.glotian.core.GlotianCorePlugin;
import io.lettuce.core.ScriptOutputType;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.logging.Level;

public final class EconomyService implements Listener {

    public enum Currency {
        MONEY(2), SHARDS(0);

        private final int decimals;

        Currency(int decimals) {
            this.decimals = decimals;
        }

        String key() {
            return "glotian:eco:" + name().toLowerCase(Locale.ROOT);
        }

        public long toUnits(double amount) {
            return BigDecimal.valueOf(amount).movePointRight(decimals).setScale(0, RoundingMode.DOWN).longValue();
        }

        public double fromUnits(long units) {
            return BigDecimal.valueOf(units, decimals).doubleValue();
        }

        public String format(long units) {
            String number = BigDecimal.valueOf(units, decimals).toPlainString();
            return this == MONEY ? "$" + number : number + " shards";
        }
    }

    private static final String NAMES_KEY = "glotian:eco:names";
    private static final double MAX_AMOUNT = 1_000_000_000_000.0;

    private static final String TAKE = """
            local balance = tonumber(redis.call('HGET', KEYS[1], ARGV[1]) or '0')
            if balance < tonumber(ARGV[2]) then return 0 end
            redis.call('HINCRBY', KEYS[1], ARGV[1], '-' .. ARGV[2])
            return 1
            """;

    private static final String MOVE = """
            local balance = tonumber(redis.call('HGET', KEYS[1], ARGV[1]) or '0')
            if balance < tonumber(ARGV[2]) then return 0 end
            redis.call('HINCRBY', KEYS[1], ARGV[1], '-' .. ARGV[2])
            redis.call('HINCRBY', KEYS[1], ARGV[3], ARGV[2])
            return 1
            """;

    private final GlotianCorePlugin plugin;

    public EconomyService(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        register("balance", List.of("bal", "money"), (sender, args) -> show(sender, args, Currency.MONEY));
        register("shards", List.of(), (sender, args) -> show(sender, args, Currency.SHARDS));
        register("pay", List.of(), this::pay);
        register("eco", List.of(), this::admin);
    }

    public long balance(UUID id, Currency currency) {
        String value = plugin.getRedisSync().hget(currency.key(), id.toString());
        return value == null ? 0L : Long.parseLong(value);
    }

    public void add(UUID id, Currency currency, long units) {
        plugin.getRedisSync().hincrby(currency.key(), id.toString(), units);
    }

    public boolean take(UUID id, Currency currency, long units) {
        Long result = plugin.getRedisSync().eval(TAKE, ScriptOutputType.INTEGER,
                new String[]{currency.key()}, id.toString(), Long.toString(units));
        return result != null && result == 1L;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        plugin.getRedisAsync().hset(NAMES_KEY, player.getName().toLowerCase(Locale.ROOT), player.getUniqueId().toString());
    }

    private UUID find(String name) {
        String id = plugin.getRedisSync().hget(NAMES_KEY, name.toLowerCase(Locale.ROOT));
        return id == null ? null : UUID.fromString(id);
    }

    private void show(CommandSender sender, String[] args, Currency currency) {
        UUID id = args.length > 0 ? find(args[0]) : sender instanceof Player player ? player.getUniqueId() : null;
        if (id == null) {
            tell(sender, "<#FF2222>Player not found.");
            return;
        }
        String who = args.length > 0 ? args[0] + " has " : "You have ";
        tell(sender, "<#00FF55>" + plugin.getMiniMessage().escapeTags(who) + currency.format(balance(id, currency)));
    }

    private void pay(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player) || args.length < 2) {
            tell(sender, "<#FF2222>Usage (in game): /pay [player] [amount]");
            return;
        }
        UUID target = find(args[0]);
        long units = parse(args[1], Currency.MONEY);
        if (target == null || target.equals(player.getUniqueId()) || units <= 0) {
            tell(sender, "<#FF2222>Pick another player and an amount above 0.");
            return;
        }
        Long result = plugin.getRedisSync().eval(MOVE, ScriptOutputType.INTEGER,
                new String[]{Currency.MONEY.key()},
                player.getUniqueId().toString(), Long.toString(units), target.toString());
        tell(sender, result != null && result == 1L
                ? "<#00FF55>You paid " + plugin.getMiniMessage().escapeTags(args[0]) + " " + Currency.MONEY.format(units)
                : "<#FF2222>You do not have enough money.");
    }

    private void admin(CommandSender sender, String[] args) {
        if (!sender.hasPermission("glotian.admin")) {
            tell(sender, "<#FF2222>No permission.");
            return;
        }
        String usage = "<#FF2222>Usage: /eco [give/take/set] [player] [money/shards] [amount]";
        if (args.length < 4 || !(args[2].equalsIgnoreCase("money") || args[2].equalsIgnoreCase("shards"))) {
            tell(sender, usage);
            return;
        }
        String action = args[0].toLowerCase(Locale.ROOT);
        UUID target = find(args[1]);
        Currency currency = Currency.valueOf(args[2].toUpperCase(Locale.ROOT));
        long units = parse(args[3], currency);
        if (target == null || units < 0) {
            tell(sender, "<#FF2222>Unknown player or bad amount. The player must have joined once.");
            return;
        }
        switch (action) {
            case "give" -> add(target, currency, units);
            case "take" -> {
                if (!take(target, currency, units)) {
                    tell(sender, "<#FF2222>They do not have that much.");
                    return;
                }
            }
            case "set" -> plugin.getRedisSync().hset(currency.key(), target.toString(), Long.toString(units));
            default -> {
                tell(sender, usage);
                return;
            }
        }
        tell(sender, "<#00FF55>Done. New balance: " + currency.format(balance(target, currency)));
    }

    private static long parse(String text, Currency currency) {
        try {
            double value = Double.parseDouble(text);
            return value >= 0 && value <= MAX_AMOUNT ? currency.toUnits(value) : -1L;
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private void tell(CommandSender sender, String message) {
        sender.sendMessage(plugin.parseMiniMessage(message));
    }

    private void register(String name, List<String> aliases, BiConsumer<CommandSender, String[]> action) {
        plugin.registerCommand(new Command(name, "GlotianCore economy", "/" + name, aliases) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                Bukkit.getAsyncScheduler().runNow(plugin, task -> {
                    try {
                        action.accept(sender, args);
                    } catch (Exception ex) {
                        plugin.getLogger().log(Level.WARNING, "Economy command failed", ex);
                        tell(sender, "<#FF2222>Economy is unavailable right now.");
                    }
                });
                return true;
            }
        });
    }
}
