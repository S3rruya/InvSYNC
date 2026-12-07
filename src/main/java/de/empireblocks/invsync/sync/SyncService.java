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

package de.empireblocks.invsync.sync;

import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.config.Settings;
import de.empireblocks.invsync.data.Codec;
import de.empireblocks.invsync.data.CodecException;
import de.empireblocks.invsync.data.PlayerSnapshot;
import de.empireblocks.invsync.economy.EconomyService;
import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;
import org.bukkit.Sound;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Claims, loads and writes player data.
 * <p>
 * Loading happens in AsyncPlayerPreLogin. A player who cannot be served is
 * refused there instead of entering the world with the wrong inventory.
 */
public final class SyncService {

    public enum LoginStatus {
        /** Stored data was read and decoded, ready to apply. */
        READY,
        /** No stored data yet, the local inventory becomes the first revision. */
        FIRST_JOIN,
        /** Another server still owns the data. */
        BUSY,
        /** Stored data is unreadable, configured to refuse the login. */
        LOAD_ERROR_DENY,
        /** Stored data is unreadable, configured to let the player in unsynchronised. */
        LOAD_ERROR_LOCAL,
        /** Stored data comes from a newer Minecraft version than this server runs. */
        NEWER_DATA,
        /** Database unreachable, configured to refuse the login. */
        DATABASE_ERROR_DENY,
        /** Database unreachable, configured to let the player in unsynchronised. */
        DATABASE_ERROR_LOCAL,
        INITIAL_DATA_REQUIRED
    }

    public record LoginOutcome(LoginStatus status, PlayerSnapshot snapshot, String name, long createdAt) {
    }

    /** A login that never turned into a join is abandoned after this long. */
    private static final long LOGIN_HANDOVER_TIMEOUT_MS = 30_000L;

    private final InvSync plugin;
    private final PlayerStore store;
    private final LocalStore localStore;
    private final EconomyService economy;
    private final VariableEnderChestsBridge variableChests;
    private final SessionWrites writers = new SessionWrites(2, 512);
    private volatile long parkAfterNanos;

    private final Map<UUID, LoginOutcome> pendingLogins = new ConcurrentHashMap<>();
    private final Set<UUID> owned = ConcurrentHashMap.newKeySet();
    private final Set<UUID> unsynchronised = ConcurrentHashMap.newKeySet();

    public SyncService(InvSync plugin, PlayerStore store, LocalStore localStore, EconomyService economy) {
        this.plugin = plugin;
        this.store = store;
        this.localStore = localStore;
        this.economy = economy;
        this.variableChests = plugin.settings().syncVariableEnderchest ? new VariableEnderChestsBridge() : null;
    }

    private Settings settings() {
        return plugin.settings();
    }

    // ------------------------------------------------------------ pre login

