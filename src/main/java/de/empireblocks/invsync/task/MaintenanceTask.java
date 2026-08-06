package de.empireblocks.invsync.task;

import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.storage.PlayerStore;

import java.sql.SQLException;
import java.util.logging.Level;

/** Removes players nobody has seen for a long time. Rows owned by a server are never touched. */
public final class MaintenanceTask implements Runnable {

    private final InvSync plugin;
    private final PlayerStore store;

    public MaintenanceTask(InvSync plugin, PlayerStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    @Override
    public void run() {
        if (!plugin.settings().maintenanceEnabled) {
            return;
        }
        int days = plugin.settings().maintenanceInactiveDays;
        try {
            int removed = store.removeInactive(days);
            if (removed > 0) {
                plugin.getLogger().info("Maintenance removed " + removed
                        + " player(s) not seen in " + days + " days.");
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Maintenance run failed", e);
        }
    }
}
