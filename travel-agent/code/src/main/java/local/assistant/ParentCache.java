package local.assistant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisException;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/** Read-through cache for parent text only. No questions, generated responses or search results are cached. */
final class ParentCache implements AutoCloseable {
    static final int TTL_SECONDS = 30;
    private static final Logger log = LoggerFactory.getLogger(ParentCache.class);

    // null means "no cached value"; "" means "confirmed missing at the store".
    interface Shared extends AutoCloseable {
        String name();
        String get(String key);
        void put(String key, String value);
        void evict(List<String> keys);
        default void close() {}
    }

    static final class Local implements Shared {
        private record Value(String text, long written) {}
        private final LinkedHashMap<String, Value> values = new LinkedHashMap<>(64, .75f, true);
        private final LongSupplier nanos;

        Local() { this(System::nanoTime); }
        Local(LongSupplier nanos) { this.nanos = nanos; }
        public String name() { return "memory"; }

        public synchronized String get(String key) {
            var value = values.get(key);
            if (value == null) return null;
            if (nanos.getAsLong() - value.written >= Duration.ofSeconds(TTL_SECONDS).toNanos()) {
                values.remove(key);
                return null;
            }
            return value.text;
        }

        public synchronized void put(String key, String text) {
            values.put(key, new Value(text, nanos.getAsLong()));
            if (values.size() > 512) values.pollFirstEntry();
        }

        public synchronized void evict(List<String> keys) { keys.forEach(values::remove); }
    }

    static final class Redis implements Shared {
        private final JedisPooled redis;

        Redis(int port, String password) {
            var config = DefaultJedisClientConfig.builder().connectionTimeoutMillis(300).socketTimeoutMillis(400);
            if (!password.isEmpty()) config.password(password);
            redis = new JedisPooled(new HostAndPort("127.0.0.1", port), config.build());
        }

        public String name() { return "redis"; }
        public String get(String key) { return redis.get(key); }
        public void put(String key, String value) { redis.setex(key, TTL_SECONDS, value); }
        public void evict(List<String> keys) {
            if (!keys.isEmpty()) redis.del(keys.toArray(String[]::new));
        }
        public void close() { redis.close(); }
    }

    record Read(String value, String layer) {}
    private final Shared shared;
    private final SegmentStore store;
    private final ReentrantLock[] locks = new ReentrantLock[64];

    ParentCache(Shared shared, SegmentStore store) {
        this.shared = shared;
        this.store = store;
        Arrays.setAll(locks, i -> new ReentrantLock());
    }

    void evict(KnowledgeBase.Doc doc, List<Segments.Parent> parents) {
        try {
            shared.evict(parents.stream().map(p -> p.key(doc)).toList());
        } catch (JedisException e) {
            // New revisions have different keys. Expiry removes the unreachable entries.
            log.warn("Redis eviction unavailable. Superseded entries expire within {}s.", TTL_SECONDS);
        }
    }

    public void close() { shared.close(); }
    String name() { return shared.name(); }

    // Never reuse this map across calls, including calls on the same worker thread.
    final class Lookup {
        private final Map<String, String> l1 = new HashMap<>();
        int l1Hits, l2Hits, l3Reads, missing;
        boolean unavailable;

        Read read(KnowledgeBase.Doc doc, Segments.Parent parent) throws IOException {
            String key = parent.key(doc);
            String text = l1.get(key);
            if (text != null) {
                l1Hits++;
                return new Read(text, "L1");
            }
            // Serialize only competing cold loads in this process, not all search requests.
            var lock = locks[Math.floorMod(key.hashCode(), locks.length)];
            lock.lock();
            try {
                if (!unavailable) {
                    try {
                        text = shared.get(key);
                    } catch (JedisException e) {
                        unavailable = true;
                    }
                }
                String layer;
                if (text != null) {
                    layer = "L2";
                    l2Hits++;
                } else {
                    layer = "L3";
                    l3Reads++;
                    text = Objects.requireNonNullElse(store.read(doc, parent), "");
                    if (!unavailable) {
                        try {
                            shared.put(key, text);
                        } catch (JedisException e) {
                            unavailable = true;
                        }
                    }
                }
                l1.put(key, text);
                if (text.isEmpty()) missing++;
                return new Read(text, layer);
            } finally {
                lock.unlock();
            }
        }
    }
}
