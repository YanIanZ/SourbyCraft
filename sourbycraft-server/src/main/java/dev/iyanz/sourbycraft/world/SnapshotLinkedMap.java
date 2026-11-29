package dev.iyanz.sourbycraft.world;

import java.util.AbstractMap;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * An insertion-ordered map that is written rarely, from several threads, and read all the time.
 *
 * <p>It backs {@code CraftServer#worlds}. Worlds are added on the thread that creates them and
 * removed on the world's shutdown thread, while plugins and the server read the map from every
 * thread. A plain {@link LinkedHashMap} is not safe under that use. On a live island server
 * (29 Nov 2026, 243 island world loads and 169 unloads in about an hour)
 * {@code Bukkit.getWorlds()} began to carry a {@code null} and kept it for the rest of the run;
 * a colliding add and remove that left the map's size ahead of its entries explains it (not
 * reproduced).
 *
 * <p>Every write copies the map under one lock and publishes the copy; readers never lock. A view
 * ({@link #values()}, {@link #keySet()}, {@link #entrySet()}) is the map as it was when the view
 * was asked for: it never changes under an iteration, never holds a {@code null}, and is
 * read-only. Remove through the map, not through a view or its iterator.
 *
 * <p>Insertion order is kept, so the first world stays first. Null keys and null values are
 * refused at the write.
 */
public final class SnapshotLinkedMap<K, V> extends AbstractMap<K, V> {
    private final Object writeLock = new Object();
    private volatile Map<K, V> snapshot = Collections.emptyMap();

    private void publish(final LinkedHashMap<K, V> next) {
        this.snapshot = Collections.unmodifiableMap(next);
    }

    @Override public int size() { return this.snapshot.size(); }
    @Override public boolean isEmpty() { return this.snapshot.isEmpty(); }
    @Override public boolean containsKey(final Object key) { return key != null && this.snapshot.containsKey(key); }
    @Override public boolean containsValue(final Object value) { return value != null && this.snapshot.containsValue(value); }
    @Override public V get(final Object key) { return key == null ? null : this.snapshot.get(key); }
    @Override public Set<K> keySet() { return this.snapshot.keySet(); }
    @Override public Collection<V> values() { return this.snapshot.values(); }
    @Override public Set<Map.Entry<K, V>> entrySet() { return this.snapshot.entrySet(); }
    @Override public void forEach(final BiConsumer<? super K, ? super V> action) { this.snapshot.forEach(action); }

    @Override
    public V put(final K key, final V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        synchronized (this.writeLock) {
            final LinkedHashMap<K, V> next = new LinkedHashMap<>(this.snapshot);
            final V previous = next.put(key, value);
            publish(next);
            return previous;
        }
    }

    @Override
    public void putAll(final Map<? extends K, ? extends V> entries) {
        synchronized (this.writeLock) {
            final LinkedHashMap<K, V> next = new LinkedHashMap<>(this.snapshot);
            entries.forEach((key, value) ->
                next.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value")));
            publish(next);
        }
    }

    @Override
    public V remove(final Object key) {
        if (key == null) return null;
        synchronized (this.writeLock) {
            if (!this.snapshot.containsKey(key)) return null;
            final LinkedHashMap<K, V> next = new LinkedHashMap<>(this.snapshot);
            final V previous = next.remove(key);
            publish(next);
            return previous;
        }
    }

    @Override
    public boolean remove(final Object key, final Object value) {
        if (key == null || value == null) return false;
        synchronized (this.writeLock) {
            if (!value.equals(this.snapshot.get(key))) return false;
            final LinkedHashMap<K, V> next = new LinkedHashMap<>(this.snapshot);
            next.remove(key);
            publish(next);
            return true;
        }
    }

    @Override
    public void clear() {
        synchronized (this.writeLock) {
            this.snapshot = Collections.emptyMap();
        }
    }

    @Override
    public V putIfAbsent(final K key, final V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        synchronized (this.writeLock) {
            final V present = this.snapshot.get(key);
            return present != null ? present : put(key, value);
        }
    }

    @Override
    public V replace(final K key, final V value) {
        Objects.requireNonNull(value, "value");
        synchronized (this.writeLock) {
            return this.snapshot.containsKey(key) ? put(key, value) : null;
        }
    }

    @Override
    public boolean replace(final K key, final V expected, final V value) {
        Objects.requireNonNull(value, "value");
        synchronized (this.writeLock) {
            if (expected == null || !expected.equals(this.snapshot.get(key))) return false;
            put(key, value);
            return true;
        }
    }

    @Override
    public void replaceAll(final BiFunction<? super K, ? super V, ? extends V> function) {
        synchronized (this.writeLock) {
            final LinkedHashMap<K, V> next = new LinkedHashMap<>(this.snapshot);
            next.replaceAll((key, value) -> Objects.requireNonNull(function.apply(key, value), "value"));
            publish(next);
        }
    }

    @Override
    public V computeIfAbsent(final K key, final Function<? super K, ? extends V> function) {
        Objects.requireNonNull(key, "key");
        synchronized (this.writeLock) {
            final V present = this.snapshot.get(key);
            if (present != null) return present;
            final V created = function.apply(key);
            if (created != null) put(key, created);
            return created;
        }
    }

    @Override
    public V computeIfPresent(final K key, final BiFunction<? super K, ? super V, ? extends V> function) {
        synchronized (this.writeLock) {
            final V present = get(key);
            if (present == null) return null;
            final V updated = function.apply(key, present);
            if (updated == null) remove(key); else put(key, updated);
            return updated;
        }
    }

    @Override
    public V compute(final K key, final BiFunction<? super K, ? super V, ? extends V> function) {
        Objects.requireNonNull(key, "key");
        synchronized (this.writeLock) {
            final V updated = function.apply(key, this.snapshot.get(key));
            if (updated == null) remove(key); else put(key, updated);
            return updated;
        }
    }

    @Override
    public V merge(final K key, final V value, final BiFunction<? super V, ? super V, ? extends V> function) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        synchronized (this.writeLock) {
            final V present = this.snapshot.get(key);
            final V updated = present == null ? value : function.apply(present, value);
            if (updated == null) remove(key); else put(key, updated);
            return updated;
        }
    }
}
