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

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The economy plugin, reduced to what InvSYNC needs. Kept as an interface so
 * the settle logic can be tested without a server or an economy plugin.
 */
public interface EconomyBridge {

    boolean available();

    /**
     * Whether the account is loaded and usable right now. Economy plugins load
     * accounts asynchronously, so this is false for a while after login.
     */
    boolean hasAccount(UUID uuid, String name);

    /** Current balance, or null when it cannot be read. */
    BigDecimal balance(UUID uuid, String name);

    /**
     * Vault has no setBalance, so this is a withdraw of everything followed by a
     * deposit of the target. Two non-atomic transactions that fire economy
     * events, which transaction loggers will see.
     */
    boolean setBalance(UUID uuid, String name, BigDecimal target);

    String currency();
}
