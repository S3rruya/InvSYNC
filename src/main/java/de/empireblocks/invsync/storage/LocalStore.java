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
import java.util.List;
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

    // -------------------------------------------------------------- backups

    public void writeBackup(UUID uuid, byte[] payload, String reason) throws IOException {
        Path target = backupDir.resolve(uuid + "-" + System.currentTimeMillis() + "-" + reason + ".snapshot");
        Files.write(target, payload);
        prune(uuid);
    }

    private void prune(UUID uuid) {
        File[] files = backupDir.toFile().listFiles((dir, name) -> name.startsWith(uuid.toString()));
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
