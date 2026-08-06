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
