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
