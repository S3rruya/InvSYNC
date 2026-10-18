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

package de.empireblocks.invsync.listener;

import com.destroystokyo.paper.profile.PlayerProfile;
import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.sync.SyncService;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

import java.util.UUID;

/**
 * Claims the data during the configuration phase (Paper 1.21.7 and newer).
 * <p>
 * By then a proxy has already dropped the player from the previous server: it
 * does that as soon as this server accepts the login. The previous server saves
 * on that quit and hands the data back, and the wait in
 * {@link SyncService#prepareLogin} sees the handover. The player is still not
 * in the world, so a refusal costs nothing.
 * <p>
 * Only loaded when the event class exists, the plugin still starts on older servers.
 */
public final class ConfigurationListener implements Listener {

    private final InvSync plugin;
    private final SyncService sync;

    public ConfigurationListener(InvSync plugin, SyncService sync) {
        this.plugin = plugin;
        this.sync = sync;
    }

    public static boolean available() {
        try {
            Class.forName("io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onConfigure(AsyncPlayerConnectionConfigureEvent event) {
        PlayerConfigurationConnection connection = event.getConnection();
        if (!connection.isConnected()) {
            return;
        }
        PlayerProfile profile = connection.getProfile();
        UUID uuid = profile.getId();
        if (uuid == null) {
            return;
        }
        // Already in the world here, the session is ours and must not be reloaded.
        if (plugin.getServer().getPlayer(uuid) != null) {
            return;
        }
        Component refusal = ConnectionListener.refusal(plugin, sync.prepareLogin(uuid, profile.getName()));
        if (refusal != null) {
            connection.disconnect(refusal);
            return;
        }
        // Gone while we waited. The close event may have fired before the claim was recorded.
        if (!connection.isConnected()) {
            sync.abandonLogin(uuid);
        }
    }
}