    /** Claims and reads the data. Runs on the login thread, so blocking is fine. */
    public LoginOutcome prepareLogin(UUID uuid, String name) {
        Settings settings = settings();
        PlayerStore.Ownership ownership;
        try {
            ownership = waitForOwnership(uuid, name, settings);
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Database error while claiming data for " + name, e);
            return outcome(uuid, settings.onDatabaseError == Settings.OnDatabaseError.DENY
                    ? LoginStatus.DATABASE_ERROR_DENY
                    : LoginStatus.DATABASE_ERROR_LOCAL, null, name);
        }

        if (ownership == PlayerStore.Ownership.RECOVERY_HOLD) return outcome(uuid, LoginStatus.LOAD_ERROR_DENY, null, name);
        if (ownership == PlayerStore.Ownership.BUSY) {
            if (settings.onTimeout != Settings.OnTimeout.TAKEOVER) {
                return outcome(uuid, LoginStatus.BUSY, null, name);
            }
            plugin.getLogger().warning("Taking over data of " + name
                    + " while another server still holds it (ownership.on-timeout: takeover)");
            try {
                store.forceAcquire(uuid);
            } catch (SQLException e) {
                plugin.getLogger().log(Level.SEVERE, "Database error while taking over data for " + name, e);
                return outcome(uuid, LoginStatus.DATABASE_ERROR_DENY, null, name);
            }
        }

        if (variableChests != null) {
            try {
                variableChests.preload(uuid, name);
            } catch (CodecException e) {
                plugin.getLogger().log(Level.SEVERE, "Could not read the virtual ender chest of " + name, e);
                releaseQuietly(uuid);
                return outcome(uuid, LoginStatus.LOAD_ERROR_DENY, null, name);
            }
        }
        if (ownership == PlayerStore.Ownership.TAKEN_FIRST_JOIN) {
            return firstJoin(uuid, name);
        }

        PlayerStore.StoredPlayer stored;
        try {
            stored = store.load(uuid);
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Database error while reading data for " + name, e);
            releaseQuietly(uuid);
            return outcome(uuid, settings.onDatabaseError == Settings.OnDatabaseError.DENY
                    ? LoginStatus.DATABASE_ERROR_DENY
                    : LoginStatus.DATABASE_ERROR_LOCAL, null, name);
        }

        if (stored == null || !stored.hasData()) {
            return firstJoin(uuid, name);
        }

        int serverDataVersion = PlayerSnapshot.currentDataVersion();
        if (serverDataVersion > 0 && stored.dataVersion() > serverDataVersion) {
            // Item data can be upgraded, never downgraded. Applying it would destroy items.
            plugin.getLogger().severe("Data of " + name + " was written by data version " + stored.dataVersion()
                    + ", this server runs " + serverDataVersion + ". Refusing to touch it.");
            releaseQuietly(uuid);
            return outcome(uuid, LoginStatus.NEWER_DATA, null, name);
        }

        try {
            PlayerSnapshot snapshot = Codec.decodeSnapshot(stored.payload());
            snapshot.decode();
            owned.add(uuid);
            return outcome(uuid, LoginStatus.READY, snapshot, name);
        } catch (CodecException e) {
            plugin.getLogger().log(Level.SEVERE, "Stored data of " + name + " could not be decoded", e);
            keepForensicCopy(uuid, stored.payload(), "unreadable");
            if (settings.onLoadError == Settings.OnLoadError.DENY) {
                releaseQuietly(uuid);
                return outcome(uuid, LoginStatus.LOAD_ERROR_DENY, null, name);
            }
            // Let them in, but never write over the data we failed to read.
            releaseQuietly(uuid);
            return outcome(uuid, LoginStatus.LOAD_ERROR_LOCAL, null, name);
        }
    }

    private LoginOutcome firstJoin(UUID uuid, String name) {
        if (!settings().seedLocalData) {
            releaseQuietly(uuid);
            return outcome(uuid, LoginStatus.INITIAL_DATA_REQUIRED, null, name);
        }
        owned.add(uuid);
        return outcome(uuid, LoginStatus.FIRST_JOIN, null, name);
    }

