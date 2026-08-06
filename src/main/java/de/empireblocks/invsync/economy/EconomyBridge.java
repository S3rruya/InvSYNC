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
