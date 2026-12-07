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

import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;

import java.io.IOException;
import java.sql.SQLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;
import java.util.logging.Level;

/**
 * Replays saves that could not reach the database. Ownership is still held by
 * this server until the write lands, which keeps other servers from serving
 * the outdated revision.
 */
public final class PendingRetryTask implements Runnable {

    private final Logger logger;
    private final PlayerStore store;
    private final LocalStore localStore;

    public PendingRetryTask(Logger logger, PlayerStore store, LocalStore localStore) {
        this.logger = logger;
        this.store = store;
        this.localStore = localStore;
    }

    @Override
    public void run() {
        try {
            replay();
        } catch (IOException | SQLException e) {
            logger.log(Level.WARNING, "Recovery paused. Unprocessed saves remain on disk.", e);
        }
    }

    public synchronized void replay() throws IOException, SQLException {
        try (var files = localStore.pendingFiles()) {
            for (Path path : files) {
                try {
                    replayFile(path);
                } catch (LocalStore.InvalidPending corrupt) {
                    var owner = LocalStore.pendingOwner(path);
                    store.holdForRecovery(owner);
                    localStore.quarantine(path);
                    logger.severe("Unreadable inventory preserved for " + owner + ". Review this account before /invsync unlock.");
                }
            }
        }
    }

    private void replayFile(Path path) throws IOException, SQLException {
        LocalStore.Pending entry = localStore.readPending(path);
        if (entry.ticket() == null) {
            // Older releases did not record session identity or why the inventory was saved.
            localStore.writeBackup(entry.uuid(), entry.payload(), "legacy");
            logger.warning("Unversioned parked save preserved for manual restore: " + entry.uuid());
        } else {
            PlayerStore.SaveResult result;
            try {
                result = store.save(entry.uuid(), entry.name(), entry.payload(), entry.dataVersion(), entry.ticket());
            } catch (SQLException e) {
                if (e.getCause() instanceof de.empireblocks.invsync.data.CodecException) {
                    throw new LocalStore.InvalidPending("Unreadable inventory payload", e);
                }
                throw e;
            }
            if (result == PlayerStore.SaveResult.SUPERSEDED) {
                localStore.writeBackup(entry.uuid(), entry.payload(), "superseded");
            } else if (result == PlayerStore.SaveResult.APPLIED) {
                store.addSnapshot(entry.uuid(), entry.payload(), "recovered");
            }
        }
        Files.delete(path);
    }
}
