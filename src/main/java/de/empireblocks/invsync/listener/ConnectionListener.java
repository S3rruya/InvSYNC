package de.empireblocks.invsync.listener;

import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.economy.EconomyService;
import de.empireblocks.invsync.sync.SyncService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Claims, reads and decodes before the player exists in the world. A failure
 * ends as a login refusal instead of a half applied inventory.
 */
public final class ConnectionListener implements Listener {

    private final InvSync plugin;
    private final SyncService sync;
    private final EconomyService economy;

    public ConnectionListener(InvSync plugin, SyncService sync, EconomyService economy) {
        this.plugin = plugin;
        this.sync = sync;
        this.economy = economy;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        SyncService.LoginOutcome outcome = sync.prepareLogin(event.getUniqueId(), event.getName());
        switch (outcome.status()) {
            case BUSY -> event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    plugin.messages().plain("kick-locked"));
            case LOAD_ERROR_DENY -> event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    plugin.messages().plain("kick-load-error"));
            case NEWER_DATA -> event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    plugin.messages().plain("kick-newer-data"));
            case DATABASE_ERROR_DENY -> event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    plugin.messages().plain("kick-database"));
            default -> {
                // Allowed, the outcome waits for the join event.
            }
        }
    }

    // Late, so join kit plugins do not fight the restored inventory.
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        sync.handleJoin(event.getPlayer());
    }

    // Earliest, so the balance is read before the economy plugin unloads the account.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuitEarly(PlayerQuitEvent event) {
        economy.captureOnQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        sync.handleQuit(event.getPlayer());
    }
}
