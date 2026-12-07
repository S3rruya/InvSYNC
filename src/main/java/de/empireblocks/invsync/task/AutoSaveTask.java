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
import de.empireblocks.invsync.sync.SyncService;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.ArrayList;
import java.util.List;

/**
 * Crash insurance only, a normal quit always saves.
 * <p>
 * Reading a few hundred inventories in one tick is a visible stall, so the
 * work is spread over consecutive ticks.
 */
public final class AutoSaveTask implements Runnable {

    private static final int PLAYERS_PER_TICK = 5;

    private final InvSync plugin;
    private final SyncService sync;

    public AutoSaveTask(InvSync plugin, SyncService sync) {
        this.plugin = plugin;
        this.sync = sync;
    }

    @Override
    public void run() {
        List<Player> targets = new ArrayList<>();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (sync.isSynchronised(player.getUniqueId())) {
                targets.add(player);
            }
        }
        if (targets.isEmpty()) {
            return;
        }

        // Folia has no main thread to spread over ticks: every player is saved on their own region.
        if (plugin.scheduler().isFolia()) {
            int index = 0;
            for (Player player : targets) {
                long delay = 1L + index++ / PLAYERS_PER_TICK;
                plugin.scheduler().runAtEntityLater(player, () -> {
                    if (player.isOnline() && sync.isSynchronised(player.getUniqueId())) {
                        sync.captureAndSave(player, false, "auto-save");
                    }
                }, delay);
            }
            if (plugin.settings().autoSaveLog) {
                plugin.getLogger().info("Auto-saving " + targets.size() + " player(s).");
            }
            return;
        }

        new BukkitRunnable() {
            private int index;

            @Override
            public void run() {
                int processed = 0;
                while (index < targets.size() && processed < PLAYERS_PER_TICK) {
                    Player player = targets.get(index++);
                    processed++;
                    if (player.isOnline() && sync.isSynchronised(player.getUniqueId())) {
                        sync.captureAndSave(player, false, "auto-save");
                    }
                }
                if (index >= targets.size()) {
                    cancel();
                    if (plugin.settings().autoSaveLog) {
                        plugin.getLogger().info("Auto-saved " + targets.size() + " player(s).");
                    }
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }
}
