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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stored format has to survive plugin updates. A snapshot that cannot be
 * read is a player who cannot log in, so the compatibility rules are pinned here.
 */
class SnapshotFormatTest {
    @Test
    void preservesVirtualEnderChestAndLegacyPayloads() throws Exception {
        PlayerSnapshot profile = new PlayerSnapshot();
        byte[] legacy = Codec.encodeSnapshot(profile);
        org.junit.jupiter.api.Assertions.assertEquals(3, java.nio.ByteBuffer.wrap(legacy).getInt(4));
        org.junit.jupiter.api.Assertions.assertNull(Codec.decodeSnapshot(legacy).variableEnderchest);
        profile.variableEnderRows = 6;
        profile.variableEnderchest = "nbtbytes:fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] encoded = Codec.encodeSnapshot(profile);
        PlayerSnapshot read = Codec.decodeSnapshot(encoded);
        org.junit.jupiter.api.Assertions.assertEquals(6, read.variableEnderRows);
        org.junit.jupiter.api.Assertions.assertArrayEquals(profile.variableEnderchest, read.variableEnderchest);
        profile.variableEnderRows = 7;
        org.junit.jupiter.api.Assertions.assertThrows(CodecException.class, () -> Codec.decodeSnapshot(Codec.encodeSnapshot(profile)));
    }


    private static final int SNAPSHOT_MAGIC = 0x494E5330;

    private static PlayerSnapshot sample(long seed) {
        Random random = new Random(seed);
        PlayerSnapshot snapshot = new PlayerSnapshot();
        snapshot.dataVersion = 4189;
        snapshot.capturedAt = Math.abs(random.nextLong() % 4_000_000_000_000L);
        snapshot.inventory = randomBytes(random, 200);
        snapshot.armor = randomBytes(random, 40);
        snapshot.offhand = randomBytes(random, 10);
        snapshot.enderchest = randomBytes(random, 150);
        snapshot.potions = randomBytes(random, 30);
        snapshot.xpLevel = random.nextInt(1000);
        snapshot.xpProgress = random.nextFloat();
        snapshot.totalExperience = random.nextInt(100000);
        snapshot.health = random.nextDouble() * 20.0;
        snapshot.maxHealth = 20.0 + random.nextInt(20);
        snapshot.foodLevel = random.nextInt(21);
        snapshot.saturation = random.nextFloat() * 5f;
        snapshot.gameMode = "SURVIVAL";
        snapshot.hasStatus = true;
        snapshot.absorption = random.nextDouble() * 10.0;
        snapshot.exhaustion = random.nextFloat() * 4f;
        snapshot.remainingAir = random.nextInt(300);
        snapshot.fireTicks = random.nextInt(200);
        snapshot.fallDistance = random.nextFloat() * 50f;
        return snapshot;
    }

