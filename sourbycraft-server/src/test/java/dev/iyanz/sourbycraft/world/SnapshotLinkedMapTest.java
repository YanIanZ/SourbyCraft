package dev.iyanz.sourbycraft.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The map behind {@code CraftServer#worlds}: order, the read-only snapshot views, and the case that
 * broke the plain {@code LinkedHashMap} it replaces, one thread adding while another removes.
 */
class SnapshotLinkedMapTest {

    @Test
    void keepsInsertionOrderSoTheFirstWorldStaysFirst() {
        final Map<String, String> map = new SnapshotLinkedMap<>();
        map.put("world", "overworld");
        map.put("world_nether", "nether");
        map.put("ssb_a", "island");
        map.remove("world_nether");
        map.put("world_nether", "nether again");

        assertEquals(List.of("world", "ssb_a", "world_nether"), new ArrayList<>(map.keySet()));
        assertEquals("overworld", new ArrayList<>(map.values()).get(0));
    }

    @Test
    void aViewIsTheMapAsItWasWhenAskedFor() {
        final Map<String, String> map = new SnapshotLinkedMap<>();
        map.put("a", "1");
        final Collection<String> before = map.values();
        final Iterator<String> iterating = before.iterator();

        map.put("b", "2");
        map.remove("a");

        assertEquals(List.of("1"), new ArrayList<>(before));
        assertEquals("1", iterating.next());
        assertEquals(List.of("2"), new ArrayList<>(map.values()));
    }

    @Test
    void viewsAreReadOnly() {
        final Map<String, String> map = new SnapshotLinkedMap<>();
        map.put("a", "1");

        assertThrows(UnsupportedOperationException.class, () -> map.values().remove("1"));
        assertThrows(UnsupportedOperationException.class, () -> map.keySet().clear());
        final Iterator<Map.Entry<String, String>> entries = map.entrySet().iterator();
        entries.next();
        assertThrows(UnsupportedOperationException.class, entries::remove);
        assertEquals(1, map.size());
    }

    @Test
    void nullsAreRefusedAtTheWrite() {
        final Map<String, String> map = new SnapshotLinkedMap<>();

        assertThrows(NullPointerException.class, () -> map.put("a", null));
        assertThrows(NullPointerException.class, () -> map.put(null, "1"));
        assertTrue(map.isEmpty());
        assertNull(map.get(null));
        assertFalse(map.containsKey(null));
        assertNull(map.remove(null));
    }

    @Test
    void removeAndTheConditionalWritesBehaveLikeAMap() {
        final Map<String, String> map = new SnapshotLinkedMap<>();
        assertNull(map.put("a", "1"));
        assertEquals("1", map.put("a", "2"));
        assertEquals("2", map.putIfAbsent("a", "3"));
        assertNull(map.putIfAbsent("b", "1"));
        assertEquals("1", map.computeIfAbsent("b", key -> "9"));
        assertEquals("c!", map.computeIfAbsent("c", key -> key + "!"));
        assertFalse(map.remove("a", "nope"));
        assertTrue(map.remove("a", "2"));
        assertNull(map.remove("missing"));
        assertEquals("1", map.remove("b"));
        assertEquals(List.of("c"), new ArrayList<>(map.keySet()));

        map.clear();
        assertTrue(map.isEmpty());
        assertEquals(0, map.values().size());
    }

    /**
     * Worlds load on one thread and unload on another while everything else reads the list. With a
     * plain map this left a permanent null in the copied list; here every copy must be free of
     * nulls and the final size must be exact.
     */
    @Test
    void addingAndRemovingFromTwoThreadsNeverShowsANullAndLosesNothing() throws Exception {
        final Map<String, String> map = new SnapshotLinkedMap<>();
        map.put("world", "kept");
        final int rounds = 20_000;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicBoolean writing = new AtomicBoolean(true);
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        final Thread adder = new Thread(() -> {
            await(start);
            for (int i = 0; i < rounds; i++) map.put("island-" + i, "loaded");
        });
        final Thread remover = new Thread(() -> {
            await(start);
            int removed = 0;
            while (removed < rounds) {
                if (map.remove("island-" + removed) != null) removed++;
                else Thread.onSpinWait();
            }
        });
        final Thread reader = new Thread(() -> {
            await(start);
            try {
                while (writing.get()) {
                    final List<String> copy = new ArrayList<>(map.values());
                    for (final String value : copy) assertNotNull(value, "a copied world list held a null");
                    assertEquals("kept", copy.get(0));
                }
            } catch (final Throwable caught) {
                failure.set(caught);
            }
        });

        adder.start();
        remover.start();
        reader.start();
        start.countDown();
        adder.join(TimeUnit.SECONDS.toMillis(60));
        remover.join(TimeUnit.SECONDS.toMillis(60));
        writing.set(false);
        reader.join(TimeUnit.SECONDS.toMillis(60));

        assertFalse(adder.isAlive() || remover.isAlive() || reader.isAlive(), "a thread did not finish");
        assertNull(failure.get(), () -> "reader failed: " + failure.get());
        assertEquals(List.of("kept"), new ArrayList<>(map.values()));
        assertEquals(1, map.size());
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
