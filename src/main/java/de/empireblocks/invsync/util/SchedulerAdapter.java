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

import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

// One scheduling surface for both server families. On Folia every call lands on the global,
// region, entity or async scheduler, on everything else on the classic Bukkit scheduler. Folia is
// reached reflectively so the plugin still compiles and runs against plain Spigot.
public final class SchedulerAdapter {

    public interface Task {
        void cancel();
    }

    private final Plugin plugin;
    private final boolean folia;

    private Object globalScheduler;
    private Object regionScheduler;
    private Object asyncScheduler;

    public SchedulerAdapter(Plugin plugin) {
        this.plugin = plugin;
        this.folia = detectFolia();
        if (folia) {
            this.globalScheduler = call(Bukkit.class, "getGlobalRegionScheduler");
            this.regionScheduler = call(Bukkit.class, "getRegionScheduler");
            this.asyncScheduler = call(Bukkit.class, "getAsyncScheduler");
        }
    }

    public static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    public boolean isFolia() {
        return folia;
    }

    public void runGlobal(Runnable runnable) {
        if (folia) {
            invoke(globalScheduler, "run", 2, plugin, consumer(runnable));
        } else {
            Bukkit.getScheduler().runTask(plugin, runnable);
        }
    }

    public void runGlobalLater(Runnable runnable, long delayTicks) {
        long delay = Math.max(1L, delayTicks);
        if (folia) {
            invoke(globalScheduler, "runDelayed", 3, plugin, consumer(runnable), delay);
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, runnable, delay);
        }
    }

    public Task globalTimer(Runnable runnable, long delayTicks, long periodTicks) {
        long delay = Math.max(1L, delayTicks);
        long period = Math.max(1L, periodTicks);
        if (folia) {
            Object handle = invoke(globalScheduler, "runAtFixedRate", 4, plugin, consumer(runnable), delay, period);
            return () -> invoke(handle, "cancel", 0);
        }
        BukkitTask task = Bukkit.getScheduler().runTaskTimer(plugin, runnable, delay, period);
        return task::cancel;
    }

    // Runs on the thread owning the location's chunk.
    public void runAt(Location location, Runnable runnable) {
        if (folia) {
            invoke(regionScheduler, "run", 3, plugin, location, consumer(runnable));
        } else {
            Bukkit.getScheduler().runTask(plugin, runnable);
        }
    }

    // Runs on the thread owning the entity; drops the work if the entity is gone by then.
    public void runAtEntity(Entity entity, Runnable runnable) {
        if (folia) {
            invoke(call(entity, "getScheduler"), "run", 3, plugin, consumer(runnable), null);
        } else {
            Bukkit.getScheduler().runTask(plugin, runnable);
        }
    }

    // Inline outside Folia, so nothing changes there. On Folia the work moves to the thread that
    // owns the entity, except while the plugin shuts down: the shutdown thread may touch everyone.
    public void runFor(Entity entity, Runnable runnable) {
        if (folia && plugin.isEnabled()) {
            runAtEntity(entity, runnable);
        } else {
            runnable.run();
        }
    }

    public void runAtEntityLater(Entity entity, Runnable runnable, long delayTicks) {
        long delay = Math.max(1L, delayTicks);
        if (folia) {
            invoke(call(entity, "getScheduler"), "runDelayed", 4, plugin, consumer(runnable), null, delay);
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, runnable, delay);
        }
    }

    public Task entityTimer(Entity entity, Runnable runnable, long delayTicks, long periodTicks) {
        long delay = Math.max(1L, delayTicks);
        long period = Math.max(1L, periodTicks);
        if (folia) {
            Object handle = invoke(call(entity, "getScheduler"), "runAtFixedRate", 5, plugin, consumer(runnable), null, delay, period);
            return () -> invoke(handle, "cancel", 0);
        }
        BukkitTask task = Bukkit.getScheduler().runTaskTimer(plugin, runnable, delay, period);
        return task::cancel;
    }

    public void runAsync(Runnable runnable) {
        if (folia) {
            invoke(asyncScheduler, "runNow", 2, plugin, consumer(runnable));
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, runnable);
        }
    }

    // Repeating work off every server thread. Folia's async scheduler counts in time, not ticks.
    public Task asyncTimer(Runnable runnable, long delayTicks, long periodTicks) {
        long delay = Math.max(1L, delayTicks);
        long period = Math.max(1L, periodTicks);
        if (folia) {
            Object handle = invoke(asyncScheduler, "runAtFixedRate", 5, plugin, consumer(runnable),
                    delay * 50L, period * 50L, TimeUnit.MILLISECONDS);
            return () -> invoke(handle, "cancel", 0);
        }
        BukkitTask task = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, runnable, delay, period);
        return task::cancel;
    }

    public void cancelAll() {
        if (folia) {
            invoke(globalScheduler, "cancelTasks", 1, plugin);
            invoke(asyncScheduler, "cancelTasks", 1, plugin);
        } else {
            Bukkit.getScheduler().cancelTasks(plugin);
        }
    }

    // Whether the current thread may touch this chunk. Always true outside Folia.
    public boolean owns(World world, int chunkX, int chunkZ) {
        if (!folia) {
            return true;
        }
        Object owned = invokeStatic("isOwnedByCurrentRegion", world, chunkX, chunkZ);
        return owned instanceof Boolean result && result;
    }

    // Folia refuses a synchronous teleport, so it goes through teleportAsync there.
    public CompletableFuture<Boolean> teleport(Entity entity, Location target) {
        if (folia) {
            Object future = invoke(entity, "teleportAsync", 1, target);
            if (future instanceof CompletableFuture<?> pending) {
                return pending.thenApply(Boolean.TRUE::equals);
            }
            return CompletableFuture.completedFuture(false);
        }
        return CompletableFuture.completedFuture(entity.teleport(target));
    }

    private static Consumer<Object> consumer(Runnable runnable) {
        return ignored -> runnable.run();
    }

    private Object invokeStatic(String name, Object... args) {
        try {
            Method method = Bukkit.class.getMethod(name, World.class, int.class, int.class);
            return method.invoke(null, args);
        } catch (ReflectiveOperationException exception) {
            plugin.getLogger().log(Level.WARNING, "Folia region lookup failed: " + name, exception);
            return null;
        }
    }

    private Object call(Object target, String method) {
        Object owner = target instanceof Class<?> ? null : target;
        Class<?> type = target instanceof Class<?> clazz ? clazz : target.getClass();
        try {
            Method found = type.getMethod(method);
            // Folia's scheduler implementations are not public classes.
            found.setAccessible(true);
            return found.invoke(owner);
        } catch (ReflectiveOperationException exception) {
            plugin.getLogger().log(Level.WARNING, "Folia scheduler lookup failed: " + method, exception);
            return null;
        }
    }

    private Object invoke(Object target, String name, int argCount, Object... args) {
        if (target == null) {
            return null;
        }
        for (Method method : target.getClass().getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != argCount) {
                continue;
            }
            try {
                method.setAccessible(true);
                return method.invoke(target, args);
            } catch (ReflectiveOperationException | IllegalArgumentException exception) {
                plugin.getLogger().log(Level.WARNING, "Folia scheduler call failed: " + name, exception);
                return null;
            }
        }
        return null;
    }
}