    private PlayerStore.Ownership waitForOwnership(UUID uuid, String name, Settings settings) throws SQLException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.ownershipWaitMs);
        long delay = 40;
        PlayerStore.Ownership ownership = store.acquire(uuid, name);
        while (ownership == PlayerStore.Ownership.BUSY) {
            long left = deadline - System.nanoTime();
            if (left <= 0) break;
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(left, TimeUnit.MILLISECONDS.toNanos(delay)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            ownership = store.retryAcquire(uuid, name);
            delay = Math.min(400, delay * 2);
        }
        return ownership;
    }

    /** Keeps the outcome until {@link #handleJoin(Player)} picks it up. */
    private LoginOutcome outcome(UUID uuid, LoginStatus status, PlayerSnapshot snapshot, String name) {
        if ((status == LoginStatus.READY || status == LoginStatus.FIRST_JOIN)
                && !writers.reserve(uuid, store.currentLease(uuid))) {
            owned.remove(uuid);
            if (variableChests != null) variableChests.discardPending(uuid);
            releaseQuietly(uuid);
            return new LoginOutcome(LoginStatus.BUSY, null, name, System.currentTimeMillis());
        }
        LoginOutcome outcome = new LoginOutcome(status, snapshot, name, System.currentTimeMillis());
        switch (status) {
            case READY, FIRST_JOIN, LOAD_ERROR_LOCAL, DATABASE_ERROR_LOCAL -> pendingLogins.put(uuid, outcome);
            default -> { /* A refused attempt has no claim on another connection's handover. */ }
        }
        return outcome;
    }

    // ----------------------------------------------------------------- join

    public void handleJoin(Player player) {
        UUID uuid = player.getUniqueId();
        LoginOutcome outcome = pendingLogins.remove(uuid);

        if (variableChests != null && outcome != null) {
            try {
                variableChests.attach(player);
            } catch (CodecException e) {
                plugin.getLogger().log(Level.SEVERE, "Could not attach the virtual ender chest of " + player.getName(), e);
                markUnsynchronised(uuid);
                plugin.scheduler().runAtEntity(player, () -> player.kick(plugin.messages().plain("kick-load-error")));
                return;
            }
        }
        if (variableChests == null && (!player.hasPermission("invsync.sync") || player.hasPermission("invsync.bypass"))) {
            markUnsynchronised(uuid);
            releaseAsync(uuid);
            debug(player.getName() + " is excluded from synchronisation");
            return;
        }

        if (outcome == null) {
            // Plugin was enabled while the player was connected. Leave the session alone.
            markUnsynchronised(uuid);
            plugin.getLogger().warning("No login data for " + player.getName()
                    + ", their session will not be synchronised. A reconnect fixes this.");
            return;
        }

        switch (outcome.status()) {
            case FIRST_JOIN -> {
                debug(player.getName() + " has no stored data yet, keeping the local inventory");
                captureAndSave(player, false, "first-join");
            }
            case READY -> applyStoredData(player, outcome.snapshot());
            case LOAD_ERROR_LOCAL -> {
                markUnsynchronised(uuid);
                plugin.messages().send(player, "load-error");
            }
            case DATABASE_ERROR_LOCAL -> markUnsynchronised(uuid);
            default -> markUnsynchronised(uuid);
        }
    }

    private void applyStoredData(Player player, PlayerSnapshot snapshot) {
        UUID uuid = player.getUniqueId();
        if (settings().localBackupBeforeApply) {
            writeLocalBackup(player, "before-apply");
        }
        try {
            snapshot.apply(player, settings());
            economy.scheduleSettle(player, snapshot);
            if (settings().soundOnSync) {
                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.6f);
            }
            plugin.messages().send(player, "sync-complete");
            debug("Applied revision of " + player.getName() + " from "
                    + (System.currentTimeMillis() - snapshot.capturedAt) + "ms ago");
        } catch (CodecException e) {
            // Half applied state. Marked unsynchronised first so it is never written back.
            plugin.getLogger().log(Level.SEVERE, "Could not apply data of " + player.getName(), e);
            markUnsynchronised(uuid);
            releaseAsync(uuid);
            // Kicking from inside the join event is not reliable.
            plugin.scheduler().runAtEntity(player, () -> {
                if (player.isOnline()) {
                    player.kick(plugin.messages().plain("kick-load-error"));
                }
            });
        }
    }

    // ----------------------------------------------------------------- quit

    public void handleQuit(Player player) {
        UUID uuid = player.getUniqueId();
        pendingLogins.remove(uuid);

        if (unsynchronised.remove(uuid)) {
            economy.forget(uuid);
            releaseAsync(uuid);
            return;
        }
        if (!owned.remove(uuid)) {
            return;
        }
        try {
            captureAndSave(player, true, "quit");
        } finally {
            if (variableChests != null) variableChests.detach(player);
        }
    }

    private PlayerSnapshot capture(Player player) throws CodecException {
        PlayerSnapshot snapshot = PlayerSnapshot.capture(player, settings());
        if (variableChests != null) variableChests.capture(player, snapshot);
        return snapshot;
    }

    /** Reads on the main thread, writes on a worker thread. */
    public void captureAndSave(Player player, boolean release, String reason) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        PlayerSnapshot snapshot;
        try {
            snapshot = capture(player);
            economy.decorate(snapshot, player);
        } catch (CodecException e) {
            // Holding ownership here would lock the player out of the network.
            plugin.getLogger().log(Level.SEVERE, "Could not read the inventory of " + name
                    + ", their previous data stays in place", e);
            if (release) {
                owned.remove(uuid);
                releaseAsync(uuid);
            }
            return;
        }
        if (release) {
            owned.remove(uuid);
        }
        var ticket = store.reserveWrite(uuid, release);
        if (ticket != null) {
            writers.submit(ticket.lease(), ticket.sequence(), ticket.release(),
                    () -> writeNow(uuid, name, snapshot, ticket, reason));
        }
    }

    /** Blocking write. Used by the async path and by the shutdown path. */
    private void writeNow(UUID uuid, String name, PlayerSnapshot snapshot, PlayerStore.WriteTicket ticket, String reason) {
        byte[] payload;
        try {
            payload = Codec.encodeSnapshot(snapshot);
        } catch (CodecException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not encode data of " + name, e);
            return;
        }
        try {
            if (parkAfterNanos != 0 && System.nanoTime() - parkAfterNanos >= 0) {
                park(uuid, name, snapshot.dataVersion, ticket, payload);
                return;
            }
            PlayerStore.SaveResult result = store.save(uuid, name, payload, snapshot.dataVersion, ticket);
            if (result == PlayerStore.SaveResult.ALREADY_APPLIED) {
                return;
            }
            if (result == PlayerStore.SaveResult.SUPERSEDED) {
                // Another server owns the row and its data is newer than ours.
                plugin.getLogger().severe("Ownership of " + name
                        + " was lost before the save completed, skipping to avoid overwriting newer data."
                        + " The session was kept under plugins/InvSYNC/backups/, see /invsync backups " + name);
                keepForensicCopy(uuid, payload, "refused");
                return;
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not save " + name + ", parking the write on disk", e);
            park(uuid, name, snapshot.dataVersion, ticket, payload);
            return;
        }
        try {
            store.addSnapshot(uuid, payload, reason);
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Inventory committed, but could not retain a history copy for " + name, e);
        }
        debug("Saved " + name + " (" + reason + ", " + payload.length + " bytes)");
    }

    private void park(UUID uuid, String name, int dataVersion, PlayerStore.WriteTicket ticket, byte[] payload) {
        try {
            localStore.queuePending(uuid, name, dataVersion, ticket, payload);
        } catch (IOException io) {
            plugin.getLogger().log(Level.SEVERE, "Could not park the write for " + name, io);
        }
    }

    /** Synchronous save of every owned session. A scheduled task would not run during onDisable. */
    public void saveAllOnShutdown() {
        parkAfterNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        int saved = 0;
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            if (!owned.remove(uuid)) {
                continue;
            }
            if (plugin.scheduler().isFolia() && !org.bukkit.Bukkit.isOwnedByCurrentRegion(player)) {
                plugin.getLogger().warning("Session " + uuid + " is still live during disable. Retaining its last committed inventory.");
                continue;
            }
            try {
                PlayerSnapshot snapshot = capture(player);
                economy.decorate(snapshot, player);
                var ticket = store.reserveWrite(uuid, true);
                if (ticket != null) {
                    String name = player.getName();
                    writers.submit(ticket.lease(), ticket.sequence(), true, () -> writeNow(uuid, name, snapshot, ticket, "shutdown"));
                    saved++;
                }
            } catch (CodecException e) {
                plugin.getLogger().log(Level.SEVERE, "Could not read the inventory of " + player.getName()
                        + " during shutdown, their previous data stays in place", e);
                releaseQuietly(uuid);
            }
        }
        writers.close();
        if (saved > 0) {
            plugin.getLogger().info("Saved " + saved + " player(s) on shutdown.");
        }
    }

    // --------------------------------------------------------------- shared

    public void markUnsynchronised(UUID uuid) {
        unsynchronised.add(uuid);
        owned.remove(uuid);
    }

    public boolean isSynchronised(UUID uuid) {
        return owned.contains(uuid);
    }

    public Collection<UUID> ownedPlayers() {
        return Set.copyOf(owned);
    }

    public int pendingLoginCount() {
        return pendingLogins.size();
    }

    /** Everyone this server holds a claim for right now: sessions in the world and logins in flight. */
    public Set<UUID> heldPlayers() {
        Set<UUID> held = writers.owners();
        held.addAll(owned);
        held.addAll(pendingLogins.keySet());
        return held;
    }

    /**
     * The connection closed before the player reached the world, for example a
     * different plugin refused them during configuration. Their claim is released
     * at once instead of locking them out of the network until the login expires.
     */
    public void abandonLogin(UUID uuid) {
        if (variableChests != null) variableChests.discardPending(uuid);
        LoginOutcome outcome = pendingLogins.remove(uuid);
        if (outcome == null) {
            return;
        }
        debug("Login of " + outcome.name() + " ended before the join, releasing their data");
        owned.remove(uuid);
        releaseAsync(uuid);
    }

    /** Releases logins that never turned into a join. */
    public void expireStaleLogins() {
        long cutoff = System.currentTimeMillis() - LOGIN_HANDOVER_TIMEOUT_MS;
        pendingLogins.entrySet().removeIf(entry -> {
            if (entry.getValue().createdAt() > cutoff) {
                return false;
            }
            plugin.getLogger().warning("Login of " + entry.getValue().name()
                    + " never completed, releasing their data");
            owned.remove(entry.getKey());
            releaseAsync(entry.getKey());
            return true;
        });
    }

    public void releaseAsync(UUID uuid) {
        UUID lease = store.detach(uuid);
        if (lease != null) {
            writers.abandon(lease);
            plugin.scheduler().runAsync(() -> releaseQuietly(uuid, lease));
        }
    }

    public void releaseQuietly(UUID uuid) {
        UUID lease = store.detach(uuid);
        if (lease != null) writers.abandon(lease);
        releaseQuietly(uuid, lease);
    }

    private void releaseQuietly(UUID uuid, UUID lease) {
        try {
            store.release(uuid, lease);
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Could not release ownership of " + uuid, e);
        }
    }

    private void writeLocalBackup(Player player, String reason) {
        try {
            byte[] payload = Codec.encodeSnapshot(capture(player));
            UUID uuid = player.getUniqueId();
            plugin.scheduler().runAsync(() -> {
                try {
                    localStore.writeBackup(uuid, payload, reason);
                } catch (IOException e) {
                    plugin.getLogger().log(Level.WARNING, "Could not write a local backup", e);
                }
            });
        } catch (CodecException e) {
            plugin.getLogger().log(Level.WARNING, "Could not build a local backup for " + player.getName(), e);
        }
    }

    private void keepForensicCopy(UUID uuid, byte[] payload, String reason) {
        if (payload == null) {
            return;
        }
        try {
            localStore.writeBackup(uuid, payload, reason);
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Could not keep a local copy of the data of " + uuid, e);
        }
    }

    private void debug(String message) {
        if (settings().debug) {
            plugin.getLogger().info("[debug] " + message);
        }
    }
}
