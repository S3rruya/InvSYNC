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

package de.empireblocks.invsync.storage;

import de.empireblocks.invsync.testing.EmbeddedDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.DataOutputStream;
import java.util.logging.Logger;
import org.junit.jupiter.api.io.TempDir;
import de.empireblocks.invsync.task.PendingRetryTask;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ownership lock is what keeps two servers from serving the same player.
 * If any of these fail, the plugin duplicates items.
 */
class OwnershipTest {

    /** Concurrency is a numbers game, so the race is run many times, not once. */
    private static final int RACE_ROUNDS = 1000;
    private static final int SERVERS_PER_RACE = 8;

    private static EmbeddedDatabase database;
    private static PlayerStore serverA;
    private static PlayerStore serverB;

    @BeforeAll
    static void startDatabase() throws Exception {
        database = new EmbeddedDatabase();
        serverA = database.storeFor("server-a");
        serverB = database.storeFor("server-b");
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        database.close();
    }

    @BeforeEach
    void clean() throws Exception {
        database.truncate();
    }

    private static byte[] payload(String marker) {
        return marker.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("first claim reports a first join, a later claim does not")
    void firstJoinIsDistinguishable() throws Exception {
        UUID player = UUID.randomUUID();
        assertEquals(PlayerStore.Ownership.TAKEN_FIRST_JOIN, serverA.acquire(player, "Steve"));
        serverA.release(player);
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Steve"));
    }

    @Test
    @DisplayName("a second server is refused while the first still owns the player")
    void secondServerIsRefusedWhileOwned() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        assertEquals(PlayerStore.Ownership.BUSY, serverB.acquire(player, "Steve"));
        assertEquals("server-a", serverA.holderOf(player));
    }

