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

package de.empireblocks.invsync.config;

import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;

/** Typed view of config.yml. Read on enable and on /invsync reload, never on a hot path. */
public final class Settings {

    public enum OnTimeout { DENY, TAKEOVER }

    public enum OnLoadError { DENY, LOCAL }

    public enum OnDatabaseError { DENY, ALLOW_NO_SYNC }

    public final String serverId;

    public final String dbHost;
    public final int dbPort;
    public final String dbName;
    public final String dbUser;
    public final String dbPassword;
    public final String tablePrefix;
    public final boolean dbSsl;
    public final int poolSize;
    public final long connectionTimeoutMs;

    public final boolean syncInventory;
    public final boolean syncArmor;
    public final boolean syncOffhand;
    public final boolean syncEnderchest;
    public final boolean syncVariableEnderchest;
    public final boolean syncXp;
    public final boolean syncHealth;
    public final boolean syncHunger;
    public final boolean syncPotions;
    public final boolean syncStatus;
    public final boolean syncGamemode;

    public final long ownershipWaitMs;
    public final long ownershipStaleAfterMs;
    public final OnTimeout onTimeout;
    public final boolean seedLocalData;

    public final OnLoadError onLoadError;
    public final OnDatabaseError onDatabaseError;
    public final boolean localBackupBeforeApply;
    public final int pendingRetrySeconds;

    public final boolean autoSaveEnabled;
    public final int autoSaveMinutes;
    public final boolean autoSaveLog;

    public final boolean snapshotsEnabled;
    public final int snapshotsKeep;

    public final boolean maintenanceEnabled;
    public final int maintenanceInactiveDays;

    public final boolean soundOnSync;
    public final boolean debug;

    /** True when the switch is on but the acknowledgement is missing, so it can be reported. */
    public final boolean economyRequested;
    public final boolean economyEnabled;
    public final long economySettleTimeoutMs;
    public final int economySettleIntervalTicks;
    public final boolean economyKickOnFailure;
    public final boolean economyAudit;
    public final java.math.BigDecimal economyTolerance;

    public Settings(ConfigurationSection c) {
        this.serverId = resolveServerId(c.getString("server-id", ""));

        this.dbHost = c.getString("database.host", "127.0.0.1");
        this.dbPort = c.getInt("database.port", 3306);
        this.dbName = c.getString("database.name", "invsync");
        this.dbUser = c.getString("database.user", "root");
        this.dbPassword = c.getString("database.password", "");
        this.tablePrefix = sanitiseIdentifier(c.getString("database.table-prefix", "invsync_"));
        this.dbSsl = c.getBoolean("database.ssl", false);
        this.poolSize = Math.max(2, c.getInt("database.pool-size", 6));
        this.connectionTimeoutMs = Math.max(1000L, c.getLong("database.connection-timeout", 5000L));

        this.syncInventory = c.getBoolean("sync.inventory", true);
        this.syncArmor = c.getBoolean("sync.armor", true);
        this.syncOffhand = c.getBoolean("sync.offhand", true);
        this.syncEnderchest = c.getBoolean("sync.enderchest", true);
        this.syncVariableEnderchest = c.getBoolean("sync.variable-enderchest", false);
        this.syncXp = c.getBoolean("sync.xp", true);
        this.syncHealth = c.getBoolean("sync.health", true);
        this.syncHunger = c.getBoolean("sync.hunger", true);
        this.syncPotions = c.getBoolean("sync.potion-effects", true);
        this.syncStatus = c.getBoolean("sync.status", true);
        this.syncGamemode = c.getBoolean("sync.gamemode", false);

        this.ownershipWaitMs = Math.max(0L, c.getLong("ownership.wait-ms", 3000L));
        long stale = c.getLong("ownership.stale-after-ms", 60000L);
        // A stale timeout below the wait window lets two servers own the same player.
        this.ownershipStaleAfterMs = Math.max(this.ownershipWaitMs * 2L + 1000L, stale);
        this.seedLocalData = c.getBoolean("safety.seed-local-data", true);
        this.onTimeout = enumOf(OnTimeout.class, c.getString("ownership.on-timeout"), OnTimeout.DENY);

        this.onLoadError = enumOf(OnLoadError.class, c.getString("safety.on-load-error"), OnLoadError.DENY);
        this.onDatabaseError = enumOf(OnDatabaseError.class, c.getString("safety.on-database-error"), OnDatabaseError.DENY);
        this.localBackupBeforeApply = c.getBoolean("safety.local-backup-before-apply", true);
        this.pendingRetrySeconds = Math.max(10, c.getInt("safety.pending-retry-seconds", 60));

        this.autoSaveEnabled = c.getBoolean("auto-save.enabled", true);
        this.autoSaveMinutes = Math.max(1, c.getInt("auto-save.interval-minutes", 3));
        this.autoSaveLog = c.getBoolean("auto-save.log", false);

        this.snapshotsEnabled = c.getBoolean("snapshots.enabled", true);
        this.snapshotsKeep = Math.max(0, c.getInt("snapshots.keep-per-player", 10));

        this.maintenanceEnabled = c.getBoolean("maintenance.enabled", false);
        this.maintenanceInactiveDays = Math.max(1, c.getInt("maintenance.inactive-days", 60));

        this.soundOnSync = c.getBoolean("misc.sound-on-sync", true);
        this.debug = c.getBoolean("misc.debug", false);

        this.economyRequested = c.getBoolean("economy.enabled", false);
        boolean acknowledged = c.getBoolean("economy.i-understand-offline-changes-are-lost", false);
        this.economyEnabled = economyRequested && acknowledged;
        this.economySettleTimeoutMs = Math.max(1000L, c.getLong("economy.settle-timeout-ms", 5000L));
        this.economySettleIntervalTicks = Math.max(1, c.getInt("economy.settle-interval-ticks", 10));
        this.economyKickOnFailure = "kick".equalsIgnoreCase(c.getString("economy.on-settle-failure", "keep-local"));
        this.economyAudit = c.getBoolean("economy.audit-log", true);
        this.economyTolerance = new java.math.BigDecimal(c.getString("economy.tolerance", "0.0001"));
    }

    public boolean snapshotsActive() {
        return snapshotsEnabled && snapshotsKeep > 0;
    }

    public String jdbcUrl() {
        return "jdbc:mysql://" + dbHost + ":" + dbPort + "/" + dbName
                + "?useSSL=" + dbSsl
                // MySQL 8 authenticates with caching_sha2_password. On an unencrypted
                // connection the driver has to fetch the server's public key first, and
                // it refuses to do that unless allowed. Only relevant without SSL, where
                // there is no certificate to take the key from.
                + (dbSsl ? "" : "&allowPublicKeyRetrieval=true")
                + "&connectTimeout=" + connectionTimeoutMs + "&socketTimeout=" + Math.max(10000L, connectionTimeoutMs)
                + "&characterEncoding=utf8"
                + "&useUnicode=true"
                + "&rewriteBatchedStatements=true";
    }

    /** Table names are concatenated into SQL, so only allow safe characters. */
    private static String sanitiseIdentifier(String raw) {
        String cleaned = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_]", "");
        return cleaned.isEmpty() ? "invsync_" : cleaned;
    }

    private static String resolveServerId(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            host = "server";
        }
        return host + ":" + Bukkit.getPort();
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String raw, E fallback) {
        if (raw == null) {
            return fallback;
        }
        String normalised = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        for (E constant : type.getEnumConstants()) {
            if (constant.name().equals(normalised)) {
                return constant;
            }
        }
        return fallback;
    }
}