    private static byte[] randomBytes(Random random, int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

    @Test
    @DisplayName("2000 random snapshots survive an encode and decode round trip")
    void roundTripIsLossless() throws Exception {
        for (long seed = 0; seed < 2000; seed++) {
            PlayerSnapshot original = sample(seed);
            PlayerSnapshot restored = Codec.decodeSnapshot(Codec.encodeSnapshot(original));

            assertEquals(original.dataVersion, restored.dataVersion, "dataVersion, seed " + seed);
            assertEquals(original.capturedAt, restored.capturedAt, "capturedAt, seed " + seed);
            assertArrayEquals(original.inventory, restored.inventory, "inventory, seed " + seed);
            assertArrayEquals(original.armor, restored.armor, "armor, seed " + seed);
            assertArrayEquals(original.offhand, restored.offhand, "offhand, seed " + seed);
            assertArrayEquals(original.enderchest, restored.enderchest, "enderchest, seed " + seed);
            assertArrayEquals(original.potions, restored.potions, "potions, seed " + seed);
            assertEquals(original.xpLevel, restored.xpLevel);
            assertEquals(original.xpProgress, restored.xpProgress);
            assertEquals(original.totalExperience, restored.totalExperience);
            assertEquals(original.health, restored.health);
            assertEquals(original.maxHealth, restored.maxHealth);
            assertEquals(original.foodLevel, restored.foodLevel);
            assertEquals(original.saturation, restored.saturation);
            assertEquals(original.gameMode, restored.gameMode);
            assertTrue(restored.hasStatus);
            assertEquals(original.absorption, restored.absorption);
            assertEquals(original.exhaustion, restored.exhaustion);
            assertEquals(original.remainingAir, restored.remainingAir);
            assertEquals(original.fireTicks, restored.fireTicks);
            assertEquals(original.fallDistance, restored.fallDistance);
        }
    }

    @Test
    @DisplayName("a section that was not synchronised stays null instead of becoming empty")
    void nullSectionsStayNull() throws Exception {
        PlayerSnapshot original = sample(1);
        original.enderchest = null;
        original.potions = null;
        PlayerSnapshot restored = Codec.decodeSnapshot(Codec.encodeSnapshot(original));

        assertNull(restored.enderchest, "a disabled section must not come back as empty");
        assertNull(restored.potions);
        assertArrayEquals(original.inventory, restored.inventory, "other sections stay untouched");
    }

    @Test
    @DisplayName("an empty section stays empty and does not turn into null")
    void emptySectionsStayEmpty() throws Exception {
        PlayerSnapshot original = sample(2);
        original.inventory = new byte[0];
        PlayerSnapshot restored = Codec.decodeSnapshot(Codec.encodeSnapshot(original));

        assertNotNull(restored.inventory, "an empty inventory must not collapse into a disabled one");
        assertEquals(0, restored.inventory.length);
    }

    @Test
    @DisplayName("a format 1 payload still decodes and carries no status block")
    void formatOneRemainsReadable() throws Exception {
        byte[] legacy = writeFormatOne();
        PlayerSnapshot restored = Codec.decodeSnapshot(legacy);

        assertEquals(3953, restored.dataVersion);
        assertEquals(1234567890L, restored.capturedAt);
        assertArrayEquals(new byte[]{1, 2, 3}, restored.inventory);
        assertNull(restored.armor);
        assertEquals(30, restored.xpLevel);
        assertEquals("CREATIVE", restored.gameMode);
        assertFalse(restored.hasStatus, "format 1 has no status block, so it must not be applied");
        assertEquals(0.0, restored.absorption);
    }

    @Test
    @DisplayName("a payload from a newer format is refused rather than misread")
    void newerFormatIsRefused() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(SNAPSHOT_MAGIC);
            out.writeInt(99);
        }
        CodecException failure = assertThrows(CodecException.class, () -> Codec.decodeSnapshot(buffer.toByteArray()));
        assertTrue(failure.getMessage().contains("newer"), failure.getMessage());
    }

    @Test
    @DisplayName("foreign or damaged payloads raise a decode error instead of silent data")
    void damagedPayloadsAreRejected() throws Exception {
        assertThrows(CodecException.class, () -> Codec.decodeSnapshot(new byte[]{9, 9, 9, 9, 9}));
        assertThrows(CodecException.class, () -> Codec.decodeSnapshot(new byte[0]));
        assertThrows(CodecException.class, () -> Codec.decodeSnapshot(null));

        byte[] valid = Codec.encodeSnapshot(sample(7));
        for (int cut = 1; cut < valid.length; cut += 7) {
            byte[] truncated = Arrays.copyOf(valid, cut);
            assertThrows(CodecException.class, () -> Codec.decodeSnapshot(truncated),
                    "truncation at " + cut + " should be detected");
        }
    }

    @Test
    @DisplayName("potion payloads are refused when they claim an implausible size")
    void implausiblePotionCountIsRejected() {
        assertThrows(CodecException.class, () -> Codec.decodePotions(new byte[]{1, 2, 3, 4}));
    }

    @Test
    @DisplayName("a format 2 payload decodes with status but without a balance")
    void formatTwoRemainsReadable() throws Exception {
        PlayerSnapshot restored = Codec.decodeSnapshot(writeFormatTwo());

        assertTrue(restored.hasStatus, "format 2 does carry a status block");
        assertEquals(7.5, restored.absorption);
        assertEquals(240, restored.remainingAir);
        assertFalse(restored.hasBalance, "format 2 has no balance, so none may be applied");
        assertNull(restored.balance);
    }

    @Test
    @DisplayName("a balance survives the round trip without precision loss")
    void balanceRoundTripKeepsPrecision() throws Exception {
        PlayerSnapshot original = sample(3);
        original.hasBalance = true;
        original.balance = new java.math.BigDecimal("1234567.8901");
        original.balanceCurrency = "Coins";

        PlayerSnapshot restored = Codec.decodeSnapshot(Codec.encodeSnapshot(original));
        assertTrue(restored.hasBalance);
        assertEquals(0, original.balance.compareTo(restored.balance));
        assertEquals("1234567.8901", restored.balance.toPlainString());
        assertEquals("Coins", restored.balanceCurrency);
    }

    @Test
    @DisplayName("economy off means no balance is stored, not a balance of zero")
    void missingBalanceStaysMissing() throws Exception {
        PlayerSnapshot original = sample(4);
        original.hasBalance = false;
        original.balance = null;

        PlayerSnapshot restored = Codec.decodeSnapshot(Codec.encodeSnapshot(original));
        assertFalse(restored.hasBalance);
        assertNull(restored.balance);
    }

    /** Builds a payload exactly as the status release wrote it, format 2. */
    private static byte[] writeFormatTwo() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(SNAPSHOT_MAGIC);
            out.writeInt(2);
            out.writeInt(4189);
            out.writeLong(1700000000000L);
            out.writeInt(2);
            out.write(new byte[]{7, 7});
            out.writeInt(-1);
            out.writeInt(-1);
            out.writeInt(-1);
            out.writeInt(-1);
            out.writeInt(12);
            out.writeFloat(0.25f);
            out.writeInt(400);
            out.writeDouble(15.0);
            out.writeDouble(20.0);
            out.writeInt(20);
            out.writeFloat(5.0f);
            out.writeUTF("SURVIVAL");
            out.writeBoolean(true);
            out.writeDouble(7.5);
            out.writeFloat(1.25f);
            out.writeInt(240);
            out.writeInt(0);
            out.writeFloat(0f);
        }
        return buffer.toByteArray();
    }

    /** Builds a payload exactly as version 1.0-RELEASE wrote it. */
    private static byte[] writeFormatOne() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(SNAPSHOT_MAGIC);
            out.writeInt(1);
            out.writeInt(3953);
            out.writeLong(1234567890L);
            out.writeInt(3);
            out.write(new byte[]{1, 2, 3}); // inventory
            out.writeInt(-1);               // armor: not synchronised
            out.writeInt(-1);               // offhand
            out.writeInt(-1);               // enderchest
            out.writeInt(-1);               // potions
            out.writeInt(30);               // xp level
            out.writeFloat(0.5f);
            out.writeInt(1500);
            out.writeDouble(18.0);
            out.writeDouble(20.0);
            out.writeInt(17);
            out.writeFloat(3.5f);
            out.writeUTF("CREATIVE");
        }
        return buffer.toByteArray();
    }
}