    @Test
    @DisplayName("handover: what A wrote is what B reads")
    void handoverCarriesTheData() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        assertTrue(serverA.save(player, "Steve", payload("from-a"), 4189, true));

        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Steve"));
        PlayerStore.StoredPlayer stored = serverB.load(player);
        assertNotNull(stored);
        assertTrue(stored.hasData());
        assertArrayEqualsUtf8("from-a", stored.payload());
        assertEquals(4189, stored.dataVersion());
        assertEquals(1L, stored.revision());
    }

    @Test
    @DisplayName("a save is refused once ownership has moved on")
    void saveIsRefusedAfterOwnershipMoved() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        serverA.save(player, "Steve", payload("from-a"), 1, true);
        serverB.acquire(player, "Steve");
        serverB.save(player, "Steve", payload("from-b"), 1, false);

        // A comes back late with an outdated session and must not win.
        assertFalse(serverA.save(player, "Steve", payload("stale-a"), 1, true));
        assertArrayEqualsUtf8("from-b", serverB.load(player).payload());
    }

    @Test
    @DisplayName("an abandoned claim is taken over only after the stale window")
    void staleClaimCanBeTakenOver() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve"); // A dies here, never releases

        assertEquals(PlayerStore.Ownership.BUSY, serverB.acquire(player, "Steve"));
        Thread.sleep(2200); // stale-after-ms is 2000 in the test settings
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Steve"));
        assertEquals("server-b", serverB.holderOf(player));
    }

    @Test
    @DisplayName("a live server keeps its claim past the stale window through the heartbeat")
    void heartbeatKeepsLiveClaim() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");

        // Twice the stale window (2000 ms in the test settings), refreshed like the task does.
        long end = System.currentTimeMillis() + 4500;
        while (System.currentTimeMillis() < end) {
            assertEquals(1, serverA.heartbeat(List.of(player)));
            assertEquals(PlayerStore.Ownership.BUSY, serverB.acquire(player, "Steve"));
            Thread.sleep(400);
        }
        assertEquals("server-a", serverA.holderOf(player));
    }

    @Test
    @DisplayName("heartbeat never touches a claim held by another server")
    void heartbeatIsScopedToOwnClaims() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        Thread.sleep(2200);
        assertEquals(0, serverB.heartbeat(List.of(player)));
        // Still abandoned from B's point of view, the refresh did not count for A.
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Steve"));
    }

    @Test
    @DisplayName("proxy switch: the next server waits for the final save of the previous one")
    void proxySwitchWaitsForTheFinalSave() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        serverA.save(player, "Steve", payload("auto-save"), 1, false);

        // The player stays on A past the stale window, A keeps refreshing.
        for (int i = 0; i < 6; i++) {
            Thread.sleep(400);
            serverA.heartbeat(List.of(player));
        }
        // B claims while the proxy still has the player on A. It must not get the auto-save.
        assertEquals(PlayerStore.Ownership.BUSY, serverB.acquire(player, "Steve"));

        // The proxy drops the player from A, A writes the session and hands over.
        assertTrue(serverA.save(player, "Steve", payload("final"), 1, true));
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Steve"));
        assertArrayEqualsUtf8("final", serverB.load(player).payload());
    }

    @Test
    @DisplayName("crash recovery releases only this server's own claims")
    void crashRecoveryIsScopedToOwnServer() throws Exception {
        UUID mine = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();
        serverA.acquire(mine, "Steve");
        serverB.acquire(theirs, "Alex");

        assertEquals(1, serverA.releaseOwnAfterCrash());
        assertNull(serverA.holderOf(mine));
        assertEquals("server-b", serverB.holderOf(theirs));
    }

    @Test
    @DisplayName("release does not touch a claim held by another server")
    void releaseOnlyAffectsOwnClaim() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        serverB.release(player);
        assertEquals("server-a", serverA.holderOf(player));
    }

    @Test
    @DisplayName(RACE_ROUNDS + " races between " + SERVERS_PER_RACE + " servers: exactly one winner each")
    void onlyOneServerEverWins() throws Exception {
        List<PlayerStore> servers = new java.util.ArrayList<>();
        for (int i = 0; i < SERVERS_PER_RACE; i++) {
            servers.add(database.storeFor("race-server-" + i));
        }
        ExecutorService pool = Executors.newFixedThreadPool(SERVERS_PER_RACE);
        AtomicInteger firstJoins = new AtomicInteger();
        try {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                UUID player = UUID.randomUUID();
                CountDownLatch startLine = new CountDownLatch(1);
                List<Callable<PlayerStore.Ownership>> attempts = new java.util.ArrayList<>();
                for (PlayerStore server : servers) {
                    attempts.add(() -> {
                        startLine.await();
                        return server.acquire(player, "Steve");
                    });
                }
                List<Future<PlayerStore.Ownership>> futures = new java.util.ArrayList<>();
                for (Callable<PlayerStore.Ownership> attempt : attempts) {
                    futures.add(pool.submit(attempt));
                }
                startLine.countDown();

                int winners = 0;
                for (Future<PlayerStore.Ownership> future : futures) {
                    PlayerStore.Ownership result = future.get(30, TimeUnit.SECONDS);
                    if (result == PlayerStore.Ownership.TAKEN_FIRST_JOIN) {
                        firstJoins.incrementAndGet();
                        winners++;
                    } else if (result == PlayerStore.Ownership.TAKEN) {
                        winners++;
                    }
                }
                assertEquals(1, winners, "round " + round + " produced " + winners + " owners");
            }
        } finally {
            pool.shutdownNow();
        }
        // Every round starts from an empty row, so every winner is a first join.
        assertEquals(RACE_ROUNDS, firstJoins.get());
    }

    @Test
    @DisplayName("a full switch cycle repeated many times never loses or forks the data")
    void repeatedSwitchesStayConsistent() throws Exception {
        UUID player = UUID.randomUUID();
        PlayerStore[] servers = {serverA, serverB};
        String expected = null;

        for (int round = 0; round < 500; round++) {
            PlayerStore leaving = servers[round % 2];
            PlayerStore arriving = servers[(round + 1) % 2];

            PlayerStore.Ownership ownership = leaving.acquire(player, "Steve");
            assertTrue(ownership != PlayerStore.Ownership.BUSY, "round " + round + " could not claim");

            if (expected != null) {
                assertArrayEqualsUtf8(expected, leaving.load(player).payload());
            }
            expected = "round-" + round;
            assertTrue(leaving.save(player, "Steve", payload(expected), 1, true));

            // The next server must be able to claim immediately after the release.
            assertEquals(PlayerStore.Ownership.TAKEN, arriving.acquire(player, "Steve"));
            arriving.release(player);
        }
        assertArrayEqualsUtf8(expected, serverA.load(player).payload());
        assertEquals(500L, serverA.load(player).revision());
    }

    @Test
    @DisplayName("snapshots are pruned to the configured count")
    void snapshotsArePruned() throws Exception {
        UUID player = UUID.randomUUID();
        serverA.acquire(player, "Steve");
        for (int i = 0; i < 12; i++) {
            serverA.addSnapshot(player, payload("snap-" + i), "test");
            Thread.sleep(2); // distinct timestamps for a stable order
        }
        List<PlayerStore.SnapshotInfo> snapshots = serverA.listSnapshots(player);
        assertEquals(5, snapshots.size(), "keep-per-player is 5 in the test settings");
        byte[] newest = serverA.snapshotPayload(player, snapshots.get(0).id());
        assertArrayEqualsUtf8("snap-11", newest);
    }

    @Test
    @DisplayName("maintenance keeps players that are currently claimed")
    void maintenanceSkipsClaimedRows() throws Exception {
        UUID active = UUID.randomUUID();
        UUID forgotten = UUID.randomUUID();

        serverA.acquire(forgotten, "Old");
        serverA.save(forgotten, "Old", payload("old"), 1, true);
        backdateLastSeen(forgotten);

        serverA.acquire(active, "Active");
        backdateLastSeen(active); // old timestamp, but still claimed

        assertEquals(1, serverA.removeInactive(30));
        assertNull(serverA.load(forgotten));
        assertNotNull(serverA.load(active));
    }


    @Test
    void parkedAutosaveKeepsOwnershipUntilTheFinalQuit(@TempDir Path folder) throws Exception {
        UUID player = UUID.randomUUID();
        LocalStore disk = new LocalStore(folder.toFile());
        serverA.acquire(player, "Traveler");
        var auto = serverA.reserveWrite(player, false);
        disk.queuePending(player, "Traveler", 1, auto, payload("in the arena"));
        new PendingRetryTask(Logger.getAnonymousLogger(), serverA, disk).replay();
        assertEquals(0, disk.pendingCount());
        assertEquals(PlayerStore.Ownership.BUSY, serverB.acquire(player, "Traveler"));
        var quit = serverA.reserveWrite(player, true);
        disk.queuePending(player, "Traveler", 1, quit, payload("left the arena"));
        new PendingRetryTask(Logger.getAnonymousLogger(), serverA, disk).replay();
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Traveler"));
        assertArrayEqualsUtf8("left the arena", serverB.load(player).payload());
    }

    @Test
    void laterCapturesAndNewVisitsKeepTheirInventory(@TempDir Path folder) throws Exception {
        UUID player = UUID.randomUUID();
        LocalStore disk = new LocalStore(folder.toFile());
        serverA.acquire(player, "Traveler");
        var first = serverA.reserveWrite(player, false);
        var second = serverA.reserveWrite(player, false);
        disk.queuePending(player, "Traveler", 1, first, payload("first"));
        assertEquals(PlayerStore.SaveResult.APPLIED, serverA.save(player, "Traveler", payload("second"), 1, second));
        assertEquals(PlayerStore.SaveResult.ALREADY_APPLIED, serverA.save(player, "Traveler", payload("second"), 1, second));
        var replay = new PendingRetryTask(Logger.getAnonymousLogger(), serverA, disk);
        replay.replay();
        assertArrayEqualsUtf8("second", serverA.load(player).payload());
        assertEquals(1, serverA.load(player).revision());

        var quit = serverA.reserveWrite(player, true);
        serverA.save(player, "Traveler", payload("quit"), 1, quit);
        disk.queuePending(player, "Traveler", 1, quit, payload("quit"));
        serverB.acquire(player, "Traveler");
        serverB.save(player, "Traveler", payload("other arena"), 1, true);
        serverA.acquire(player, "Traveler");
        replay.replay();
        serverA.release(player, first.lease());
        assertEquals("server-a", serverB.holderOf(player));
        assertArrayEqualsUtf8("other arena", serverA.load(player).payload());
    }

    @Test
    void startupReplaysBeforeReleasingAbandonedSessions(@TempDir Path folder) throws Exception {
        UUID player = UUID.randomUUID();
        LocalStore disk = new LocalStore(folder.toFile());
        serverA.acquire(player, "Traveler");
        var auto = serverA.reserveWrite(player, false);
        disk.queuePending(player, "Traveler", 1, auto, payload("survived restart"));
        PlayerStore restarted = database.storeFor("server-a");
        new PendingRetryTask(Logger.getAnonymousLogger(), restarted, disk).replay();
        restarted.releaseOwnAfterCrash();
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(player, "Traveler"));
        assertArrayEqualsUtf8("survived restart", serverB.load(player).payload());
    }

    @Test
    void legacyQueueIsPreservedForRestore(@TempDir Path folder) throws Exception {
        UUID player = UUID.randomUUID();
        LocalStore disk = new LocalStore(folder.toFile());
        serverA.acquire(player, "Traveler");
        serverA.save(player, "Traveler", payload("current"), 1, false);
        byte[] previous = payload("previous");
        try (var output = new DataOutputStream(Files.newOutputStream(folder.resolve("pending").resolve(player + "-1.pending")))) {
            output.writeInt(0x494E5350);
            output.writeUTF(player.toString());
            output.writeUTF("Traveler");
            output.writeInt(1);
            output.writeInt(previous.length);
            output.write(previous);
        }
        new PendingRetryTask(Logger.getAnonymousLogger(), serverA, disk).replay();
        assertEquals(0, disk.pendingCount());
        assertArrayEqualsUtf8("current", serverA.load(player).payload());
        assertArrayEqualsUtf8("previous", disk.readBackup(disk.listBackups(player).get(0)));
        assertEquals("server-a", serverB.holderOf(player));
    }

    @Test
    void unreadablePendingBlocksOnlyItsOwnerAcrossBackends(@TempDir Path folder) throws Exception {
        UUID affected = UUID.randomUUID(), healthy = UUID.randomUUID();
        LocalStore disk = new LocalStore(folder.toFile());
        serverA.acquire(affected, "Affected");
        serverA.acquire(healthy, "Healthy");
        var ticket = serverA.reserveWrite(healthy, true);
        disk.queuePending(healthy, "Healthy", 1, ticket, payload("last handover"));
        byte[] bad = {7, 8, 9};
        Path broken = folder.resolve("pending").resolve(affected + "-7.pending");
        Files.write(broken, bad);
        new PendingRetryTask(Logger.getAnonymousLogger(), serverA, disk).replay();
        serverA.releaseOwnAfterCrash();
        assertEquals(0, disk.pendingCount());
        org.junit.jupiter.api.Assertions.assertArrayEquals(bad, Files.readAllBytes(broken.resolveSibling(broken.getFileName()+".quarantined")));
        assertEquals(PlayerStore.Ownership.RECOVERY_HOLD, serverB.acquire(affected, "Affected"));
        org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class, () -> serverB.forceAcquire(affected));
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(healthy, "Healthy"));
        assertArrayEqualsUtf8("last handover", serverB.load(healthy).payload());
        assertTrue(serverA.forceRelease(affected));
        assertEquals(PlayerStore.Ownership.TAKEN, serverB.acquire(affected, "Affected"));
    }

    @Test
    void unidentifiablePendingRequiresOperatorAndRemainsIntact(@TempDir Path folder) throws Exception {
        LocalStore disk = new LocalStore(folder.toFile());
        Files.write(folder.resolve("pending/unidentified.pending"), new byte[]{1});
        var recovery = new PendingRetryTask(Logger.getAnonymousLogger(), serverA, disk);
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, recovery::replay);
        assertEquals(1, disk.pendingCount());
    }

    private void backdateLastSeen(UUID player) throws Exception {
        de.empireblocks.invsync.storage.Database database = OwnershipTest.database.databaseFor("cleanup");
        try (var connection = database.connection();
             var statement = connection.prepareStatement(
                     "UPDATE " + database.playersTable() + " SET last_seen = ? WHERE uuid = ?")) {
            statement.setLong(1, System.currentTimeMillis() - 90L * 86_400_000L);
            statement.setString(2, player.toString());
            statement.executeUpdate();
        } finally {
            database.close();
        }
    }

    private static void assertArrayEqualsUtf8(String expected, byte[] actual) {
        assertEquals(expected, new String(actual, StandardCharsets.UTF_8));
    }
}
