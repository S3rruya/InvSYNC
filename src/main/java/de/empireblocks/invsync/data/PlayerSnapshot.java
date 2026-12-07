/*
 * InvSYNC - Cross-server player data synchronisation over MySQL
 * Copyright (C) 2026  LucasTHCR
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package de.empireblocks.invsync.data;

import de.empireblocks.invsync.config.Settings;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;

import java.util.List;

/**
 * One complete state of a player.
 * <p>
 * A null section means "not synchronised" and is left alone. An empty section
 * means "synchronised and empty" and is applied. Collapsing the two duplicates
 * items: a player who empties their inventory would get the contents back on
 * the next server.
 * <p>
 * {@link #decode()} runs off the main thread during login so corrupt data is
 * found before the player enters the world. {@link #apply(Player, Settings)}
 * writes decoded state only and needs the main thread.
 */
public final class PlayerSnapshot {

    public int dataVersion;
    public long capturedAt;

    public byte[] inventory;
    public byte[] armor;
    public byte[] offhand;
    public byte[] enderchest;
    public byte[] variableEnderchest;
    public int variableEnderRows;
    public byte[] potions;

    public int xpLevel;
    public float xpProgress;
    public int totalExperience;

    public double health;
    public double maxHealth;
    public int foodLevel;
    public float saturation;

    public String gameMode;

    /** False when the status block was not captured, so it is never applied as zeroes. */
    public boolean hasStatus;
    public double absorption;
    public float exhaustion;
    public int remainingAir;
    public int fireTicks;
    public float fallDistance;

    /** False when economy sync is off, so a balance is never written as zero. */
    public boolean hasBalance;
    public java.math.BigDecimal balance;
    public String balanceCurrency;

    private ItemStack[] decodedInventory;
    private ItemStack[] decodedArmor;
    private ItemStack[] decodedOffhand;
    private ItemStack[] decodedEnderchest;
    private List<PotionEffect> decodedPotions;
    private boolean decoded;

    /** Reads the live player state. Main thread only, but does no I/O. */
    public static PlayerSnapshot capture(Player player, Settings settings) throws CodecException {
        PlayerSnapshot snapshot = new PlayerSnapshot();
        snapshot.dataVersion = currentDataVersion();
        snapshot.capturedAt = System.currentTimeMillis();

        PlayerInventory inventory = player.getInventory();
        if (settings.syncInventory) {
            snapshot.inventory = Codec.encodeItems(inventory.getStorageContents());
        }
        if (settings.syncArmor) {
            snapshot.armor = Codec.encodeItems(inventory.getArmorContents());
        }
        if (settings.syncOffhand) {
            snapshot.offhand = Codec.encodeItems(new ItemStack[]{inventory.getItemInOffHand()});
        }
        if (settings.syncEnderchest) {
            snapshot.enderchest = Codec.encodeItems(player.getEnderChest().getContents());
        }
        if (settings.syncPotions) {
            snapshot.potions = Codec.encodePotions(player.getActivePotionEffects());
        }

        snapshot.xpLevel = player.getLevel();
        snapshot.xpProgress = player.getExp();
        snapshot.totalExperience = player.getTotalExperience();

        snapshot.health = player.getHealth();
        snapshot.maxHealth = maxHealthOf(player);
        snapshot.foodLevel = player.getFoodLevel();
        snapshot.saturation = player.getSaturation();
        snapshot.gameMode = player.getGameMode().name();

        if (settings.syncStatus) {
            snapshot.hasStatus = true;
            snapshot.absorption = player.getAbsorptionAmount();
            snapshot.exhaustion = player.getExhaustion();
            snapshot.remainingAir = player.getRemainingAir();
            snapshot.fireTicks = player.getFireTicks();
            snapshot.fallDistance = player.getFallDistance();
        }
        return snapshot;
    }

    /** Turns stored bytes into items. Off the main thread, during login. */
    public void decode() throws CodecException {
        if (decoded) {
            return;
        }
        decodedInventory = inventory == null ? null : Codec.decodeItems(inventory);
        decodedArmor = armor == null ? null : Codec.decodeItems(armor);
        decodedOffhand = offhand == null ? null : Codec.decodeItems(offhand);
        decodedEnderchest = enderchest == null ? null : Codec.decodeItems(enderchest);
        decodedPotions = potions == null ? null : Codec.decodePotions(potions);
        decoded = true;
    }

