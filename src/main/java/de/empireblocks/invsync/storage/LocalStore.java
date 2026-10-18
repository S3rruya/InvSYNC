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

package de.empireblocks.invsync.storage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Disk safety net.
 * <p>
 * Saves that cannot reach the database are parked in pending/ and retried.
 * Local state is copied into backups/ before remote data overwrites it.
 */
public final class LocalStore {

    private static final int PENDING_MAGIC = 0x494E5350;
    private static final int LOCAL_BACKUPS_KEPT = 10;

    public record Pending(Path file, UUID uuid, String name, int dataVersion, byte[] payload) {
    }

    private final Path pendingDir;
    private final Path backupDir;

    public LocalStore(File dataFolder) throws IOException {
        this.pendingDir = dataFolder.toPath().resolve("pending");
        this.backupDir = dataFolder.toPath().resolve("backups");
        Files.createDirectories(pendingDir);
        Files.createDirectories(backupDir);
    }

    // -------------------------------------------------------------- pending

    public void queuePending(UUID uuid, String name, int dataVersion, byte[] payload) throws IOException {
        Path target = pendingDir.resolve(uuid + "-" + System.currentTimeMillis() + ".pending");
        Path temporary = Path.of(target + ".tmp");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(temporary))) {
            out.writeInt(PENDING_MAGIC);
            out.writeUTF(uuid.toString());
            out.writeUTF(name == null ? "" : name);
            out.writeInt(dataVersion);
            out.writeInt(payload.length);
            out.write(payload);
        }
        // Rename after a complete write: a half written file must never be replayed.
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
    }

    public List<Pending> listPending() {
        List<Pending> entries = new ArrayList<>();
        File[] files = pendingDir.toFile().listFiles((dir, name) -> name.endsWith(".pending"));
        if (files == null) {
            return entries;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File file : files) {
            try (DataInputStream in = new DataInputStream(Files.newInputStream(file.toPath()))) {
                if (in.readInt() != PENDING_MAGIC) {
                    continue;
                }
                UUID uuid = UUID.fromString(in.readUTF());
                String name = in.readUTF();
                int dataVersion = in.readInt();
                int length = in.readInt();
                byte[] payload = in.readNBytes(length);
                if (payload.length != length) {
                    continue;
                }
                entries.add(new Pending(file.toPath(), uuid, name.isEmpty() ? null : name, dataVersion, payload));
            } catch (IOException | RuntimeException ignored) {
                // Unreadable entry, leave the file in place for inspection.
            }
        }
        return entries;
    }

    public void removePending(Pending pending) {
        try {
            Files.deleteIfExists(pending.file());
        } catch (IOException ignored) {
            // Retried next round, a duplicate write is harmless.
        }
    }

    public int pendingCount() {
        File[] files = pendingDir.toFile().listFiles((dir, name) -> name.endsWith(".pending"));
        return files == null ? 0 : files.length;
    }

    /** Players with a parked save. Read from the file names, the payloads stay on disk. */
    public Set<UUID> pendingUuids() {
        Set<UUID> uuids = new HashSet<>();
        File[] files = pendingDir.toFile().listFiles((dir, name) -> name.endsWith(".pending"));
        if (files == null) {
            return uuids;
        }
        for (File file : files) {
            try {
                uuids.add(UUID.fromString(file.getName().substring(0, 36)));
            } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // Not one of ours.
            }
        }
        return uuids;
    }

    // -------------------------------------------------------------- backups

    public void writeBackup(UUID uuid, byte[] payload, String reason) throws IOException {
        Path target = backupDir.resolve(uuid + "-" + System.currentTimeMillis() + "-" + reason + ".snapshot");
        Files.write(target, payload);
        prune(uuid);
    }

    /** Local copies of a player, newest first. */
    public List<Path> listBackups(UUID uuid) {
        File[] files = backupDir.toFile().listFiles(
                (dir, name) -> name.startsWith(uuid.toString()) && name.endsWith(".snapshot"));
        if (files == null) {
            return List.of();
        }
        Arrays.sort(files, Comparator.comparing(File::getName).reversed());
        List<Path> paths = new ArrayList<>();
        for (File file : files) {
            paths.add(file.toPath());
        }
        return paths;
    }

    public byte[] readBackup(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    /**
     * Copies of saves the database refused are the only place that session still
     * exists, so they never rotate out. Only the routine copies are pruned.
     */
    private static boolean isKeptForever(String name) {
        return name.endsWith("-refused.snapshot")
                || name.endsWith("-unreadable.snapshot")
                || name.endsWith("-superseded.snapshot");
    }

    private void prune(UUID uuid) {
        File[] files = backupDir.toFile().listFiles(
                (dir, name) -> name.startsWith(uuid.toString()) && !isKeptForever(name));
        if (files == null || files.length <= LOCAL_BACKUPS_KEPT) {
            return;
        }
        Arrays.sort(files, Comparator.comparing(File::getName).reversed());
        for (int i = LOCAL_BACKUPS_KEPT; i < files.length; i++) {
            if (!files[i].delete()) {
                return;
            }
        }
    }
}
