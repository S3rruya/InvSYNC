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

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.empireblocks.invsync.config.Settings;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Connection pool and schema. A pool rather than one shared {@link Connection},
 * because saves and loads run on async threads and JDBC connections are not
 * safe to share.
 */
public final class Database {

    private final Settings settings;
    private final HikariDataSource source;

    public Database(Settings settings) {
        this.settings = settings;

        HikariConfig config = new HikariConfig();
        config.setPoolName("InvSYNC-pool");
        config.setJdbcUrl(settings.jdbcUrl());
        config.setUsername(settings.dbUser);
        config.setPassword(settings.dbPassword);
        config.setDriverClassName(resolveDriver());
        config.setMaximumPoolSize(settings.poolSize);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(settings.connectionTimeoutMs);
        config.setMaxLifetime(600_000L);
        // Must stay clearly below maxLifetime, or Hikari disables idle reaping and says so on every start.
        config.setIdleTimeout(180_000L);
        config.setLeakDetectionThreshold(30_000L);
        config.setInitializationFailTimeout(-1); // fail on first use, not on enable
        this.source = new HikariDataSource(config);
    }

    /**
     * The relocated name only exists in the shaded jar, the plain one only in an
     * unshaded classpath such as the test run.
     */
    private static String resolveDriver() {
        String[] candidates = {
                "de.empireblocks.invsync.libs.mysql.cj.jdbc.Driver",
                "com.mysql.cj.jdbc.Driver"
        };
        for (String candidate : candidates) {
            try {
                Class.forName(candidate);
                return candidate;
            } catch (ClassNotFoundException ignored) {
                // try the next one
            }
        }
        throw new IllegalStateException("No MySQL driver on the classpath");
    }

    public Connection connection() throws SQLException {
        return source.getConnection();
    }

    public String playersTable() {
        return settings.tablePrefix + "players";
    }

    public String snapshotsTable() {
        return settings.tablePrefix + "snapshots";
    }

    public String economyLogTable() {
        return settings.tablePrefix + "economy_log";
    }

    /** Verifies the connection and creates the tables. Throws if the database is unusable. */
    public void initialise() throws SQLException {
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS %s (
                      uuid          CHAR(36)     NOT NULL PRIMARY KEY,
                      name          VARCHAR(16)  NULL,
                      revision      BIGINT       NOT NULL DEFAULT 0,
                      data_version  INT          NOT NULL DEFAULT 0,
                      holder        VARCHAR(64)  NULL,
                      held_since    BIGINT       NULL,
                      payload       MEDIUMBLOB   NULL,
                      last_seen     BIGINT       NOT NULL DEFAULT 0,
                      INDEX idx_holder (holder),
                      INDEX idx_last_seen (last_seen)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """.formatted(playersTable()));

            ensureColumn(connection, "recovery_hold", "TINYINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "lease_id", "CHAR(36) NULL");
            ensureColumn(connection, "write_seq", "BIGINT NOT NULL DEFAULT 0");

            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS %s (
                      id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      uuid        CHAR(36)     NOT NULL,
                      reason      VARCHAR(32)  NOT NULL,
                      payload     MEDIUMBLOB   NOT NULL,
                      created_at  BIGINT       NOT NULL,
                      INDEX idx_uuid_created (uuid, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """.formatted(snapshotsTable()));

            // Money bugs are only arguable with a paper trail.
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS %s (
                      id           BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      uuid         CHAR(36)      NOT NULL,
                      server       VARCHAR(64)   NOT NULL,
                      before_value DECIMAL(20,4) NULL,
                      after_value  DECIMAL(20,4) NULL,
                      note         VARCHAR(128)  NOT NULL,
                      created_at   BIGINT        NOT NULL,
                      INDEX idx_uuid_created (uuid, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """.formatted(economyLogTable()));
        }
    }

    private void ensureColumn(Connection connection, String column, String definition) throws SQLException {
        try (var columns = connection.getMetaData().getColumns(connection.getCatalog(), null, playersTable(), column)) {
            while (columns.next()) {
                if (playersTable().equalsIgnoreCase(columns.getString("TABLE_NAME"))
                        && column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                    return;
                }
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE " + playersTable() + " ADD COLUMN " + column + " " + definition);
        } catch (SQLException error) {
            // Two backends can migrate the shared database at the same time.
            if (error.getErrorCode() != 1060) {
                throw error;
            }
        }
    }

    public void close() {
        if (!source.isClosed()) {
            source.close();
        }
    }
}