    /** Writes the state onto the player. Main thread only. */
    public void apply(Player player, Settings settings) throws CodecException {
        decode();
        PlayerInventory playerInventory = player.getInventory();

        if (settings.syncInventory && decodedInventory != null) {
            playerInventory.setStorageContents(
                    fit(decodedInventory, playerInventory.getStorageContents().length));
        }
        if (settings.syncArmor && decodedArmor != null) {
            playerInventory.setArmorContents(fit(decodedArmor, 4));
        }
        if (settings.syncOffhand && decodedOffhand != null) {
            playerInventory.setItemInOffHand(decodedOffhand.length > 0 ? decodedOffhand[0] : null);
        }
        if (settings.syncEnderchest && decodedEnderchest != null) {
            player.getEnderChest().setContents(
                    fit(decodedEnderchest, player.getEnderChest().getSize()));
        }
        if (settings.syncPotions && decodedPotions != null) {
            for (PotionEffect active : player.getActivePotionEffects()) {
                player.removePotionEffect(active.getType());
            }
            for (PotionEffect effect : decodedPotions) {
                player.addPotionEffect(effect);
            }
        }

        if (settings.syncXp) {
            player.setLevel(Math.max(0, xpLevel));
            player.setExp(clamp(xpProgress, 0f, 0.9999f));
            player.setTotalExperience(Math.max(0, totalExperience));
        }

        if (settings.syncHealth) {
            AttributeInstance attribute = player.getAttribute(Attribute.MAX_HEALTH);
            double max = maxHealth > 0 ? maxHealth : 20.0;
            if (attribute != null) {
                attribute.setBaseValue(max);
            } else {
                max = maxHealthOf(player);
            }
            // A dead state would kill the player again on every login.
            player.setHealth(Math.min(Math.max(health, 1.0), max));
        }

        if (settings.syncHunger) {
            player.setFoodLevel(Math.min(Math.max(foodLevel, 0), 20));
            player.setSaturation(Math.max(saturation, 0f));
        }

        if (settings.syncStatus && hasStatus) {
            player.setAbsorptionAmount(Math.max(0.0, absorption));
            player.setExhaustion(Math.max(0f, exhaustion));
            player.setRemainingAir(Math.min(Math.max(remainingAir, 0), player.getMaximumAir()));
            player.setFireTicks(Math.max(0, fireTicks));
            // Kept on purpose: it closes the logout trick against fall damage.
            player.setFallDistance(Math.max(0f, fallDistance));
        }

        if (settings.syncGamemode && gameMode != null) {
            try {
                player.setGameMode(GameMode.valueOf(gameMode));
            } catch (IllegalArgumentException ignored) {
                // Unknown gamemode name, keep whatever the server assigned.
            }
        }

        player.updateInventory();
    }

    /** World data version, used to refuse payloads from a newer Minecraft version. No public API for this. */
    @SuppressWarnings("deprecation")
    public static int currentDataVersion() {
        try {
            return Bukkit.getUnsafe().getDataVersion();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static double maxHealthOf(Player player) {
        AttributeInstance attribute = player.getAttribute(Attribute.MAX_HEALTH);
        return attribute == null ? 20.0 : attribute.getValue();
    }

    /** Inventory sizes differ between versions. Shrinking is only allowed if nothing is lost. */
    private static ItemStack[] fit(ItemStack[] items, int size) throws CodecException {
        if (items.length == size) {
            return items;
        }
        for (int slot = size; slot < items.length; slot++) {
            if (items[slot] != null && !items[slot].getType().isAir()) {
                throw new CodecException("Stored data holds an item in slot " + slot
                        + ", but this inventory only has " + size + " slots");
            }
        }
        ItemStack[] result = new ItemStack[size];
        System.arraycopy(items, 0, result, 0, Math.min(items.length, size));
        return result;
    }

    private static float clamp(float value, float min, float max) {
        return Math.min(Math.max(value, min), max);
    }
}
