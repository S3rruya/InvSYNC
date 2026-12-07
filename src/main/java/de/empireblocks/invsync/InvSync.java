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

package de.empireblocks.invsync;

import de.empireblocks.invsync.util.SchedulerAdapter;
import de.empireblocks.invsync.command.InvSyncCommand;
import de.empireblocks.invsync.config.Settings;
import de.empireblocks.invsync.economy.EconomyService;
import de.empireblocks.invsync.listener.ConfigurationListener;
import de.empireblocks.invsync.listener.ConnectionListener;
import de.empireblocks.invsync.metrics.BStatsSetup;
import de.empireblocks.invsync.storage.Database;
import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;
import de.empireblocks.invsync.sync.SyncService;
import de.empireblocks.invsync.task.AutoSaveTask;
import de.empireblocks.invsync.task.HeartbeatTask;
import de.empireblocks.invsync.task.MaintenanceTask;
import de.empireblocks.invsync.task.PendingRetryTask;
import de.empireblocks.invsync.util.Messages;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.sql.SQLException;
import java.util.logging.Level;

public final class InvSync extends JavaPlugin {

    // https://bstats.org/plugin/bukkit/Inv-Sync/33584
    private static final int BSTATS_ID = 33584;

    private volatile Settings settings;
    private volatile Messages messages;

    private LocalStore localStore;
    private Database database;
    private PlayerStore store;
    private EconomyService economy;
    private SyncService sync;
    private SchedulerAdapter scheduler;
    private PendingRetryTask recovery;
    private volatile boolean ready;

    @Override
    public void onEnable() {
        this.scheduler = new SchedulerAdapter(this);
        saveDefaultConfig();
        this.settings = new Settings(getConfig());
        this.messages = new Messages(getConfig().getConfigurationSection("messages"));

        // Keep logins closed if storage or recovery fails during startup.
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST)
            public void checkStorage(org.bukkit.event.player.AsyncPlayerPreLoginEvent event) {
                if (!ready) {
                    event.disallow(org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                            messages.plain("kick-database"));
                }
            }
        }, this);

        try {
            this.localStore = new LocalStore(getDataFolder());
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Could not create the plugin folder", e);
            return;
        }

        this.database = new Database(settings);
        try {
            database.initialise();
        } catch (SQLException e) {
            reportDatabaseFailure(e);
            database.close();
            return;
        }

        this.store = new PlayerStore(database, settings);
        this.economy = EconomyService.create(this, store);
        this.sync = new SyncService(this, store, localStore, economy);

        this.recovery = new PendingRetryTask(getLogger(), store, localStore);
        try {
            recovery.replay();
            int released = store.releaseOwnAfterCrash();
            if (released > 0) {
                getLogger().info("Recovered " + released + " previous session claim(s).");
            }
        } catch (IOException | SQLException e) {
            getLogger().log(Level.SEVERE, "Inventory recovery did not finish. Logins remain closed.", e);
            return;
        }

        boolean configurationPhase = ConfigurationListener.available();
        getServer().getPluginManager().registerEvents(
                new ConnectionListener(this, sync, economy, !configurationPhase), this);
        if (configurationPhase) {
            getServer().getPluginManager().registerEvents(new ConfigurationListener(this, sync), this);
        } else {
            getLogger().warning("This server has no configuration phase event (Paper 1.21.7+), so data is claimed "
                    + "in pre-login. Behind a proxy that is before the previous server could save, and server "
                    + "switches will be refused until it times out. Update Paper to use InvSYNC behind a proxy.");
        }
        PluginCommand command = getCommand("invsync");
        if (command != null) {
            InvSyncCommand executor = new InvSyncCommand(this, sync, store, localStore);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        scheduleTasks();

        // bStats submits through the Bukkit scheduler, which Folia does not have.
        if (!scheduler.isFolia()) {
            BStatsSetup.setup(this, BSTATS_ID, settings, localStore, economy);
        }

        ready = true;
        getLogger().info("InvSYNC ready. Server id: " + store.serverId());
    }

    @Override
    public void onDisable() {
        if (sync != null) {
            // Blocking: an async write would be cut off before it reaches the database.
            sync.saveAllOnShutdown();
        }
        if (scheduler != null) {
            scheduler.cancelAll();
        }
        if (database != null) {
            database.close();
        }
    }

    /**
     * Names the actual cause instead of printing a stack trace nobody reads.
     * The full trace is available with misc.debug.
     */
    private void reportDatabaseFailure(SQLException e) {
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        String reason = root.getMessage() == null ? "" : root.getMessage();

        getLogger().severe("Could not reach the database at "
                + settings.dbHost + ":" + settings.dbPort + "/" + settings.dbName);
        getLogger().severe("Reason: " + root.getClass().getSimpleName() + ": " + reason);

        if (root instanceof java.net.ConnectException) {
            getLogger().severe("Nothing is listening on that address. Check that the MySQL server runs, "
                    + "and that database.host and database.port in config.yml point at it.");
        } else if (reason.contains("Access denied")) {
            getLogger().severe("The database answered but rejected the login. "
                    + "Check database.user and database.password, and that the user may connect from this host.");
        } else if (reason.contains("Unknown database")) {
            getLogger().severe("The database server is running but has no database called '" + settings.dbName
                    + "'. Create it first: CREATE DATABASE " + settings.dbName + ";");
        } else if (reason.contains("Public Key Retrieval")) {
            getLogger().severe("The database uses caching_sha2_password over an unencrypted connection. "
                    + "Set database.ssl to true, or grant the user mysql_native_password.");
        } else if (root instanceof java.net.UnknownHostException) {
            getLogger().severe("The host name could not be resolved. Check database.host in config.yml.");
        }

        getLogger().severe("InvSYNC will not start. Running without the database would let players "
                + "log in without their data, and that empty state would later be saved over the real one.");

        if (settings.debug) {
            getLogger().log(Level.SEVERE, "Full trace (misc.debug is on)", e);
        } else {
            getLogger().severe("Set misc.debug to true in config.yml for the full stack trace.");
        }
    }

    private void scheduleTasks() {
        if (settings.autoSaveEnabled) {
            long ticks = settings.autoSaveMinutes * 60L * 20L;
            scheduler.globalTimer(new AutoSaveTask(this, sync), ticks, ticks);
        }

        // Refreshes every quarter of the stale window, so three rounds can be missed before a live claim looks abandoned.
        scheduler.asyncTimer(new HeartbeatTask(this, sync, store, localStore), 20L, 20L);

        long retryTicks = settings.pendingRetrySeconds * 20L;
        scheduler.asyncTimer(recovery, 20L * 20L, retryTicks);

        // Logins that never turned into a join keep their data claimed.
        scheduler.globalTimer(sync::expireStaleLogins, 20L * 15L, 20L * 15L);

        if (settings.maintenanceEnabled) {
            scheduler.asyncTimer(new MaintenanceTask(this, store), 20L * 120L, 20L * 60L * 60L * 24L);
        }
    }

    /** Re-reads config.yml. The database section and the server id stay as they were on startup. */
    public void reloadSettings() {
        reloadConfig();
        this.settings = new Settings(getConfig());
        this.messages = new Messages(getConfig().getConfigurationSection("messages"));
        if (store != null) {
            store.updateSettings(settings);
        }
    }

    public Settings settings() {
        return settings;
    }

    public Messages messages() {
        return messages;
    }

    public SchedulerAdapter scheduler() {
        return scheduler;
    }
}
