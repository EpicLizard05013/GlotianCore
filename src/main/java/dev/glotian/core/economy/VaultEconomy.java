package dev.glotian.core.economy;

import dev.glotian.core.GlotianCorePlugin;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import net.milkbowl.vault.economy.EconomyResponse.ResponseType;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.ServicePriority;

import java.util.List;
import java.util.UUID;

import static dev.glotian.core.economy.EconomyService.Currency.MONEY;

public final class VaultEconomy implements Economy {

    private final GlotianCorePlugin plugin;
    private final EconomyService economy;

    private VaultEconomy(GlotianCorePlugin plugin, EconomyService economy) {
        this.plugin = plugin;
        this.economy = economy;
    }

    public static void register(GlotianCorePlugin plugin, EconomyService economy) {
        Bukkit.getServicesManager().register(Economy.class, new VaultEconomy(plugin, economy), plugin, ServicePriority.Highest);
    }

    private EconomyResponse change(UUID id, double amount, boolean deposit) {
        long units = MONEY.toUnits(Math.max(0.0, amount));
        boolean ok = amount >= 0;
        if (ok && deposit) {
            economy.add(id, MONEY, units);
        } else if (ok) {
            ok = economy.take(id, MONEY, units);
        }
        return new EconomyResponse(ok ? amount : 0, MONEY.fromUnits(economy.balance(id, MONEY)),
                ok ? ResponseType.SUCCESS : ResponseType.FAILURE, ok ? null : "Transaction failed");
    }

    private static EconomyResponse noBanks() {
        return new EconomyResponse(0, 0, ResponseType.NOT_IMPLEMENTED, "Banks are not supported");
    }

    @Override
    public boolean isEnabled() {
        return plugin.isEnabled();
    }

    @Override
    public String getName() {
        return "GlotianCore";
    }

    @Override
    public boolean hasBankSupport() {
        return false;
    }

    @Override
    public int fractionalDigits() {
        return 2;
    }

    @Override
    public String format(double amount) {
        return MONEY.format(MONEY.toUnits(amount));
    }

    @Override
    public String currencyNamePlural() {
        return "Dollars";
    }

    @Override
    public String currencyNameSingular() {
        return "Dollar";
    }

    @Override
    public boolean hasAccount(String name) {
        return true;
    }

    @Override
    public double getBalance(String name) {
        return MONEY.fromUnits(economy.balance(Bukkit.getOfflinePlayer(name).getUniqueId(), MONEY));
    }

    @Override
    public boolean has(String name, double amount) {
        return getBalance(name) >= amount;
    }

    @Override
    public EconomyResponse withdrawPlayer(String name, double amount) {
        return change(Bukkit.getOfflinePlayer(name).getUniqueId(), amount, false);
    }

    @Override
    public EconomyResponse depositPlayer(String name, double amount) {
        return change(Bukkit.getOfflinePlayer(name).getUniqueId(), amount, true);
    }

    @Override
    public boolean createPlayerAccount(String name) {
        return true;
    }

    @Override
    public boolean hasAccount(String name, String world) {
        return true;
    }

    @Override
    public double getBalance(String name, String world) {
        return MONEY.fromUnits(economy.balance(Bukkit.getOfflinePlayer(name).getUniqueId(), MONEY));
    }

    @Override
    public boolean has(String name, String world, double amount) {
        return getBalance(name) >= amount;
    }

    @Override
    public EconomyResponse withdrawPlayer(String name, String world, double amount) {
        return change(Bukkit.getOfflinePlayer(name).getUniqueId(), amount, false);
    }

    @Override
    public EconomyResponse depositPlayer(String name, String world, double amount) {
        return change(Bukkit.getOfflinePlayer(name).getUniqueId(), amount, true);
    }

    @Override
    public boolean createPlayerAccount(String name, String world) {
        return true;
    }

    @Override
    public boolean hasAccount(OfflinePlayer player) {
        return true;
    }

    @Override
    public double getBalance(OfflinePlayer player) {
        return MONEY.fromUnits(economy.balance(player.getUniqueId(), MONEY));
    }

    @Override
    public boolean has(OfflinePlayer player, double amount) {
        return getBalance(player) >= amount;
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, double amount) {
        return change(player.getUniqueId(), amount, false);
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, double amount) {
        return change(player.getUniqueId(), amount, true);
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player) {
        return true;
    }

    @Override
    public boolean hasAccount(OfflinePlayer player, String world) {
        return true;
    }

    @Override
    public double getBalance(OfflinePlayer player, String world) {
        return MONEY.fromUnits(economy.balance(player.getUniqueId(), MONEY));
    }

    @Override
    public boolean has(OfflinePlayer player, String world, double amount) {
        return getBalance(player) >= amount;
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, String world, double amount) {
        return change(player.getUniqueId(), amount, false);
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, String world, double amount) {
        return change(player.getUniqueId(), amount, true);
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player, String world) {
        return true;
    }

    @Override
    public EconomyResponse createBank(String name, String player) {
        return noBanks();
    }

    @Override
    public EconomyResponse createBank(String name, OfflinePlayer player) {
        return noBanks();
    }

    @Override
    public EconomyResponse deleteBank(String name) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankBalance(String name) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankHas(String name, double amount) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankWithdraw(String name, double amount) {
        return noBanks();
    }

    @Override
    public EconomyResponse bankDeposit(String name, double amount) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankOwner(String name, String player) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankOwner(String name, OfflinePlayer player) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankMember(String name, String player) {
        return noBanks();
    }

    @Override
    public EconomyResponse isBankMember(String name, OfflinePlayer player) {
        return noBanks();
    }

    @Override
    public List<String> getBanks() {
        return List.of();
    }
}
