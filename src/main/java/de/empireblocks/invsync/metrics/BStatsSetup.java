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

package de.empireblocks.invsync.metrics;

import de.empireblocks.invsync.config.Settings;
import de.empireblocks.invsync.economy.EconomyService;
import de.empireblocks.invsync.storage.LocalStore;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.DrilldownPie;
import org.bstats.charts.SimplePie;
import org.bstats.charts.SingleLineChart;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Registers the plugin's bStats custom charts. */
public final class BStatsSetup {

    private BStatsSetup() {}

    public static void setup(JavaPlugin plugin, int bstatsId, Settings settings,
                             LocalStore localStore, EconomyService economy) {
        try {
            Metrics metrics = new Metrics(plugin, bstatsId);

            // The one setting that decides whether a failed handover can duplicate items.
            metrics.addCustomChart(new SimplePie("on_timeout",
                    () -> settings.onTimeout.name().toLowerCase(Locale.ROOT)));

            // How long a server is willing to wait for the previous one, bucketed.
            metrics.addCustomChart(new SimplePie("ownership_wait",
                    () -> waitBucket(settings.ownershipWaitMs)));

            // Which parts are actually synchronised. Grouped, because the interesting
            // question is not "how many" but which ones get switched off.
            metrics.addCustomChart(new DrilldownPie("synced_sections", () -> sections(settings)));

            metrics.addCustomChart(new SimplePie("economy_sync", () -> {
                if (!settings.economyRequested) return "off";
                return economy.active() ? "vault" : "requested, no economy plugin";
            }));

            metrics.addCustomChart(new SimplePie("snapshots",
                    () -> settings.snapshotsActive() ? String.valueOf(settings.snapshotsKeep) : "off"));

            metrics.addCustomChart(new SimplePie("database_ssl",
                    () -> settings.dbSsl ? "yes" : "no"));

            // Saves parked on disk because the database could not be reached. On a healthy
            // network this is flat zero, so any slope in this chart is a real problem
            // somewhere - which is worth more than knowing how many servers exist.
            metrics.addCustomChart(new SingleLineChart("pending_writes", localStore::pendingCount));

            plugin.getLogger().info("bStats metrics enabled.");
        } catch (Exception e) {
            plugin.getLogger().warning("bStats could not be initialized: " + e.getMessage());
        }
    }

    /** Sections split into on and off, so a disabled section is visible as such. */
    static Map<String, Map<String, Integer>> sections(Settings settings) {
        Map<String, Integer> on = new HashMap<>();
        Map<String, Integer> off = new HashMap<>();

        record Section(String name, boolean enabled) {}
        Section[] all = {
                new Section("inventory", settings.syncInventory),
                new Section("armor", settings.syncArmor),
                new Section("offhand", settings.syncOffhand),
                new Section("enderchest", settings.syncEnderchest),
                new Section("xp", settings.syncXp),
                new Section("health", settings.syncHealth),
                new Section("hunger", settings.syncHunger),
                new Section("potion-effects", settings.syncPotions),
                new Section("status", settings.syncStatus),
                new Section("gamemode", settings.syncGamemode)
        };
        for (Section section : all) {
            (section.enabled() ? on : off).put(section.name(), 1);
        }

        Map<String, Map<String, Integer>> out = new HashMap<>();
        out.put("enabled", on);
        out.put("disabled", off);
        return out;
    }

    /**
     * Milliseconds to a readable bucket. The raw value would scatter across every number
     * an admin ever typed, and only the order of magnitude says anything.
     */
    static String waitBucket(long ms) {
        if (ms <= 1000) return "1s or less";
        if (ms <= 3000) return "1-3s";
        if (ms <= 5000) return "3-5s";
        if (ms <= 10000) return "5-10s";
        return "over 10s";
    }
}
