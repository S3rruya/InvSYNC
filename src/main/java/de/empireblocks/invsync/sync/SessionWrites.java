package de.empireblocks.invsync.sync;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Reserves room for a final handover before admitting the session. */
final class SessionWrites {
    private static final class Slot {
        final UUID owner;
        final UUID lease;
        long latest;
        Runnable pending;
        boolean running;
        boolean finished;
        Slot(UUID owner, UUID lease) { this.owner = owner; this.lease = lease; }
    }

    private final int capacity;
    private final Map<UUID, Slot> slots = new HashMap<>();
    private final ThreadPoolExecutor pool;

    SessionWrites(int workers, int capacity) {
        this.capacity = capacity;
        this.pool = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity), Thread.ofPlatform().daemon().name("InvSYNC-writer-", 1).factory());
    }

    synchronized boolean reserve(UUID owner, UUID lease) {
        if (lease == null || pool.isShutdown() || slots.size() >= capacity) return false;
        return slots.putIfAbsent(lease, new Slot(owner, lease)) == null;
    }

    synchronized void submit(UUID lease, long sequence, boolean last, Runnable save) {
        Slot slot = slots.get(lease);
        if (slot == null) throw new IllegalStateException("Inventory writer admission is missing");
        if (slot.finished || sequence <= slot.latest) return;
        slot.latest = sequence;
        slot.pending = save;
        slot.finished = last;
        if (!slot.running) {
            slot.running = true;
            pool.execute(() -> drain(slot));
        }
    }

    private void drain(Slot slot) {
        try {
            while (true) {
                Runnable save;
                synchronized (this) {
                    save = slot.pending;
                    slot.pending = null;
                    if (save == null) {
                        slot.running = false;
                        if (slot.finished) slots.remove(slot.lease, slot);
                        return;
                    }
                }
                save.run();
            }
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                slot.running = false;
                if (slot.pending != null && !pool.isShutdown()) {
                    slot.running = true;
                    pool.execute(() -> drain(slot));
                } else if (slot.finished) slots.remove(slot.lease, slot);
            }
            throw failure;
        }
    }

    synchronized void abandon(UUID lease) {
        Slot slot = slots.get(lease);
        if (slot == null) return;
        slot.finished = true;
        if (!slot.running) slots.remove(lease);
    }

    synchronized Set<UUID> owners() {
        Set<UUID> result = new HashSet<>();
        for (Slot slot : slots.values()) result.add(slot.owner);
        return result;
    }

    void close() {
        synchronized (this) { pool.shutdown(); }
        boolean interrupted = false;
        for (;;) {
            try {
                if (pool.awaitTermination(5, TimeUnit.SECONDS)) break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
