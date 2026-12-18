package dev.prodrescue.java21;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Runnable Java 21 memory, collections, and domain modeling demos referenced in
 * topics/01-jvm-memory-and-gc.md and topics/03-collections-streams-and-performance.md.
 */
public final class MemoryAndCollectionsDemos {

    private MemoryAndCollectionsDemos() {
    }

    /**
     * Thread-safe bounded LRU cache backed by an access-ordered LinkedHashMap.
     * Prevents unbounded heap growth when caching keys with high cardinality.
     */
    public static final class BoundedLruCache<K, V> {
        private final int maxEntries;
        private final ReentrantLock lock = new ReentrantLock();
        private final LinkedHashMap<K, V> map;

        public BoundedLruCache(int maxEntries) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries must be positive");
            }
            this.maxEntries = maxEntries;
            this.map = new LinkedHashMap<>(Math.min(maxEntries, 16), 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                    return size() > BoundedLruCache.this.maxEntries;
                }
            };
        }

        public void put(K key, V value) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
            lock.lock();
            try {
                map.put(key, value);
            } finally {
                lock.unlock();
            }
        }

        public Optional<V> get(K key) {
            Objects.requireNonNull(key, "key");
            lock.lock();
            try {
                return Optional.ofNullable(map.get(key));
            } finally {
                lock.unlock();
            }
        }

        public int size() {
            lock.lock();
            try {
                return map.size();
            } finally {
                lock.unlock();
            }
        }

        public int maxEntries() {
            return maxEntries;
        }
    }

    /**
     * Demonstrates ConcurrentHashMap.computeIfAbsent atomicity for per-key loading.
     * The mapping function executes at most once per key even under concurrent callers,
     * provided it does not recursively mutate the same map.
     */
    public static final class AtomicKeyLoader<K, V> {
        private final ConcurrentHashMap<K, V> cache = new ConcurrentHashMap<>();
        private final AtomicInteger loadInvocations = new AtomicInteger();

        public V getOrLoad(K key, Function<K, V> loader) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(loader, "loader");
            return cache.computeIfAbsent(key, k -> {
                loadInvocations.incrementAndGet();
                return Objects.requireNonNull(loader.apply(k), "loader returned null");
            });
        }

        public int loadInvocations() {
            return loadInvocations.get();
        }

        public int size() {
            return cache.size();
        }
    }

    /**
     * Sealed result hierarchy showing exhaustive Java 21 pattern matching without a default branch.
     */
    public sealed interface LookupResult<V> permits LookupResult.Hit, LookupResult.Miss, LookupResult.Error {
        record Hit<V>(V value, boolean fromCache) implements LookupResult<V> {
            public Hit {
                Objects.requireNonNull(value, "value");
            }
        }

        record Miss<V>(String key) implements LookupResult<V> {
            public Miss {
                Objects.requireNonNull(key, "key");
            }
        }

        record Error<V>(String key, String reason) implements LookupResult<V> {
            public Error {
                Objects.requireNonNull(key, "key");
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    public static String describeResult(LookupResult<?> result) {
        Objects.requireNonNull(result, "result");
        return switch (result) {
            case LookupResult.Hit<?> hit when hit.fromCache() -> "CACHE_HIT:" + hit.value();
            case LookupResult.Hit<?> hit -> "ORIGIN_HIT:" + hit.value();
            case LookupResult.Miss<?> miss -> "MISS:" + miss.key();
            case LookupResult.Error<?> error -> "ERROR:" + error.key() + ":" + error.reason();
        };
    }

    /**
     * Immutable Java 21 record with defensive copy in its compact constructor.
     * Callers cannot mutate the underlying list after construction.
     */
    public record ImmutableOrderEvent(String orderId, String tenantId, List<String> itemIds) {
        public ImmutableOrderEvent {
            if (orderId == null || orderId.isBlank()) {
                throw new IllegalArgumentException("orderId must not be blank");
            }
            if (tenantId == null || tenantId.isBlank()) {
                throw new IllegalArgumentException("tenantId must not be blank");
            }
            Objects.requireNonNull(itemIds, "itemIds");
            if (itemIds.isEmpty()) {
                throw new IllegalArgumentException("itemIds must not be empty");
            }
            itemIds = List.copyOf(itemIds);
        }
    }

    /**
     * Key with a deliberately colliding hashCode() that still implements Comparable so Java 8+
     * HashMap can treeify the bucket into a balanced red-black tree once the threshold is reached.
     */
    public record CollidingComparableKey(int id) implements Comparable<CollidingComparableKey> {
        @Override
        public int hashCode() {
            return 42;
        }

        @Override
        public int compareTo(CollidingComparableKey other) {
            return Integer.compare(this.id, other.id);
        }
    }
}
