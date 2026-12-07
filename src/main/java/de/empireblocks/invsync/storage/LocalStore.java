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
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.StandardOpenOption;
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

    private static final int LEGACY_MAGIC = 0x494E5350;
    private static final int PENDING_MAGIC = 0x494E5332;
    private static final int MAX_PAYLOAD = 0xFFFFFF; // MySQL MEDIUMBLOB
    private static final int LOCAL_BACKUPS_KEPT = 10;

    public record Pending(Path file, UUID uuid, String name, int dataVersion, PlayerStore.WriteTicket ticket, byte[] payload) {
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

    public void queuePending(UUID uuid, String name, int dataVersion, PlayerStore.WriteTicket ticket, byte[] payload)
            throws IOException {
        if (payload.length > MAX_PAYLOAD) {
            throw new IOException("Inventory exceeds maximum SQL payload");
        }
        Path temporary = Files.createTempFile(pendingDir, uuid + "-", ".tmp");
        Path target = temporary.resolveSibling(temporary.getFileName().toString().replace(".tmp", ".pending"));
        try {
            try (FileOutputStream file = new FileOutputStream(temporary.toFile());
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {
                out.writeInt(PENDING_MAGIC);
                out.writeUTF(uuid.toString());
                out.writeUTF(name == null ? "" : name);
                out.writeInt(dataVersion);
                out.writeLong(ticket.lease().getMostSignificantBits());
                out.writeLong(ticket.lease().getLeastSignificantBits());
                out.writeLong(ticket.sequence());
                out.writeBoolean(ticket.release());
                out.writeInt(payload.length);
                out.write(payload);
                out.flush();
                file.getFD().sync();
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Only the current file's payload is resident during recovery. */
    public DirectoryStream<Path> pendingFiles() throws IOException {
        return Files.newDirectoryStream(pendingDir, "*.pending");
    }

    public static final class InvalidPending extends IOException {
        public InvalidPending(String message) { super(message); }
        public InvalidPending(String message, Throwable cause) { super(message, cause); }
    }

    public static UUID pendingOwner(Path file) throws IOException {
        String name = file.getFileName().toString();
        if (name.length() >= 37 && (name.charAt(36) == '-' || name.substring(36).equals(".pending"))) {
            try {
                UUID id = UUID.fromString(name.substring(0, 36));
                if (id.toString().equalsIgnoreCase(name.substring(0, 36))) return id;
            } catch (IllegalArgumentException ignored) { }
        }
        throw new IOException("Cannot identify the owner of a pending file");
    }

    public void quarantine(Path file) throws IOException {
        Path target = file.resolveSibling(file.getFileName() + ".quarantined");
        if (Files.exists(target)) target = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".quarantined");
        Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
    }

    public Pending readPending(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            int magic = in.readInt();
            if (magic != PENDING_MAGIC && magic != LEGACY_MAGIC) {
                throw new InvalidPending("Unknown pending format in " + file.getFileName());
            }
            UUID uuid = UUID.fromString(in.readUTF());
            if (!uuid.equals(pendingOwner(file))) throw new InvalidPending("Pending owner does not match its filename");
            String name = in.readUTF();
            int dataVersion = in.readInt();
            PlayerStore.WriteTicket ticket = null;
            if (magic == PENDING_MAGIC) {
                UUID lease = new UUID(in.readLong(), in.readLong());
                ticket = new PlayerStore.WriteTicket(lease, in.readLong(), in.readBoolean());
            }
            int size = in.readInt();
            if (size < 0 || size > MAX_PAYLOAD || size > Files.size(file)) {
                throw new InvalidPending("Invalid pending payload size");
            }
            byte[] payload = new byte[size];
            in.readFully(payload);
            if (in.read() != -1) {
                throw new InvalidPending("Trailing data in pending inventory");
            }
            return new Pending(file, uuid, name.isEmpty() ? null : name, dataVersion, ticket, payload);
        } catch (IllegalArgumentException | java.io.EOFException | java.io.UTFDataFormatException e) {
            throw new InvalidPending("Invalid pending record in " + file.getFileName(), e);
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
        long id = System.currentTimeMillis();
        for (;;) {
            Path target = backupDir.resolve(uuid + "-" + id + "-" + reason + ".snapshot");
            try {
                Files.write(target, payload, StandardOpenOption.CREATE_NEW);
                break;
            } catch (java.nio.file.FileAlreadyExistsException collision) {
                id++;
            }
        }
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
        return name.endsWith("-legacy.snapshot") || name.endsWith("-refused.snapshot")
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
