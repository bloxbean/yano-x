package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * A node-local, byte-bounded LRU of committed MPF trie nodes that lives across blocks, read through by every trie the
 * MPF backend opens over its durable node store.
 *
 * <p>CCL stores an MPF node under its commitment, a Blake2b-256 hash that binds the node's content, and never rewrites
 * or deletes a node it wrote; only the backend's reachability pruning deletes nodes. So the bytes of a key never change
 * while it is stored, and a cached copy needs no invalidation on commit. The cache keeps that true by construction:</p>
 * <ul>
 *   <li>it is filled only with what the durable store returned for the exact key asked for, or, through
 *   {@link #admitCommitted}, with nodes a block wrote, after the block's batch is durable;</li>
 *   <li>it never caches an absence, so a node written later is always seen;</li>
 *   <li>it is read-only: a candidate's new nodes stay in the candidate's overlay above it and never reach it;</li>
 *   <li>every read returns a copy, so no caller can change a cached node;</li>
 *   <li>{@link #clear} (after a prune that deleted nodes) also drops any fill whose durable read started before it.</li>
 * </ul>
 * <p>Thread-safe: segments are locked independently, and counters are adders. The bound counts each entry's key and
 * value bytes plus {@link #ENTRY_OVERHEAD_BYTES}; {@code 0} disables the cache and every read goes to the store.</p>
 */
final class MpfNodeCache implements NodeStore {
    /** Default bound, node-local ({@code state.mpf-node-cache.max-bytes}). */
    static final long DEFAULT_MAX_BYTES = 256L * 1024 * 1024;
    /** Estimated heap per entry beyond its key and value bytes: map entry, key object, two array headers. */
    static final int ENTRY_OVERHEAD_BYTES = 96;
    private static final int SEGMENTS = 64;
    private static final MethodHandle CONCURRENT_READS = concurrentReadsHandle();

    private final NodeStore durable;
    private final Segment[] segments = new Segment[SEGMENTS];
    private volatile long maxBytes;
    /** Bumped by {@link #clear}; a fill admits its node only if no clear happened since its durable read began. */
    private final AtomicLong epoch = new AtomicLong();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final LongAdder admitted = new LongAdder();
    private final LongAdder clears = new LongAdder();

    /** The node-local chain setting that bounds the cache, in bytes. */
    static final String MAX_BYTES_SETTING = "state.mpf-node-cache.max-bytes";

    /** The configured bound: {@link #DEFAULT_MAX_BYTES} when unset; a malformed or negative value fails startup. */
    static long maxBytes(Map<String, String> settings) {
        String configured = settings.get(MAX_BYTES_SETTING);
        if (configured == null || configured.isBlank()) {
            return DEFAULT_MAX_BYTES;
        }
        long value;
        try {
            value = Long.parseLong(configured.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException(MAX_BYTES_SETTING + " must be a whole number of bytes: " + configured);
        }
        if (value < 0) {
            throw new IllegalArgumentException(MAX_BYTES_SETTING + " must not be negative: " + configured);
        }
        return value;
    }

    MpfNodeCache(NodeStore durable, long maxBytes) {
        this.durable = Objects.requireNonNull(durable, "durable");
        for (int i = 0; i < SEGMENTS; i++) {
            segments[i] = new Segment();
        }
        resize(maxBytes);
    }

    /** Changes the bound, evicting at once down to it; {@code 0} disables and empties the cache. */
    void resize(long maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("MPF node cache bound must not be negative: " + maxBytes);
        }
        this.maxBytes = maxBytes;
        long budget = segmentBudget();
        for (Segment segment : segments) {
            synchronized (segment) {
                segment.evictTo(budget);
            }
        }
    }

    long maxBytes() {
        return maxBytes;
    }

    @Override
    public byte[] get(byte[] hash) {
        Objects.requireNonNull(hash, "hash");
        if (maxBytes == 0) {
            misses.increment(); // disabled: every read is a store read
            return durable.get(hash);
        }
        Key key = new Key(hash);
        Segment segment = segment(key);
        byte[] cached;
        synchronized (segment) {
            cached = segment.map.get(key);
        }
        if (cached != null) {
            hits.increment();
            return cached.clone();
        }
        misses.increment();
        long startedAt = epoch.get();
        byte[] value = durable.get(hash);
        if (value != null) {
            admit(key, value.clone(), startedAt);
        }
        return value;
    }

    /**
     * Admits the nodes a block wrote, once its batch is durable: the exact bytes now stored under each key. Called by
     * the committing thread while it still holds the backend's read lock, so no prune runs in between.
     */
    void admitCommitted(byte[] hash, byte[] value) {
        if (maxBytes == 0) {
            return;
        }
        admit(new Key(hash), value.clone(), epoch.get());
    }

    private void admit(Key key, byte[] value, long startedAt) {
        long budget = segmentBudget();
        long weight = weight(key, value);
        if (weight > budget) {
            return;
        }
        Segment segment = segment(key);
        synchronized (segment) {
            // Under the segment lock: a clear takes every segment lock after bumping the epoch, so either it sees
            // this entry and drops it, or this check sees its epoch.
            if (epoch.get() != startedAt) {
                return;
            }
            byte[] previous = segment.map.put(key, value);
            segment.bytes += weight;
            if (previous != null) {
                segment.bytes -= weight(key, previous);
            }
            admitted.increment();
            segment.evictTo(budget);
        }
    }

    /** Drops every entry, and every fill whose durable read began before this call. */
    void clear() {
        epoch.incrementAndGet();
        for (Segment segment : segments) {
            synchronized (segment) {
                segment.map.clear();
                segment.bytes = 0;
            }
        }
        clears.increment();
    }

    /** The cache is read-only: a trie over it must never write, and a candidate writes into its own overlay. */
    @Override
    public void put(byte[] hash, byte[] nodeBytes) {
        throw new UnsupportedOperationException("the MPF node cache is read-only");
    }

    @Override
    public void delete(byte[] hash) {
        throw new UnsupportedOperationException("the MPF node cache is read-only");
    }

    /**
     * CCL's concurrent-read capability ({@code NodeStore#supportsConcurrentReads}, from cardano-client-lib 0.8.0-pre9),
     * answered by the durable store: the cache itself is safe for concurrent reads. Not annotated, so this compiles
     * against a CCL that does not declare it; there it is {@code false}, as CCL's own default.
     */
    public boolean supportsConcurrentReads() {
        if (CONCURRENT_READS == null) {
            return false;
        }
        try {
            return (boolean) CONCURRENT_READS.invoke(durable);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static MethodHandle concurrentReadsHandle() {
        try {
            return MethodHandles.publicLookup().findVirtual(NodeStore.class, "supportsConcurrentReads",
                    MethodType.methodType(boolean.class));
        } catch (NoSuchMethodException | IllegalAccessException absent) {
            return null;
        }
    }

    /** Whether {@code hash} is cached now; tests and diagnostics only. */
    boolean contains(byte[] hash) {
        Key key = new Key(hash);
        Segment segment = segment(key);
        synchronized (segment) {
            return segment.map.containsKey(key);
        }
    }

    /** Every cached entry, copied; tests only. */
    Map<byte[], byte[]> entries() {
        Map<byte[], byte[]> copy = new LinkedHashMap<>();
        for (Segment segment : segments) {
            synchronized (segment) {
                segment.map.forEach((key, value) -> copy.put(key.bytes.clone(), value.clone()));
            }
        }
        return copy;
    }

    Stats stats() {
        long bytes = 0;
        long entries = 0;
        for (Segment segment : segments) {
            synchronized (segment) {
                bytes += segment.bytes;
                entries += segment.map.size();
            }
        }
        return new Stats(maxBytes, bytes, entries, hits.sum(), misses.sum(), evictions.sum(), admitted.sum(),
                clears.sum());
    }

    /** Counters since the store opened: reads answered and missed, entries admitted and evicted, and clears. */
    record Stats(long maxBytes, long bytes, long entries, long hits, long misses, long evictions, long admitted,
                 long clears) {
        double hitRate() {
            long reads = hits + misses;
            return reads == 0 ? 0 : (double) hits / reads;
        }

        Map<String, Object> toStatus() {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("enabled", maxBytes > 0);
            status.put("maxBytes", maxBytes);
            status.put("bytes", bytes);
            status.put("entries", entries);
            status.put("hits", hits);
            status.put("misses", misses);
            status.put("hitRate", Math.round(hitRate() * 10_000) / 10_000.0);
            status.put("evictions", evictions);
            status.put("admitted", admitted);
            status.put("clears", clears);
            return status;
        }
    }

    private long segmentBudget() {
        return maxBytes / SEGMENTS;
    }

    private Segment segment(Key key) {
        return segments[Math.floorMod(key.hashCode, SEGMENTS)];
    }

    private static long weight(Key key, byte[] value) {
        return (long) key.bytes.length + value.length + ENTRY_OVERHEAD_BYTES;
    }

    /** One independently locked LRU; guarded by its own monitor. */
    private final class Segment {
        private final LinkedHashMap<Key, byte[]> map = new LinkedHashMap<>(256, 0.75f, true);
        private long bytes;

        private void evictTo(long budget) {
            Iterator<Map.Entry<Key, byte[]>> eldest = map.entrySet().iterator();
            while (bytes > budget && eldest.hasNext()) {
                Map.Entry<Key, byte[]> entry = eldest.next();
                bytes -= weight(entry.getKey(), entry.getValue());
                eldest.remove();
                evictions.increment();
            }
        }
    }

    /** A node hash, compared by every byte. */
    private static final class Key {
        private final byte[] bytes;
        private final int hashCode;

        private Key(byte[] bytes) {
            this.bytes = bytes.clone();
            this.hashCode = Arrays.hashCode(this.bytes);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Arrays.equals(bytes, key.bytes);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }
}
