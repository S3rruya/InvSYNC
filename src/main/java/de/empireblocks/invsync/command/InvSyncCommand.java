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

package de.empireblocks.invsync.command;

import de.empireblocks.invsync.InvSync;
import de.empireblocks.invsync.data.Codec;
import de.empireblocks.invsync.data.CodecException;
import de.empireblocks.invsync.data.PlayerSnapshot;
import de.empireblocks.invsync.storage.LocalStore;
import de.empireblocks.invsync.storage.PlayerStore;
import de.empireblocks.invsync.sync.SyncService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Level;

public final class InvSyncCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS =
            List.of("status", "save", "unlock", "snapshots", "backups", "restore", "reload");

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final InvSync plugin;
    private final SyncService sync;
    private final PlayerStore store;
    private final LocalStore localStore;

    public InvSyncCommand(InvSync plugin, SyncService sync, PlayerStore store, LocalStore localStore) {
        this.plugin = plugin;
        this.sync = sync;
        this.store = store;
        this.localStore = localStore;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sendHelp(sender);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (!SUBCOMMANDS.contains(sub)) {
            sendHelp(sender);
            return true;
        }
        if (!sender.hasPermission("invsync.admin." + sub)) {
            plugin.messages().send(sender, "no-permission");
            return true;
        }
        switch (sub) {
            case "status" -> status(sender);
            case "save" -> save(sender, args);
            case "unlock" -> unlock(sender, args);
            case "snapshots" -> snapshots(sender, args);
            case "backups" -> backups(sender, args);
            case "restore" -> restore(sender, args);
            case "reload" -> {
                plugin.reloadSettings();
                plugin.messages().send(sender, "reload-complete");
                sender.sendMessage(plugin.messages().text("&7Database settings and the server id are only read on startup."));
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    // --------------------------------------------------------------- status

    private void status(CommandSender sender) {
        sender.sendMessage(plugin.messages().text("&bInvSYNC &7status"));
        sender.sendMessage(plugin.messages().text("&7Server id: &f" + store.serverId()));
        sender.sendMessage(plugin.messages().text("&7Owned sessions: &f" + sync.ownedPlayers().size()
                + " &7of &f" + Bukkit.getOnlinePlayers().size() + " &7online"));
        sender.sendMessage(plugin.messages().text("&7Logins in flight: &f" + sync.pendingLoginCount()));

        int parked = localStore.pendingCount();
        sender.sendMessage(plugin.messages().text(parked == 0
                ? "&7Parked saves: &a0"
                : "&7Parked saves: &c" + parked + " &7(database was unreachable)"));

        plugin.scheduler().runAsync(() -> {
            try {
                int players = store.countPlayers();
                sender.sendMessage(plugin.messages().text("&7Database: &areachable&7, &f" + players + " &7player(s) stored"));
            } catch (SQLException e) {
                sender.sendMessage(plugin.messages().text("&7Database: &cunreachable &7(" + e.getMessage() + ")"));
            }
        });
    }

    // ----------------------------------------------------------------- save

    private void save(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(plugin.messages().text("&cUsage: /invsync save <player>"));
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            plugin.messages().send(sender, "player-not-found");
            return;
        }
        if (!sync.isSynchronised(target.getUniqueId())) {
            sender.sendMessage(plugin.messages().text("&e" + target.getName() + " is not being synchronised."));
            return;
        }
        plugin.scheduler().runAtEntity(target, () -> {
            if (target.isOnline() && sync.isSynchronised(target.getUniqueId())) {
                sync.captureAndSave(target, false, "manual");
            }
        });
        sender.sendMessage(plugin.messages().text("&aQueued a save for &f" + target.getName() + "&a."));
    }

    // --------------------------------------------------------------- unlock

    private void unlock(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(plugin.messages().text("&cUsage: /invsync unlock <player>"));
            return;
        }
        String name = args[1];
        plugin.scheduler().runAsync(() -> {
            try {
                UUID uuid = resolve(name);
                if (uuid == null) {
                    plugin.messages().send(sender, "player-not-found");
                    return;
                }
                String holder = store.holderOf(uuid);
                if (holder == null) {
                    sender.sendMessage(plugin.messages().text("&e" + name + " is not claimed by any server."));
                    return;
                }
                if (Bukkit.getPlayerExact(name) != null) {
                    sender.sendMessage(plugin.messages().text(
                            "&cRefusing: &f" + name + " &cis online here. Unlocking now would let a second "
                                    + "server load their data while they are still playing."));
                    return;
                }
                store.forceRelease(uuid);
                sender.sendMessage(plugin.messages().text("&aReleased &f" + name + "&a, previously held by &f" + holder + "&a."));
                plugin.getLogger().warning(sender.getName() + " force released the data of " + name
                        + " (was held by " + holder + ")");
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING, "unlock failed", e);
                sender.sendMessage(plugin.messages().text("&cDatabase error: " + e.getMessage()));
            }
        });
    }

    // ------------------------------------------------------------ snapshots

    private void snapshots(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(plugin.messages().text("&cUsage: /invsync snapshots <player>"));
            return;
        }
        String name = args[1];
        plugin.scheduler().runAsync(() -> {
            try {
                UUID uuid = resolve(name);
                if (uuid == null) {
                    plugin.messages().send(sender, "player-not-found");
                    return;
                }
                List<PlayerStore.SnapshotInfo> snapshots = store.listSnapshots(uuid);
                if (snapshots.isEmpty()) {
                    sender.sendMessage(plugin.messages().text("&eNo snapshots stored for &f" + name + "&e."));
                    return;
                }
                sender.sendMessage(plugin.messages().text("&b" + snapshots.size() + " &7snapshot(s) for &f" + name));
                for (PlayerStore.SnapshotInfo info : snapshots) {
                    sender.sendMessage(plugin.messages().text("  &7#&f" + info.id()
                            + " &8| &7" + TIME.format(Instant.ofEpochMilli(info.createdAt()))
                            + " &8| &7" + info.reason()));
                }
                sender.sendMessage(plugin.messages().text("&7Restore with &f/invsync restore " + name + " <id>"));
            } catch (SQLException e) {
                sender.sendMessage(plugin.messages().text("&cDatabase error: " + e.getMessage()));
            }
        });
    }

    // -------------------------------------------------------------- backups

    /** Copies on this server's disk: refused saves, unreadable rows, state before an apply. */
    private void backups(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(plugin.messages().text("&cUsage: /invsync backups <player>"));
            return;
        }
        String name = args[1];
        plugin.scheduler().runAsync(() -> {
            UUID uuid;
            try {
                uuid = resolve(name);
            } catch (SQLException e) {
                sender.sendMessage(plugin.messages().text("&cDatabase error: " + e.getMessage()));
                return;
            }
            if (uuid == null) {
                plugin.messages().send(sender, "player-not-found");
                return;
            }
            List<Path> files = localStore.listBackups(uuid);
            if (files.isEmpty()) {
                sender.sendMessage(plugin.messages().text("&eNo local copies of &f" + name + " &eon this server."));
                return;
            }
            sender.sendMessage(plugin.messages().text("&b" + files.size() + " &7local cop" + (files.size() == 1 ? "y" : "ies")
                    + " of &f" + name + " &7on this server, newest first. Click one to fill in the restore command."));
            for (Path path : files) {
                // <uuid>-<millis>-<reason>.snapshot. The millis are the id: stable while new copies arrive.
                String rest = path.getFileName().toString();
                rest = rest.substring(37, rest.length() - ".snapshot".length());
                int dash = rest.indexOf('-');
                if (dash <= 0) {
                    continue;
                }
                String id = rest.substring(0, dash);
                String time = id;
                try {
                    time = TIME.format(Instant.ofEpochMilli(Long.parseLong(id)));
                } catch (NumberFormatException ignored) {
                    // keep the raw part
                }
                String command = "/invsync restore " + name + " local:" + id;
                sender.sendMessage(plugin.messages().text("  &7" + time + " &8| &7" + describe(rest.substring(dash + 1))
                                + " &8| &flocal:" + id)
                        .clickEvent(ClickEvent.suggestCommand(command))
                        .hoverEvent(HoverEvent.showText(Component.text(command))));
            }
            sender.sendMessage(plugin.messages().text("&7The player has to be online on this server for the restore."));
        });
    }

    private static String describe(String reason) {
        return switch (reason) {
            case "refused" -> "&csave refused after a server switch";
            // 1.2.0 and older also filed refused saves under this name.
            case "unreadable" -> "&crefused save after a server switch, or stored data that could not be read";
            case "superseded" -> "&eparked save that was outdated";
            case "before-apply" -> "state on this server before synchronised data was applied";
            default -> reason;
        };
    }

    // -------------------------------------------------------------- restore

    private void restore(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(plugin.messages().text("&cUsage: /invsync restore <player> <id|local:id>"));
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage(plugin.messages().text("&cThe player has to be online to receive a restore."));
            return;
        }
        if (!sync.isSynchronised(target.getUniqueId())) {
            sender.sendMessage(plugin.messages().text("&c" + target.getName() + " is not being synchronised right now."));
            return;
        }
        String source = args[2].toLowerCase(Locale.ROOT);
        boolean local = source.startsWith("local:");
        long id;
        try {
            id = Long.parseLong(local ? source.substring("local:".length()) : source);
        } catch (NumberFormatException e) {
            sender.sendMessage(plugin.messages().text("&cThat is not a snapshot id or local:<id>."));
            return;
        }
        String label = local ? "local copy " + TIME.format(Instant.ofEpochMilli(id)) : "snapshot #" + id;

        UUID uuid = target.getUniqueId();
        plugin.scheduler().runAsync(() -> {
            PlayerSnapshot snapshot;
            try {
                byte[] payload;
                if (local) {
                    String marker = uuid + "-" + id + "-";
                    List<Path> matches = localStore.listBackups(uuid).stream()
                            .filter(file -> file.getFileName().toString().startsWith(marker))
                            .toList();
                    if (matches.size() != 1) {
                        sender.sendMessage(plugin.messages().text("&c" + (matches.isEmpty() ? "No" : "More than one")
                                + " local copy local:" + id + " for that player, see /invsync backups " + target.getName()));
                        return;
                    }
                    payload = localStore.readBackup(matches.get(0));
                } else {
                    payload = store.snapshotPayload(uuid, id);
                    if (payload == null) {
                        sender.sendMessage(plugin.messages().text("&cNo snapshot #" + id + " for that player."));
                        return;
                    }
                }
                snapshot = Codec.decodeSnapshot(payload);
                snapshot.decode();
            } catch (SQLException e) {
                sender.sendMessage(plugin.messages().text("&cDatabase error: " + e.getMessage()));
                return;
            } catch (IOException e) {
                sender.sendMessage(plugin.messages().text("&cThat local copy cannot be read: " + e.getMessage()));
                return;
            } catch (CodecException e) {
                sender.sendMessage(plugin.messages().text("&cThat copy cannot be read: " + e.getMessage()));
                return;
            }

            Player holder = Bukkit.getPlayer(uuid);
            if (holder == null) {
                sender.sendMessage(plugin.messages().text("&cThe player left before the restore could be applied."));
                return;
            }
            // The inventory belongs to the player's own thread on Folia.
            plugin.scheduler().runAtEntity(holder, () -> {
                Player online = Bukkit.getPlayer(uuid);
                if (online == null || !sync.isSynchronised(uuid)) {
                    sender.sendMessage(plugin.messages().text("&cThe player left before the restore could be applied."));
                    return;
                }
                try {
                    // What the restore replaces stays restorable as a snapshot.
                    byte[] current = Codec.encodeSnapshot(PlayerSnapshot.capture(online, plugin.settings()));
                    snapshot.apply(online, plugin.settings());
                    // Persist immediately, so the restore survives a crash.
                    sync.captureAndSave(online, false, "restore");
                    plugin.scheduler().runAsync(() -> {
                        try {
                            store.addSnapshot(uuid, current, "before-restore");
                        } catch (SQLException e) {
                            plugin.getLogger().log(Level.WARNING, "Could not keep the state before the restore", e);
                        }
                    });
                    sender.sendMessage(plugin.messages().text("&aRestored " + label
                            + " &afor &f" + online.getName() + "&a. The previous state is kept as a snapshot."));
                    plugin.getLogger().warning(sender.getName() + " restored " + label + " for " + online.getName());
                } catch (CodecException e) {
                    sender.sendMessage(plugin.messages().text("&cRestore failed: " + e.getMessage()));
                }
            });
        });
    }

    // ---------------------------------------------------------------- shared

    /** Online players first, otherwise the name stored in the database. */
    private UUID resolve(String name) throws SQLException {
        Player online = Bukkit.getPlayerExact(name);
        return online != null ? online.getUniqueId() : store.findUuid(name);
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage(plugin.messages().text("&bInvSYNC &7commands"));
        sender.sendMessage(plugin.messages().text("  &f/invsync status &8- &7connection, ownership, parked saves"));
        sender.sendMessage(plugin.messages().text("  &f/invsync save <player> &8- &7write their data now"));
        sender.sendMessage(plugin.messages().text("  &f/invsync unlock <player> &8- &7release data stuck on a dead server"));
        sender.sendMessage(plugin.messages().text("  &f/invsync snapshots <player> &8- &7list restorable copies"));
        sender.sendMessage(plugin.messages().text("  &f/invsync backups <player> &8- &7list copies on this server's disk"));
        sender.sendMessage(plugin.messages().text("  &f/invsync restore <player> <id|local:id> &8- &7roll back to a copy"));
        sender.sendMessage(plugin.messages().text("  &f/invsync reload &8- &7re-read config.yml"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sender.hasPermission("invsync.admin." + sub) && sub.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    subs.add(sub);
                }
            }
            return subs;
        }
        if (args.length == 2 && !args[0].equalsIgnoreCase("status") && !args[0].equalsIgnoreCase("reload")) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    names.add(player.getName());
                }
            }
            return names;
        }
        return Collections.emptyList();
    }
}
