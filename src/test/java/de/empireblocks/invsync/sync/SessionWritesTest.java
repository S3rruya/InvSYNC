package de.empireblocks.invsync.sync;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class SessionWritesTest {
    @Test void aBusyWorkerCoalescesAutosavesAndPreservesTheFinalHandover() throws Exception {
        SessionWrites queue = new SessionWrites(1, 2);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        CountDownLatch started = new CountDownLatch(1), go = new CountDownLatch(1);
        List<String> done = new CopyOnWriteArrayList<>();
        assertTrue(queue.reserve(a, a)); assertTrue(queue.reserve(b, b));
        try {
            queue.submit(a, 1, false, () -> {
                started.countDown();
                try { if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("drain timed out"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                done.add("initial");
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            for (int i=2; i<1024; i++) queue.submit(a, i, false, () -> done.add("obsolete"));
            queue.submit(a, 1024, true, () -> done.add("last A"));
            queue.submit(b, 1, true, () -> done.add("last B"));
            assertFalse(queue.reserve(c, c));
            assertTrue(done.isEmpty());
            assertEquals(2, queue.owners().size());
        } finally {
            go.countDown();
            queue.close();
        }
        assertEquals(List.of("initial","last A","last B"),done);
        assertTrue(queue.owners().isEmpty());
    }
    @Test void aRetiredLoginReleasesItsReservation() {
        SessionWrites queue = new SessionWrites(1, 1);
        UUID id = UUID.randomUUID();
        try {
            assertTrue(queue.reserve(id,id));
            queue.abandon(id);
            assertTrue(queue.reserve(id,UUID.randomUUID()));
        } finally { queue.close(); }
    }
}
