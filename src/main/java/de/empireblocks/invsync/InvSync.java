package de.empireblocks.invsync;

import de.empireblocks.invsync.command.InvSyncCommand;
import de.empireblocks.invsync.config.Settings;
import de.empireblocks.invsync.economy.EconomyService;
import de.empireblocks.invsync.listener.ConnectionListener;
import de.empireblocks.invsync.storage.Database;
import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;
import de.empireblocks.invsync.sync.SyncService;
import de.empireblocks.invsync.task.AutoSaveTask;
import de.empireblocks.invsync.task.MaintenanceTask;
import de.empireblocks.invsync.task.PendingRetryTask;
import de.empireblocks.invsync.util.Messages;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.sql.SQLException;
import java.util.logging.Level;

public final class InvSync extends JavaPlugin {

    private volatile Settings settings;
    private volatile Messages messages;

    private LocalStore localStore;
    private Database database;
    private PlayerStore store;
    private EconomyService economy;
    private SyncService sync;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.settings = new Settings(getConfig());
        this.messages = new Messages(getConfig().getConfigurationSection("messages"));

        try {
            this.localStore = new LocalStore(getDataFolder());
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Could not create the plugin folder", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.database = new Database(settings);
        try {
            database.initialise();
        } catch (SQLException e) {
            getLogger().log(Level.SEVERE, "Could not reach the database. InvSYNC will not start, because "
                    + "running without it would let players log in without their data.", e);
            database.close();
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.store = new PlayerStore(database, settings);
        this.economy = EconomyService.create(this, store);
        this.sync = new SyncService(this, store, localStore, economy);

        recoverFromCrash();

        getServer().getPluginManager().registerEvents(new ConnectionListener(this, sync, economy), this);
        PluginCommand command = getCommand("invsync");
        if (command != null) {
            InvSyncCommand executor = new InvSyncCommand(this, sync, store, localStore);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        scheduleTasks();

        getLogger().info("InvSYNC ready. Server id: " + store.serverId());
    }

    @Override
    public void onDisable() {
        if (sync != null) {
            // Blocking: an async write would be cut off before it reaches the database.
            sync.saveAllOnShutdown();
        }
        getServer().getScheduler().cancelTasks(this);
        if (database != null) {
            database.close();
        }
    }

    /**
     * Rows this server still owns belong to a crashed session. They would stay
     * claimed and lock those players out network wide until the stale timeout.
     */
    private void recoverFromCrash() {
        try {
            int released = store.releaseOwnAfterCrash();
            if (released > 0) {
                getLogger().warning("Released " + released
                        + " player(s) still claimed from a previous run. Looks like this server did not shut down cleanly.");
            }
        } catch (SQLException e) {
            getLogger().log(Level.WARNING, "Could not clean up ownership from the previous run", e);
        }
    }

    private void scheduleTasks() {
        if (settings.autoSaveEnabled) {
            long ticks = settings.autoSaveMinutes * 60L * 20L;
            getServer().getScheduler().runTaskTimer(this, new AutoSaveTask(this, sync), ticks, ticks);
        }

        long retryTicks = settings.pendingRetrySeconds * 20L;
        getServer().getScheduler().runTaskTimerAsynchronously(this,
                new PendingRetryTask(this, store, localStore), 20L * 20L, retryTicks);

        // Logins that never turned into a join keep their data claimed.
        getServer().getScheduler().runTaskTimer(this, sync::expireStaleLogins, 20L * 15L, 20L * 15L);

        if (settings.maintenanceEnabled) {
            getServer().getScheduler().runTaskTimerAsynchronously(this,
                    new MaintenanceTask(this, store), 20L * 120L, 20L * 60L * 60L * 24L);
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
}
