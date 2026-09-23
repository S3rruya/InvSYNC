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
 * Drives a stored balance onto a player, one attempt at a time.
 * <p>
 * Writing the balance once is not enough. Economy plugins load their accounts
 * asynchronously and will happily overwrite a value that was written before
 * their own load finished. So every write is read back, and the balance only
 * counts as settled once the read agrees.
 * <p>
 * No Bukkit types here on purpose: the scheduler drives it, the tests drive it
 * the same way.
 */
public final class BalanceSettler {

    public enum Outcome {
        /** Account not loaded yet, or the write has not stuck. Call again. */
        RETRY,
        /** The balance matches the target. Done. */
        SETTLED,
        /** Out of attempts. The balance was left as the economy plugin has it. */
        GAVE_UP
    }

    private final EconomyBridge economy;
    private final BigDecimal tolerance;
    private final int maxAttempts;

    private int attempts;
    private BigDecimal balanceBefore;
    private boolean sawAccount;

    public BalanceSettler(EconomyBridge economy, BigDecimal tolerance, int maxAttempts) {
        this.economy = economy;
        this.tolerance = tolerance.abs();
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    public Outcome attempt(UUID uuid, String name, BigDecimal target) {
        attempts++;
        if (target == null) {
            return Outcome.SETTLED;
        }
        if (!economy.hasAccount(uuid, name)) {
            return exhausted() ? Outcome.GAVE_UP : Outcome.RETRY;
        }

        BigDecimal current = economy.balance(uuid, name);
        if (current == null) {
            return exhausted() ? Outcome.GAVE_UP : Outcome.RETRY;
        }
        if (!sawAccount) {
            sawAccount = true;
            balanceBefore = current;
        }
        if (matches(current, target)) {
            return Outcome.SETTLED;
        }
        if (!economy.setBalance(uuid, name, target)) {
            return exhausted() ? Outcome.GAVE_UP : Outcome.RETRY;
        }

        // Read back. A plugin that loads its account after this point will have
        // overwritten the value, and the next attempt corrects it again.
        BigDecimal after = economy.balance(uuid, name);
        if (after != null && matches(after, target)) {
            return Outcome.SETTLED;
        }
        return exhausted() ? Outcome.GAVE_UP : Outcome.RETRY;
    }

    private boolean exhausted() {
        return attempts >= maxAttempts;
    }

    private boolean matches(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(tolerance) <= 0;
    }

    public int attempts() {
        return attempts;
    }

    /** The balance the player had before the first successful write, for the audit trail. */
    public BigDecimal balanceBefore() {
        return balanceBefore;
    }
}
