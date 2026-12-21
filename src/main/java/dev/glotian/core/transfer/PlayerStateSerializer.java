package dev.glotian.core.transfer;

import dev.glotian.core.GlotianCorePlugin;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntitySnapshot;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class PlayerStateSerializer {

    public record PotionEntry(
            String typeKey,
            int duration,
            int amplifier,
            boolean ambient,
            boolean particles,
            boolean icon
    ) {
    }

    public record TransferSnapshot(
            String uuid,
            String sourceShard,
            String targetShard,
            String worldName,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            double vx,
            double vy,
            double vz,
            boolean gliding,
            boolean sprinting,
            boolean sneaking,
            boolean swimming,
            boolean flying,
            boolean allowFlight,
            float fallDistance,
            int fireTicks,
            int remainingAir,
            double health,
            double maxHealth,
            double absorption,
            int foodLevel,
            float saturation,
            float exhaustion,
            int level,
            float exp,
            String gameMode,
            int heldSlot,
            List<PotionEntry> potionEffects,
            String storageBase64,
            String armorBase64,
            String offhandBase64,
            String enderChestBase64,
            String mountNbt,
            String mountType,
            long createdAtMs
    ) {
    }

    private final GlotianCorePlugin plugin;

    public PlayerStateSerializer(GlotianCorePlugin plugin) {
        this.plugin = plugin;
    }

    public TransferSnapshot capture(Player player, Location exactLocation, String targetShard) {
        Vector vel = player.getVelocity();
        PlayerInventory inv = player.getInventory();

        List<PotionEntry> effects = new ArrayList<>();
        for (PotionEffect effect : player.getActivePotionEffects()) {
            effects.add(new PotionEntry(
                    effect.getType().getKey().toString(),
                    effect.getDuration(),
                    effect.getAmplifier(),
                    effect.isAmbient(),
                    effect.hasParticles(),
                    effect.hasIcon()
            ));
        }

        AttributeInstance maxHealthAttr = player.getAttribute(Attribute.MAX_HEALTH);
        double maxHealth = maxHealthAttr != null ? maxHealthAttr.getValue() : 20.0;

        String mountNbt = null;
        String mountType = null;
        Entity vehicle = player.getVehicle();
        if (vehicle != null && vehicle.isValid()) {
            EntitySnapshot snapshot = vehicle.createSnapshot();
            if (snapshot != null) {
                mountNbt = snapshot.getAsString();
                mountType = vehicle.getType().name();
            }
        }

        return new TransferSnapshot(
                player.getUniqueId().toString(),
                plugin.getShardId(),
                targetShard,
                exactLocation.getWorld().getName(),
                exactLocation.getX(),
                exactLocation.getY(),
                exactLocation.getZ(),
                exactLocation.getYaw(),
                exactLocation.getPitch(),
                vel.getX(),
                vel.getY(),
                vel.getZ(),
                player.isGliding(),
                player.isSprinting(),
                player.isSneaking(),
                player.isSwimming(),
                player.isFlying(),
                player.getAllowFlight(),
                player.getFallDistance(),
                player.getFireTicks(),
                player.getRemainingAir(),
                player.getHealth(),
                maxHealth,
                player.getAbsorptionAmount(),
                player.getFoodLevel(),
                player.getSaturation(),
                player.getExhaustion(),
                player.getLevel(),
                player.getExp(),
                player.getGameMode().name(),
                inv.getHeldItemSlot(),
                effects,
                encodeItems(inv.getStorageContents()),
                encodeItems(inv.getArmorContents()),
                encodeItems(new ItemStack[]{inv.getItemInOffHand()}),
                encodeItems(player.getEnderChest().getContents()),
                mountNbt,
                mountType,
                System.currentTimeMillis()
        );
    }

    public String serializeCompressedBase64(TransferSnapshot snapshot) throws IOException {
        String json = plugin.getGson().toJson(snapshot);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(json.getBytes(StandardCharsets.UTF_8));
        }
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    public TransferSnapshot deserializeCompressedBase64(String base64) throws IOException {
        byte[] compressed = Base64.getDecoder().decode(base64);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] buffer = new byte[4096];
            int len;
            while ((len = gzip.read(buffer)) != -1) {
                out.write(buffer, 0, len);
            }
        }
        String json = out.toString(StandardCharsets.UTF_8);
        return plugin.getGson().fromJson(json, TransferSnapshot.class);
    }

    public void applyImmediatePlayerState(Player player, TransferSnapshot s) {
        try {
            player.setGameMode(GameMode.valueOf(s.gameMode()));
        } catch (IllegalArgumentException ignored) {
        }

        AttributeInstance maxHealthAttr = player.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealthAttr != null && s.maxHealth() > 0) {
            maxHealthAttr.setBaseValue(s.maxHealth());
        }

        double maxHp = maxHealthAttr != null ? maxHealthAttr.getValue() : 20.0;
        player.setHealth(Math.max(0.5, Math.min(s.health(), maxHp)));
        player.setAbsorptionAmount(Math.max(0.0, s.absorption()));
        player.setFoodLevel(Math.max(0, Math.min(20, s.foodLevel())));
        player.setSaturation(s.saturation());
        player.setExhaustion(s.exhaustion());
        player.setLevel(Math.max(0, s.level()));
        player.setExp(Math.max(0.0f, Math.min(1.0f, s.exp())));
        player.setFireTicks(s.fireTicks());
        player.setRemainingAir(s.remainingAir());
        player.setFallDistance(s.fallDistance());
        player.setAllowFlight(s.allowFlight());
        player.setSneaking(s.sneaking());
        player.setSwimming(s.swimming());

        for (PotionEffect active : new ArrayList<>(player.getActivePotionEffects())) {
            player.removePotionEffect(active.getType());
        }
        if (s.potionEffects() != null) {
            for (PotionEntry entry : s.potionEffects()) {
                NamespacedKey key = NamespacedKey.fromString(entry.typeKey());
                if (key == null) continue;
                PotionEffectType type = Registry.EFFECT.get(key);
                if (type != null) {
                    player.addPotionEffect(new PotionEffect(
                            type,
                            entry.duration(),
                            entry.amplifier(),
                            entry.ambient(),
                            entry.particles(),
                            entry.icon()
                    ));
                }
            }
        }

        PlayerInventory inv = player.getInventory();
        inv.clear();
        inv.setStorageContents(decodeItems(s.storageBase64()));
        inv.setArmorContents(decodeItems(s.armorBase64()));
        ItemStack[] offhand = decodeItems(s.offhandBase64());
        inv.setItemInOffHand(offhand.length > 0 ? offhand[0] : null);
        inv.setHeldItemSlot(Math.max(0, Math.min(8, s.heldSlot())));

        player.getEnderChest().clear();
        player.getEnderChest().setContents(decodeItems(s.enderChestBase64()));
        player.updateInventory();
    }

    public Entity respawnMount(Location spawnLoc, TransferSnapshot s) {
        if (s.mountNbt() == null || s.mountNbt().isEmpty()) {
            return null;
        }
        EntitySnapshot snapshot = Bukkit.getEntityFactory().createEntitySnapshot(s.mountNbt());
        return snapshot.createEntity(spawnLoc);
    }

    private String encodeItems(ItemStack[] items) {
        if (items == null || items.length == 0) {
            return "";
        }
        byte[] raw = ItemStack.serializeItemsAsBytes(items);
        return Base64.getEncoder().encodeToString(raw);
    }

    private ItemStack[] decodeItems(String base64) {
        if (base64 == null || base64.isEmpty()) {
            return new ItemStack[0];
        }
        byte[] raw = Base64.getDecoder().decode(base64);
        return ItemStack.deserializeItemsFromBytes(raw);
    }
}
