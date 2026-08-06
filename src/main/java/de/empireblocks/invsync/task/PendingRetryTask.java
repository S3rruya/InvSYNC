package de.empireblocks.invsync.task;

import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.logging.Level;

/**
 * Replays saves that could not reach the database. Ownership is still held by
 * this server until the write lands, which keeps other servers from serving
 * the outdated revision.
 */
public final class PendingRetryTask implements Runnable {

    private final InvSync plugin;
    private final PlayerStore store;
    private final LocalStore localStore;

    public PendingRetryTask(InvSync plugin, PlayerStore store, LocalStore localStore) {
        this.plugin = plugin;
        this.store = store;
        this.localStore = localStore;
    }

    @Override
    public void run() {
        List<LocalStore.Pending> pending = localStore.listPending();
        if (pending.isEmpty()) {
            return;
        }
        plugin.getLogger().info("Retrying " + pending.size() + " parked save(s)...");

        for (LocalStore.Pending entry : pending) {
            try {
                boolean written = store.save(entry.uuid(), entry.name(), entry.payload(), entry.dataVersion(), true);
                if (written) {
                    store.addSnapshot(entry.uuid(), entry.payload(), "recovered");
                    localStore.removePending(entry);
                    plugin.getLogger().info("Recovered the parked save of "
                            + (entry.name() == null ? entry.uuid() : entry.name()) + ".");
                    continue;
                }
                // Ownership moved on while the database was away, so the session is outdated.
                archive(entry);
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING,
                        "Database still unreachable, keeping " + pending.size() + " parked save(s)", e);
                return;
            }
        }
    }

    private void archive(LocalStore.Pending entry) {
        try {
            localStore.writeBackup(entry.uuid(), entry.payload(), "superseded");
            localStore.removePending(entry);
            plugin.getLogger().warning("The parked save of "
                    + (entry.name() == null ? entry.uuid() : entry.name())
                    + " is outdated, another server owns that data now. "
                    + "A copy was kept under plugins/InvSYNC/backups/.");
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not archive a parked save", e);
        }
    }
}
