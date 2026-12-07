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

import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Binary encoding of everything that is stored.
 * <p>
 * Items use {@link ItemStack#serializeAsBytes()}, the server's own format. It
 * carries the full component/NBT set, so custom and modded items survive
 * without a packet library, and older payloads are upgraded on read.
 * <p>
 * Slots are length prefixed and decoded individually: one unreadable item is
 * reported rather than corrupting the whole payload.
 */
public final class Codec {

    private static final int ITEMS_MAGIC = 0x494E5601;
    private static final int SNAPSHOT_MAGIC = 0x494E5330;
    private static final int POTIONS_MAGIC = 0x494E5040;

    private static final int ITEMS_FORMAT = 1;
    private static final int POTIONS_FORMAT = 1;
    /**
     * 2 added the status block (absorption, exhaustion, air, fire, fall distance).
     * 3 added the balance block.
     */
    private static final int SNAPSHOT_FORMAT = 4;

    private Codec() {
    }

    // ---------------------------------------------------------------- items

    public static byte[] encodeItems(ItemStack[] items) throws CodecException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeInt(ITEMS_MAGIC);
            out.writeInt(ITEMS_FORMAT);
            out.writeInt(items.length);
            for (ItemStack item : items) {
                if (item == null || item.getType().isAir()) {
                    out.writeInt(0);
                    continue;
                }
                byte[] encoded = item.serializeAsBytes();
                out.writeInt(encoded.length);
                out.write(encoded);
            }
        } catch (IOException | RuntimeException e) {
            throw new CodecException("Could not encode items", e);
        }
        return buffer.toByteArray();
    }

    public static ItemStack[] decodeItems(byte[] data) throws CodecException {
        if (data == null || data.length == 0) {
            return new ItemStack[0];
        }
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(data)))) {
            if (in.readInt() != ITEMS_MAGIC) {
                throw new CodecException("Not an InvSYNC item payload");
            }
            int format = in.readInt();
            if (format > ITEMS_FORMAT) {
                throw new CodecException("Item payload was written by a newer InvSYNC version (format " + format + ")");
            }
            int slots = in.readInt();
            if (slots < 0 || slots > 256) {
                throw new CodecException("Implausible slot count: " + slots);
            }
            ItemStack[] items = new ItemStack[slots];
            for (int slot = 0; slot < slots; slot++) {
                int length = in.readInt();
                if (length < 0 || length > 1 << 22) {
                    throw new CodecException("Implausible item length in slot " + slot + ": " + length);
                }
                if (length == 0) {
                    continue;
                }
                byte[] encoded = in.readNBytes(length);
                if (encoded.length != length) {
                    throw new CodecException("Truncated payload in slot " + slot);
                }
                try {
                    items[slot] = ItemStack.deserializeBytes(encoded);
                } catch (RuntimeException e) {
                    throw new CodecException("Unreadable item in slot " + slot, e);
                }
            }
            return items;
        } catch (CodecException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new CodecException("Could not decode items", e);
        }
    }

    // -------------------------------------------------------------- potions

    public static byte[] encodePotions(Collection<PotionEffect> effects) throws CodecException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeInt(POTIONS_MAGIC);
            out.writeInt(POTIONS_FORMAT);
            out.writeInt(effects.size());
            for (PotionEffect effect : effects) {
                out.writeUTF(effect.getType().getKey().toString());
                out.writeInt(effect.getDuration());
                out.writeInt(effect.getAmplifier());
                out.writeBoolean(effect.isAmbient());
                out.writeBoolean(effect.hasParticles());
                out.writeBoolean(effect.hasIcon());
            }
        } catch (IOException | RuntimeException e) {
            throw new CodecException("Could not encode potion effects", e);
        }
        return buffer.toByteArray();
    }

    public static List<PotionEffect> decodePotions(byte[] data) throws CodecException {
        List<PotionEffect> effects = new ArrayList<>();
        if (data == null || data.length == 0) {
            return effects;
        }
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(data)))) {
            if (in.readInt() != POTIONS_MAGIC) {
                throw new CodecException("Not an InvSYNC potion payload");
            }
            int format = in.readInt();
            if (format > POTIONS_FORMAT) {
                throw new CodecException("Potion payload was written by a newer InvSYNC version");
            }
            int count = in.readInt();
            if (count < 0 || count > 256) {
                throw new CodecException("Implausible effect count: " + count);
            }
            for (int i = 0; i < count; i++) {
                String key = in.readUTF();
                int duration = in.readInt();
                int amplifier = in.readInt();
                boolean ambient = in.readBoolean();
                boolean particles = in.readBoolean();
                boolean icon = in.readBoolean();
                PotionEffectType type = lookupEffect(key);
                // An effect removed by a Minecraft update is dropped rather than
                // failing the login. Cosmetic state, not an item.
                if (type != null) {
                    effects.add(new PotionEffect(type, duration, amplifier, ambient, particles, icon));
                }
            }
            return effects;
        } catch (CodecException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new CodecException("Could not decode potion effects", e);
        }
    }

    private static PotionEffectType lookupEffect(String key) {
        NamespacedKey parsed = NamespacedKey.fromString(key);
        return parsed == null ? null : Registry.EFFECT.get(parsed);
    }

    // ------------------------------------------------------------- snapshot

    public static byte[] encodeSnapshot(PlayerSnapshot snapshot) throws CodecException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(SNAPSHOT_MAGIC);
            out.writeInt(snapshot.variableEnderchest == null ? 3 : SNAPSHOT_FORMAT);
            out.writeInt(snapshot.dataVersion);
            out.writeLong(snapshot.capturedAt);
            writeBlock(out, snapshot.inventory);
            writeBlock(out, snapshot.armor);
            writeBlock(out, snapshot.offhand);
            writeBlock(out, snapshot.enderchest);
            writeBlock(out, snapshot.potions);
            out.writeInt(snapshot.xpLevel);
            out.writeFloat(snapshot.xpProgress);
            out.writeInt(snapshot.totalExperience);
            out.writeDouble(snapshot.health);
            out.writeDouble(snapshot.maxHealth);
            out.writeInt(snapshot.foodLevel);
            out.writeFloat(snapshot.saturation);
            out.writeUTF(snapshot.gameMode == null ? "" : snapshot.gameMode);
            out.writeBoolean(snapshot.hasStatus);
            if (snapshot.hasStatus) {
                out.writeDouble(snapshot.absorption);
                out.writeFloat(snapshot.exhaustion);
                out.writeInt(snapshot.remainingAir);
                out.writeInt(snapshot.fireTicks);
                out.writeFloat(snapshot.fallDistance);
            }
            out.writeBoolean(snapshot.hasBalance);
            if (snapshot.hasBalance) {
                out.writeUTF(snapshot.balance.toPlainString());
                out.writeUTF(snapshot.balanceCurrency == null ? "" : snapshot.balanceCurrency);
            }
            if (snapshot.variableEnderchest != null) {
                out.writeByte(snapshot.variableEnderRows);
                writeBlock(out, snapshot.variableEnderchest);
            }
        } catch (IOException e) {
            throw new CodecException("Could not encode snapshot", e);
        }
        return buffer.toByteArray();
    }

    public static PlayerSnapshot decodeSnapshot(byte[] data) throws CodecException {
        if (data == null || data.length == 0) {
            throw new CodecException("Empty snapshot payload");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (in.readInt() != SNAPSHOT_MAGIC) {
                throw new CodecException("Not an InvSYNC snapshot payload");
            }
            int format = in.readInt();
            if (format > SNAPSHOT_FORMAT) {
                throw new CodecException("Snapshot was written by a newer InvSYNC version");
            }
            PlayerSnapshot snapshot = new PlayerSnapshot();
            snapshot.dataVersion = in.readInt();
            snapshot.capturedAt = in.readLong();
            snapshot.inventory = readBlock(in);
            snapshot.armor = readBlock(in);
            snapshot.offhand = readBlock(in);
            snapshot.enderchest = readBlock(in);
            snapshot.potions = readBlock(in);
            snapshot.xpLevel = in.readInt();
            snapshot.xpProgress = in.readFloat();
            snapshot.totalExperience = in.readInt();
            snapshot.health = in.readDouble();
            snapshot.maxHealth = in.readDouble();
            snapshot.foodLevel = in.readInt();
            snapshot.saturation = in.readFloat();
            String gameMode = in.readUTF();
            snapshot.gameMode = gameMode.isEmpty() ? null : gameMode;
            // Rows written before format 2 carry no status block.
            if (format >= 2 && in.readBoolean()) {
                snapshot.hasStatus = true;
                snapshot.absorption = in.readDouble();
                snapshot.exhaustion = in.readFloat();
                snapshot.remainingAir = in.readInt();
                snapshot.fireTicks = in.readInt();
                snapshot.fallDistance = in.readFloat();
            }
            if (format >= 3 && in.readBoolean()) {
                try {
                    snapshot.balance = new java.math.BigDecimal(in.readUTF());
                } catch (NumberFormatException e) {
                    throw new CodecException("Stored balance is not a number", e);
                }
                snapshot.hasBalance = true;
                String currency = in.readUTF();
                snapshot.balanceCurrency = currency.isEmpty() ? null : currency;
            }
            if (format >= 4) {
                snapshot.variableEnderRows = in.readUnsignedByte();
                snapshot.variableEnderchest = readBlock(in);
                if (snapshot.variableEnderRows < 1 || snapshot.variableEnderRows > 6 || snapshot.variableEnderchest == null) {
                    throw new CodecException("Invalid virtual ender chest");
                }
            }
            return snapshot;
        } catch (CodecException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new CodecException("Could not decode snapshot", e);
        }
    }

    private static void writeBlock(DataOutputStream out, byte[] block) throws IOException {
        if (block == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(block.length);
        out.write(block);
    }

    private static byte[] readBlock(DataInputStream in) throws IOException, CodecException {
        int length = in.readInt();
        if (length < 0) {
            return null;
        }
        if (length > 1 << 24) {
            throw new CodecException("Implausible block length: " + length);
        }
        byte[] block = in.readNBytes(length);
        if (block.length != length) {
            throw new CodecException("Truncated snapshot block");
        }
        return block;
    }
}
