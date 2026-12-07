package de.empireblocks.invsync.sync;

import de.empireblocks.invsync.data.CodecException;
import de.empireblocks.invsync.data.PlayerSnapshot;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Optional interface to the network-aware VariableEnderChests backend. */
final class VariableEnderChestsBridge {
    private final Object manager;
    private final Method preload;
    private final Method attach;
    private final Method capture;
    private final Method detach;
    private record Pending(Object profile, long timestamp) {}
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    VariableEnderChestsBridge() {
        Plugin plugin = Objects.requireNonNull(Bukkit.getPluginManager().getPlugin("VariableEnderChests"),
                "VariableEnderChests is required when sync.variable-enderchest is enabled");
        try {
            manager = plugin.getClass().getMethod("getEnderChestManager").invoke(plugin);
            Class<?> type = manager.getClass();
            preload = type.getMethod("prepareNetworkProfile", UUID.class, String.class);
            attach = type.getMethod("attachNetworkProfile", Player.class, Object.class);
            capture = type.getMethod("captureNetworkProfile", Player.class);
            detach = type.getMethod("detachNetworkProfile", Player.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("VariableEnderChests does not provide the expected network integration", e);
        }
    }

    private Object call(Method method, Object... args) throws CodecException {
        try {
            return method.invoke(manager, args);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new CodecException("VariableEnderChests " + method.getName() + " failed",
                    e.getCause() == null ? e : e.getCause());
        }
    }

    void preload(UUID uuid, String name) throws CodecException {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(entry -> now - entry.getValue().timestamp() > 120_000L);
        pending.put(uuid, new Pending(call(preload, uuid, name), now));
    }

    void attach(Player player) throws CodecException {
        Pending entry = pending.remove(player.getUniqueId());
        if (entry == null) throw new CodecException("Missing preloaded virtual ender chest");
        call(attach, player, entry.profile());
    }

    void capture(Player player, PlayerSnapshot snapshot) throws CodecException {
        Object value = call(capture, player);
        if (!(value instanceof Map.Entry<?, ?> chest) || !(chest.getKey() instanceof Integer rows)
                || rows < 1 || rows > 6 || !(chest.getValue() instanceof String contents) || contents.isEmpty()) {
            throw new CodecException("Invalid virtual ender chest from VariableEnderChests");
        }
        snapshot.variableEnderRows = rows;
        snapshot.variableEnderchest = contents.getBytes(StandardCharsets.UTF_8);
    }

    void detach(Player player) {
        try {
            call(detach, player);
        } catch (CodecException e) {
            Bukkit.getLogger().log(java.util.logging.Level.SEVERE, "Could not release the native ender chest", e);
        }
    }

    void discardPending(UUID uuid) { pending.remove(uuid); }
}
