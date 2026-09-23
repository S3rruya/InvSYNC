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

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Vault backed implementation. Only loaded once Vault is known to be installed,
 * so the plugin still starts without it.
 */
public final class VaultEconomyBridge implements EconomyBridge {

    private final Economy economy;

    private VaultEconomyBridge(Economy economy) {
        this.economy = economy;
    }

    /** Null when no economy plugin is registered with Vault. */
    public static VaultEconomyBridge hook() {
        RegisteredServiceProvider<Economy> registration =
                Bukkit.getServicesManager().getRegistration(Economy.class);
        if (registration == null || registration.getProvider() == null) {
            return null;
        }
        return new VaultEconomyBridge(registration.getProvider());
    }

    @Override
    public boolean available() {
        return economy != null && economy.isEnabled();
    }

    @Override
    public boolean hasAccount(UUID uuid, String name) {
        return economy.hasAccount(player(uuid));
    }

    @Override
    public BigDecimal balance(UUID uuid, String name) {
        try {
            return BigDecimal.valueOf(economy.getBalance(player(uuid)));
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public boolean setBalance(UUID uuid, String name, BigDecimal target) {
        OfflinePlayer player = player(uuid);
        double current = economy.getBalance(player);
        double wanted = target.doubleValue();
        double delta = wanted - current;
        if (delta == 0.0) {
            return true;
        }
        EconomyResponse response = delta > 0
                ? economy.depositPlayer(player, delta)
                : economy.withdrawPlayer(player, -delta);
        return response != null && response.transactionSuccess();
    }

    @Override
    public String currency() {
        try {
            return economy.currencyNamePlural();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static OfflinePlayer player(UUID uuid) {
        return Bukkit.getOfflinePlayer(uuid);
    }
}
