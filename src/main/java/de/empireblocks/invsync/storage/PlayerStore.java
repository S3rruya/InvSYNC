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

import de.empireblocks.invsync.config.Settings;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * All SQL. Ownership is a row level lock held by a server id, taken on login
 * and released once the leaving server has written its data.
 */
public final class PlayerStore {

    public enum Ownership {
        /** Row did not exist: first time this player is seen anywhere. */
        TAKEN_FIRST_JOIN,
        /** Ownership acquired, stored data may exist. */
        TAKEN,
        /** Another server still owns the data. */
        BUSY,
        RECOVERY_HOLD
    }

    public record StoredPlayer(long revision, int dataVersion, byte[] payload) {
        public boolean hasData() {
            return revision > 0 && payload != null && payload.length > 0;
        }
    }

    public record SnapshotInfo(long id, String reason, long createdAt) {
    }

    public record WriteTicket(UUID lease, long sequence, boolean release) {
        public WriteTicket {
            if (lease == null || sequence <= 0) {
                throw new IllegalArgumentException("A write needs a lease and a positive sequence");
            }
        }
    }

    public enum SaveResult { APPLIED, ALREADY_APPLIED, SUPERSEDED }

    private record Claim(UUID lease, AtomicLong sequence) {
        Claim() {
            this(UUID.randomUUID(), new AtomicLong());
        }
    }

    private final ConcurrentHashMap<UUID, Claim> claims = new ConcurrentHashMap<>();
    private final Database database;
    /** Pinned at startup: changing the identity at runtime would orphan every row this server owns. */
    private final String serverId;
    private volatile Settings settings;

    public PlayerStore(Database database, Settings settings) {
        this.database = database;
        this.settings = settings;
        this.serverId = settings.serverId;
    }

    /** Picked up by /invsync reload. The server id and the pool stay as they were on startup. */
    public void updateSettings(Settings settings) {
        this.settings = settings;
    }

    public String serverId() {
        return serverId;
    }

    // ------------------------------------------------------------ ownership

    public Ownership acquire(UUID uuid, String name) throws SQLException {
        Claim claim = new Claim();
        long now = System.currentTimeMillis();
        try (Connection connection = database.connection()) {
            if (claimExisting(connection, uuid, name, now, claim)) return Ownership.TAKEN;
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT IGNORE INTO " + database.playersTable()
                            + " (uuid, name, revision, data_version, holder, held_since, last_seen, lease_id)"
                            + " VALUES (?, ?, 0, 0, ?, ?, ?, ?)")) {
                insert.setString(1, uuid.toString());
                insert.setString(2, name);
                insert.setString(3, serverId);
                insert.setLong(4, now);
                insert.setLong(5, now);
                insert.setString(6, claim.lease().toString());
                if (insert.executeUpdate() == 1) {
                    claims.put(uuid, claim);
                    return Ownership.TAKEN_FIRST_JOIN;
                }
            }

