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
