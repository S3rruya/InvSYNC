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
import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;
import de.empireblocks.invsync.sync.SyncService;

import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Refreshes every claim this server legitimately holds: players in the world,
 * logins in flight and saves still parked on disk. A live server therefore never
 * looks abandoned, and only a server that stopped running can lose its claims to
 * the stale takeover.
 */
public final class HeartbeatTask implements Runnable {

    private final InvSync plugin;
    private final SyncService sync;
    private final PlayerStore store;
    private final LocalStore localStore;
    private boolean failing;
    private long lastRun;

    public HeartbeatTask(InvSync plugin, SyncService sync, PlayerStore store, LocalStore localStore) {
        this.plugin = plugin;
        this.sync = sync;
        this.store = store;
        this.localStore = localStore;
    }

    /**
     * Scheduled every second but only works every quarter of the stale window, read
     * fresh each time so a /invsync reload that shortens the window is honoured.
     */
    @Override
    public void run() {
        long now = System.currentTimeMillis();
        if (now - lastRun < plugin.settings().ownershipStaleAfterMs / 4L) {
            return;
        }
        lastRun = now;
        Set<UUID> held = sync.heldPlayers();
        held.addAll(localStore.pendingUuids());
        try {
            store.heartbeat(held);
            if (failing) {
                failing = false;
                plugin.getLogger().info("Claims are being refreshed again.");
            }
        } catch (SQLException e) {
            // Logged once per outage, the task runs every few seconds.
            if (!failing) {
                failing = true;
                plugin.getLogger().log(Level.WARNING, "Could not refresh the claims of " + held.size()
                        + " player(s). Other servers may treat them as abandoned once ownership.stale-after-ms passes.", e);
            }
        }
    }
}