            try (PreparedStatement state = connection.prepareStatement("SELECT recovery_hold FROM " + database.playersTable() + " WHERE uuid=?")) {
                state.setString(1, uuid.toString());
                try (ResultSet row = state.executeQuery()) {
                    return row.next() && row.getBoolean(1) ? Ownership.RECOVERY_HOLD : Ownership.BUSY;
                }
            }
        }
    }

    public Ownership retryAcquire(UUID uuid, String name) throws SQLException {
        try (Connection connection = database.connection()) {
            return claimExisting(connection, uuid, name, System.currentTimeMillis(), new Claim())
                    ? Ownership.TAKEN : Ownership.BUSY;
        }
    }

    private boolean claimExisting(Connection connection, UUID uuid, String name, long now, Claim claim) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + database.playersTable()
                        + " SET holder=?,held_since=?,name=?,lease_id=?,write_seq=0"
                        + " WHERE uuid=? AND recovery_hold=0 AND (holder IS NULL OR held_since<?)")) {
            update.setString(1, serverId);
            update.setLong(2, now);
            update.setString(3, name);
            update.setString(4, claim.lease().toString());
            update.setString(5, uuid.toString());
            update.setLong(6, now - settings.ownershipStaleAfterMs);
            if (update.executeUpdate() != 1) return false;
            claims.put(uuid, claim);
            return true;
        }
    }

    public void holdForRecovery(UUID uuid) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement q = connection.prepareStatement("INSERT INTO " + database.playersTable()
                     + " (uuid,recovery_hold) VALUES (?,1) ON DUPLICATE KEY UPDATE recovery_hold=1")) {
            q.setString(1, uuid.toString());
            q.executeUpdate();
        }
    }

    public UUID currentLease(UUID uuid) {
        Claim claim = claims.get(uuid);
        return claim == null ? null : claim.lease();
    }

    /** Ignores the current holder. Only for /invsync unlock and the takeover fallback. */
    public void forceAcquire(UUID uuid) throws SQLException {
        Claim claim = new Claim();
        long now = System.currentTimeMillis();
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE " + database.playersTable() + " SET holder = ?, held_since = ?, lease_id = ?, write_seq = 0 WHERE uuid = ? AND recovery_hold=0")) {
            statement.setString(1, serverId);
            statement.setLong(2, now);
            statement.setString(3, claim.lease().toString());
            statement.setString(4, uuid.toString());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Player row disappeared during takeover");
            }
            claims.put(uuid, claim);
        }
    }

    public UUID detach(UUID uuid) {
        Claim claim = claims.remove(uuid);
        return claim == null ? null : claim.lease();
    }

    public void release(UUID uuid) throws SQLException {
        release(uuid, detach(uuid));
    }

    public void release(UUID uuid, UUID lease) throws SQLException {
        if (lease == null) {
            return;
        }
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE " + database.playersTable()
                             + " SET holder = NULL, held_since = NULL WHERE uuid = ? AND holder = ? AND lease_id = ?")) {
            statement.setString(1, uuid.toString());
            statement.setString(2, serverId);
            statement.setString(3, lease.toString());
            statement.executeUpdate();
        }
    }

    /** Clears ownership regardless of who holds it. Admin escape hatch for a server that will not come back. */
    public boolean forceRelease(UUID uuid) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE " + database.playersTable()
                             + " SET holder = NULL, held_since = NULL, recovery_hold=0 WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            return statement.executeUpdate() == 1;
        }
    }

    /**
     * Releases everything this server still owns. Run on enable: leftover rows
     * belong to a crashed session and would lock those players out network wide.
     */
    public int releaseOwnAfterCrash() throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE " + database.playersTable()
                             + " SET holder = NULL, held_since = NULL WHERE holder = ?")) {
            statement.setString(1, serverId);
            return statement.executeUpdate();
        }
    }

    /**
     * Keeps the claims of a live server fresh. Without it a claim only moved on login
     * and auto-save, so a player online for longer than stale-after-ms looked abandoned
     * and the next server took the data over while it was still in use.
     */
    public int heartbeat(Collection<UUID> uuids) throws SQLException {
        if (uuids.isEmpty()) {
            return 0;
        }
        List<UUID> all = new ArrayList<>(uuids);
        long now = System.currentTimeMillis();
        int touched = 0;
        try (Connection connection = database.connection()) {
            for (int from = 0; from < all.size(); from += 500) {
                List<UUID> chunk = all.subList(from, Math.min(all.size(), from + 500));
                String marks = String.join(",", Collections.nCopies(chunk.size(), "?"));
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE " + database.playersTable()
                                + " SET held_since = ? WHERE holder = ? AND uuid IN (" + marks + ")")) {
                    statement.setLong(1, now);
                    statement.setString(2, serverId);
                    for (int i = 0; i < chunk.size(); i++) {
                        statement.setString(3 + i, chunk.get(i).toString());
                    }
                    touched += statement.executeUpdate();
                }
            }
        }
        return touched;
    }

    public String holderOf(UUID uuid) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT CASE WHEN recovery_hold=1 THEN 'inventory recovery' ELSE holder END AS holder FROM " + database.playersTable() + " WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString("holder") : null;
            }
        }
    }

    // ----------------------------------------------------------- load, save

    public StoredPlayer load(UUID uuid) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT revision, data_version, payload FROM " + database.playersTable() + " WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new StoredPlayer(
                        result.getLong("revision"),
                        result.getInt("data_version"),
                        result.getBytes("payload"));
            }
        }
    }

    /**
     * Writes the payload, but only while this server still owns the row.
     *
     * @return false if ownership was lost. Do not retry: another server holds newer data.
     */
    public boolean save(UUID uuid, String name, byte[] payload, int dataVersion, boolean release) throws SQLException {
        WriteTicket ticket = reserveWrite(uuid, release);
        return ticket != null && save(uuid, name, payload, dataVersion, ticket) == SaveResult.APPLIED;
    }

    /** Reserve on the owning entity thread, before compression or JDBC can reorder captures. */
    public WriteTicket reserveWrite(UUID uuid, boolean release) {
        Claim claim = release ? claims.remove(uuid) : claims.get(uuid);
        return claim == null ? null : new WriteTicket(claim.lease(), claim.sequence().incrementAndGet(), release);
    }

    public SaveResult save(UUID uuid, String name, byte[] payload, int dataVersion, WriteTicket ticket)
            throws SQLException {
        de.empireblocks.invsync.data.PlayerSnapshot nativeChest = null;
        if (settings.syncVariableEnderchest) {
            try {
                nativeChest = de.empireblocks.invsync.data.Codec.decodeSnapshot(payload);
            } catch (de.empireblocks.invsync.data.CodecException e) {
                throw new SQLException("Cannot read the virtual ender chest in the pending save", e);
            }
        }
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE " + database.playersTable()
                             + " SET name = ?, payload = ?, data_version = ?, revision = revision + 1,"
                             + "     last_seen = ?, holder = ?, held_since = ?, write_seq = ?"
                             + " WHERE uuid = ? AND holder = ? AND lease_id = ? AND write_seq < ?")) {
            long now = System.currentTimeMillis();
            statement.setString(1, name);
            statement.setBytes(2, payload);
            statement.setInt(3, dataVersion);
            statement.setLong(4, now);
            if (ticket.release()) {
                statement.setNull(5, java.sql.Types.VARCHAR);
                statement.setNull(6, java.sql.Types.BIGINT);
            } else {
                statement.setString(5, serverId);
                statement.setLong(6, now);
            }
            statement.setLong(7, ticket.sequence());
            statement.setString(8, uuid.toString());
            statement.setString(9, serverId);
            statement.setString(10, ticket.lease().toString());
            statement.setLong(11, ticket.sequence());
            if (nativeChest != null && nativeChest.variableEnderchest != null) {
                connection.setAutoCommit(false);
                try {
                    if (statement.executeUpdate() == 1) {
                        try (PreparedStatement mirror = connection.prepareStatement(
                                "INSERT INTO enderchests (UUID, `ROWS`, CONTENTS) VALUES (?,?,?) "
                                        + "ON DUPLICATE KEY UPDATE `ROWS`=VALUES(`ROWS`), CONTENTS=VALUES(CONTENTS)")) {
                            mirror.setString(1, uuid.toString());
                            mirror.setInt(2, nativeChest.variableEnderRows);
                            mirror.setString(3, new String(nativeChest.variableEnderchest, java.nio.charset.StandardCharsets.UTF_8));
                            mirror.executeUpdate();
                        }
                        connection.commit();
                        return SaveResult.APPLIED;
                    }
                    connection.rollback();
                } catch (SQLException e) {
                    connection.rollback();
                    throw e;
                } finally {
                    connection.setAutoCommit(true);
                }
            } else if (statement.executeUpdate() == 1) {
                return SaveResult.APPLIED;
            }
            // A committed update can lose its acknowledgement before the file was removed.
            try (PreparedStatement check = connection.prepareStatement("SELECT write_seq FROM "
                    + database.playersTable() + " WHERE uuid = ? AND lease_id = ?")) {
                check.setString(1, uuid.toString());
                check.setString(2, ticket.lease().toString());
                try (ResultSet row = check.executeQuery()) {
                    return row.next() && row.getLong(1) == ticket.sequence()
                            ? SaveResult.ALREADY_APPLIED : SaveResult.SUPERSEDED;
                }
            }
        }
    }

    // ------------------------------------------------------------ snapshots

    public void addSnapshot(UUID uuid, byte[] payload, String reason) throws SQLException {
        if (!settings.snapshotsActive()) {
            return;
        }
        try (Connection connection = database.connection()) {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO " + database.snapshotsTable()
                            + " (uuid, reason, payload, created_at) VALUES (?, ?, ?, ?)")) {
                insert.setString(1, uuid.toString());
                insert.setString(2, reason);
                insert.setBytes(3, payload);
                insert.setLong(4, System.currentTimeMillis());
                insert.executeUpdate();
            }
            try (PreparedStatement prune = connection.prepareStatement(
                    "DELETE FROM " + database.snapshotsTable() + " WHERE uuid = ? AND id NOT IN"
                            + " (SELECT id FROM (SELECT id FROM " + database.snapshotsTable()
                            + " WHERE uuid = ? ORDER BY created_at DESC LIMIT ?) keep)")) {
                prune.setString(1, uuid.toString());
                prune.setString(2, uuid.toString());
                prune.setInt(3, settings.snapshotsKeep);
                prune.executeUpdate();
            }
        }
    }

    public List<SnapshotInfo> listSnapshots(UUID uuid) throws SQLException {
        List<SnapshotInfo> snapshots = new ArrayList<>();
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id, reason, created_at FROM " + database.snapshotsTable()
                             + " WHERE uuid = ? ORDER BY created_at DESC")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    snapshots.add(new SnapshotInfo(
                            result.getLong("id"),
                            result.getString("reason"),
                            result.getLong("created_at")));
                }
            }
        }
        return snapshots;
    }

    public byte[] snapshotPayload(UUID uuid, long id) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT payload FROM " + database.snapshotsTable() + " WHERE id = ? AND uuid = ?")) {
            statement.setLong(1, id);
            statement.setString(2, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getBytes("payload") : null;
            }
        }
    }

    // ---------------------------------------------------------- maintenance

    /** Removes players not seen for the configured period. Owned rows are skipped. */
    public int removeInactive(int days) throws SQLException {
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        try (Connection connection = database.connection()) {
            try (PreparedStatement snapshots = connection.prepareStatement(
                    "DELETE s FROM " + database.snapshotsTable() + " s"
                            + " JOIN " + database.playersTable() + " p ON p.uuid = s.uuid"
                            + " WHERE p.recovery_hold=0 AND p.holder IS NULL AND p.last_seen > 0 AND p.last_seen < ?")) {
                snapshots.setLong(1, cutoff);
                snapshots.executeUpdate();
            }
            try (PreparedStatement players = connection.prepareStatement(
                    "DELETE FROM " + database.playersTable()
                            + " WHERE recovery_hold=0 AND holder IS NULL AND last_seen > 0 AND last_seen < ?")) {
                players.setLong(1, cutoff);
                return players.executeUpdate();
            }
        }
    }

    /** Name lookup for admin commands, so offline players can be addressed. */
    public UUID findUuid(String name) throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT uuid FROM " + database.playersTable() + " WHERE name = ? ORDER BY last_seen DESC LIMIT 1")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                try {
                    return UUID.fromString(result.getString("uuid"));
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
    }

    public void logEconomy(UUID uuid, java.math.BigDecimal before, java.math.BigDecimal after, String note)
            throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO " + database.economyLogTable()
                             + " (uuid, server, before_value, after_value, note, created_at) VALUES (?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, uuid.toString());
            statement.setString(2, serverId);
            statement.setBigDecimal(3, before);
            statement.setBigDecimal(4, after);
            statement.setString(5, note.length() > 128 ? note.substring(0, 128) : note);
            statement.setLong(6, System.currentTimeMillis());
            statement.executeUpdate();
        }
    }

    public int countPlayers() throws SQLException {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM " + database.playersTable());
             ResultSet result = statement.executeQuery()) {
            return result.next() ? result.getInt(1) : 0;
        }
    }
}
