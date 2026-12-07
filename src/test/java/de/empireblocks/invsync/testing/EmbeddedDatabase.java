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

package de.empireblocks.invsync.testing;

import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;
import de.empireblocks.invsync.config.Settings;
import de.empireblocks.invsync.storage.Database;
import de.empireblocks.invsync.storage.PlayerStore;
import org.bukkit.configuration.MemoryConfiguration;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * A real MariaDB for the test run. The ownership logic depends on MySQL
 * behaviour that a compatibility layer does not reproduce faithfully:
 * INSERT IGNORE, affected row counts and InnoDB row locking.
 */
public final class EmbeddedDatabase implements AutoCloseable {

    private static final String SCHEMA = "invsync_test";

    private final DB server;
    private final int port;
    private final String schema;
    private final String password;
    private Database testConnections;

    public EmbeddedDatabase() throws Exception {
        String externalPort = System.getenv("INVSYNC_LAB_PORT");
        if (externalPort != null) {
            // The lab runner creates a private database and a schema-scoped account on loopback.
            this.port = Integer.parseInt(externalPort);
            this.schema = System.getenv("INVSYNC_LAB_SCHEMA");
            this.password = System.getenv("INVSYNC_LAB_PASSWORD");
            if (schema == null || !schema.matches("invsync_lab_[a-z0-9]{8,16}") || password == null) {
                throw new IllegalStateException("Missing disposable lab database");
            }
            this.server = null;
            return;
        }
        this.schema = SCHEMA;
        this.password = "";
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        builder.setPort(0); // pick a free port
        this.server = DB.newEmbeddedDB(builder.build());
        server.start();
        server.createDB(SCHEMA);
        this.port = builder.getPort();
    }

    /** Settings pointing at this server, with an explicit server id. */
    public Settings settingsFor(String serverId) {
        return settingsFor(serverId, false);
    }

    public Settings settingsFor(String serverId, boolean variableEnderChest) {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("server-id", serverId);
        config.set("sync.variable-enderchest", variableEnderChest);
        config.set("database.host", "127.0.0.1");
        config.set("database.port", port);
        config.set("database.name", schema);
        config.set("database.user", server == null ? schema : "root");
        config.set("database.password", password);
        config.set("database.pool-size", 8);
        config.set("ownership.wait-ms", 200);
        config.set("ownership.stale-after-ms", 2000);
        config.set("snapshots.keep-per-player", 5);
        return new Settings(config);
    }

    /** A store that behaves like an independent server sharing the same database. */
    public PlayerStore storeFor(String serverId) throws SQLException {
        Settings settings = settingsFor(serverId);
        if (testConnections == null) {
            testConnections = new Database(settings);
            testConnections.initialise();
        }
        return new PlayerStore(testConnections, settings);
    }

    public Database databaseFor(String serverId) throws SQLException {
        Settings settings = settingsFor(serverId);
        Database database = new Database(settings);
        database.initialise();
        return database;
    }

    public void truncate() throws SQLException {
        Settings settings = settingsFor("cleanup");
        Database database = new Database(settings);
        try (Connection connection = database.connection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM " + database.playersTable());
            statement.executeUpdate("DELETE FROM " + database.snapshotsTable());
        } finally {
            database.close();
        }
    }

    @Override
    public void close() throws Exception {
        if (testConnections != null) testConnections.close();
        if (server != null) {
            server.stop();
        }
    }
}
