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

package de.empireblocks.invsync.economy;

import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.data.PlayerSnapshot;
import de.empireblocks.invsync.storage.PlayerStore;
import de.empireblocks.invsync.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Ties the settle loop to the server.
 * <p>
 * The balance rides inside the normal snapshot, so it is covered by the same
 * ownership lock as the inventory. What it is not covered against is a change
 * made while the player was offline: that lives only in the economy plugin and
 * is overwritten on the next login. See docs/vault-economy-plan.md.
 */
public final class EconomyService {

    private final InvSync plugin;
    private final PlayerStore store;
    private final EconomyBridge economy;

    /** Balance read at quit, before the economy plugin unloads the account. */
    private final Map<UUID, BigDecimal> quitCapture = new ConcurrentHashMap<>();

    private EconomyService(InvSync plugin, PlayerStore store, EconomyBridge economy) {
        this.plugin = plugin;
        this.store = store;
        this.economy = economy;
    }

    /** Never throws when Vault is missing: the class is only touched once it is present. */
    public static EconomyService create(InvSync plugin, PlayerStore store) {
        if (!plugin.settings().economyEnabled) {
            if (plugin.settings().economyRequested) {
                plugin.getLogger().warning("economy.enabled is on, but "
                        + "economy.i-understand-offline-changes-are-lost is not. Economy sync stays off.");
            }
            return new EconomyService(plugin, store, null);
        }
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) {
            plugin.getLogger().warning("Economy sync is on but Vault is not installed. Economy sync stays off.");
            return new EconomyService(plugin, store, null);
        }
        EconomyBridge bridge = VaultEconomyBridge.hook();
        if (bridge == null || !bridge.available()) {
            plugin.getLogger().warning("Vault is installed but no economy plugin is registered. Economy sync stays off.");
            return new EconomyService(plugin, store, null);
        }
        plugin.getLogger().warning("Economy sync is ON. Balance changes made while a player is offline "
                + "will be overwritten on their next login. This is a limitation of the design, not a bug.");
        return new EconomyService(plugin, store, bridge);
    }

    public boolean active() {
        return economy != null && economy.available();
    }

    /** Reads the balance before the economy plugin unloads the account. Quit, earliest priority. */
    public void captureOnQuit(Player player) {
        if (!active()) {
            return;
        }
        BigDecimal balance = economy.balance(player.getUniqueId(), player.getName());
        if (balance != null) {
            quitCapture.put(player.getUniqueId(), balance);
        }
    }

    /** Puts the balance into a freshly captured snapshot. Main thread. */
    public void decorate(PlayerSnapshot snapshot, Player player) {
        if (!active()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        BigDecimal balance = quitCapture.remove(uuid);
        if (balance == null) {
            balance = economy.balance(uuid, player.getName());
        }
        if (balance != null) {
            snapshot.hasBalance = true;
            snapshot.balance = balance;
            snapshot.balanceCurrency = economy.currency();
        }
    }

    public void forget(UUID uuid) {
        quitCapture.remove(uuid);
    }

    /** Starts driving the stored balance onto the player. Main thread. */
    public void scheduleSettle(Player player, PlayerSnapshot snapshot) {
        if (!active() || !snapshot.hasBalance || snapshot.balance == null) {
            return;
        }
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        BigDecimal target = snapshot.balance;

        int intervalTicks = plugin.settings().economySettleIntervalTicks;
        int maxAttempts = (int) Math.max(1, plugin.settings().economySettleTimeoutMs / (intervalTicks * 50L));
        BalanceSettler settler = new BalanceSettler(economy, plugin.settings().economyTolerance, maxAttempts);

        // The settler touches the player, so on Folia it runs on the player's own thread.
        SchedulerAdapter.Task[] handle = new SchedulerAdapter.Task[1];
        Runnable cancel = () -> {
            if (handle[0] != null) {
                handle[0].cancel();
            }
        };
        handle[0] = plugin.scheduler().entityTimer(player, new Runnable() {
            private boolean done;

            @Override
            public void run() {
                if (done) {
                    return;
                }
                if (!player.isOnline()) {
                    done = true;
                    cancel.run();
                    return;
                }
                BalanceSettler.Outcome outcome = settler.attempt(uuid, name, target);
                if (outcome == BalanceSettler.Outcome.RETRY) {
                    return;
                }
                done = true;
                cancel.run();
                if (outcome == BalanceSettler.Outcome.SETTLED) {
                    audit(uuid, settler.balanceBefore(), target, "settled after " + settler.attempts() + " attempt(s)");
                    return;
                }
                plugin.getLogger().severe("Could not apply the stored balance of " + name
                        + " after " + settler.attempts() + " attempts. The economy plugin keeps its own value.");
                audit(uuid, settler.balanceBefore(), target, "gave up after " + settler.attempts() + " attempt(s)");
                if (plugin.settings().economyKickOnFailure) {
                    player.kick(plugin.messages().plain("kick-economy"));
                }
            }
        }, intervalTicks, intervalTicks);
    }

    private void audit(UUID uuid, BigDecimal before, BigDecimal after, String note) {
        if (!plugin.settings().economyAudit) {
            return;
        }
        plugin.scheduler().runAsync(() -> {
            try {
                store.logEconomy(uuid, before, after, note);
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING, "Could not write the economy audit entry", e);
            }
        });
    }
}
