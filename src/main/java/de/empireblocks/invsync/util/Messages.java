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

package de.empireblocks.invsync.util;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;

import java.util.HashMap;
import java.util.Map;

/** Configurable chat output. Ampersand colour codes, empty string disables a message. */
public final class Messages {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final Map<String, String> raw = new HashMap<>();
    private final String prefix;

    public Messages(ConfigurationSection section) {
        if (section != null) {
            for (String key : section.getKeys(false)) {
                raw.put(key, section.getString(key, ""));
            }
        }
        this.prefix = raw.getOrDefault("prefix", "");
    }

    /** Message with prefix, or null when the message is disabled. */
    public Component chat(String key, Object... placeholders) {
        String text = raw.get(key);
        if (text == null || text.isEmpty()) {
            return null;
        }
        return LEGACY.deserialize(prefix + replace(text, placeholders));
    }

    /** Message without prefix, for kick screens and multi-line output. */
    public Component plain(String key, Object... placeholders) {
        String text = raw.get(key);
        if (text == null || text.isEmpty()) {
            text = key;
        }
        return LEGACY.deserialize(replace(text, placeholders));
    }

    public void send(CommandSender to, String key, Object... placeholders) {
        Component message = chat(key, placeholders);
        if (message != null) {
            to.sendMessage(message);
        }
    }

    /** Formats free text with the plugin prefix, for command output. */
    public Component text(String legacyText) {
        return LEGACY.deserialize(prefix + legacyText);
    }

    private static String replace(String text, Object... placeholders) {
        String result = text.replace("\\n", "\n");
        for (int i = 0; i + 1 < placeholders.length; i += 2) {
            result = result.replace("{" + placeholders[i] + "}", String.valueOf(placeholders[i + 1]));
        }
        return result;
    }
}
