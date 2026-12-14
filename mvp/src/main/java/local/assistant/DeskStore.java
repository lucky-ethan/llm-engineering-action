package local.assistant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.Function;

/** Relational state is authoritative. Redis only caches versioned snapshots. */
@Component
final class DeskStore implements AutoCloseable {
    static final String OWNER = "00000000000000000000000000000001";
    static String id() { return UUID.randomUUID().toString().replace("-", ""); }
    static long now() { return System.currentTimeMillis(); }
    final ObjectMapper json;
    final boolean mysql;
    private final HikariDataSource pool;
    private final JedisPooled cache;
    private final ThreadLocal<Connection> transaction = new ThreadLocal<>();

    DeskStore(TravelDesk.KnowledgeSettings settings, ObjectMapper json, KnowledgeBase initialized) throws IOException {
        this.json = json;
        mysql = "mysql-redis".equals(settings.backend());
        var config = new HikariConfig();
        config.setMaximumPoolSize(6);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(4000);
        config.setPoolName("workspace");
        if (mysql) {
            config.setJdbcUrl("jdbc:mysql://127.0.0.1:" + settings.mysqlPort() +
                    "/traveldesk?connectTimeout=2500&socketTimeout=10000&characterEncoding=UTF-8");
            config.setUsername("traveldesk");
            config.setPassword(settings.mysqlPassword());
            var redis = DefaultJedisClientConfig.builder().connectionTimeoutMillis(350).socketTimeoutMillis(450)
                    .password(settings.redisPassword()).build();
            cache = new JedisPooled(new HostAndPort("127.0.0.1", settings.redisPort()), redis);
        } else {
            var root = Files.createDirectories(settings.data().resolve(".workspace")).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(root) || root.toString().contains(";")) throw new IOException("工作区路径不可用");
            config.setJdbcUrl("jdbc:h2:file:" + root.resolve("desk") + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE");
            config.setUsername("sa");
            cache = null;
        }
        pool = new HikariDataSource(config);
        try { schema(); } catch (RuntimeException problem) { close(); throw problem; }
    }

    private void schema() {
        for (String ddl : List.of(
                "desk_meta (k VARCHAR(100) PRIMARY KEY, v VARCHAR(255) NOT NULL)",
                "desk_users (id CHAR(32) PRIMARY KEY, login VARCHAR(60) NOT NULL UNIQUE, secret VARCHAR(180) NOT NULL, team VARCHAR(60) NOT NULL, created BIGINT NOT NULL)",
                "desk_tickets (digest CHAR(64) PRIMARY KEY, uid CHAR(32) NOT NULL, expires BIGINT NOT NULL)",
                "desk_chats (id CHAR(32) PRIMARY KEY, uid CHAR(32) NOT NULL, title VARCHAR(150) NOT NULL, revision BIGINT NOT NULL, updated BIGINT NOT NULL, live CHAR(32), lease BIGINT, settings TEXT NOT NULL)",
                "desk_turns (id CHAR(32) PRIMARY KEY, chat CHAR(32) NOT NULL, seq BIGINT NOT NULL, question TEXT NOT NULL, mode_name VARCHAR(16) NOT NULL, answer LONGTEXT NOT NULL, frames LONGTEXT NOT NULL, phase VARCHAR(16) NOT NULL, created BIGINT NOT NULL, UNIQUE(chat,seq))",
                "desk_memories (id CHAR(32) PRIMARY KEY, uid CHAR(32) NOT NULL, category VARCHAR(32) NOT NULL, fact TEXT NOT NULL, embedding MEDIUMBLOB, model_id VARCHAR(255), updated BIGINT NOT NULL, UNIQUE(uid,category))",
                "desk_docs (id CHAR(64) PRIMARY KEY, uid CHAR(32) NOT NULL, label VARCHAR(255) NOT NULL, filename VARCHAR(240) NOT NULL, visibility VARCHAR(20) NOT NULL, version_id VARCHAR(64) NOT NULL)",
                "desk_jobs (id CHAR(32) PRIMARY KEY, uid CHAR(32) NOT NULL, label VARCHAR(255) NOT NULL, visibility VARCHAR(20) NOT NULL, layout VARCHAR(16) NOT NULL, expected VARCHAR(80), raw_data MEDIUMBLOB, phase VARCHAR(16) NOT NULL, attempts INT NOT NULL, note VARCHAR(500) NOT NULL, doc_id VARCHAR(64), updated BIGINT NOT NULL, worker CHAR(32), lease BIGINT NOT NULL)",
                "desk_usage (id CHAR(32) PRIMARY KEY, uid CHAR(32) NOT NULL, chat VARCHAR(32) NOT NULL, turn_id VARCHAR(32) NOT NULL, created BIGINT NOT NULL, stage VARCHAR(32) NOT NULL, model_id VARCHAR(255) NOT NULL, completed INT NOT NULL, n_in BIGINT, n_out BIGINT, n_cache BIGINT, duration_ms DOUBLE, first_ms DOUBLE)",
                "desk_orders (id VARCHAR(36) PRIMARY KEY, uid CHAR(32) NOT NULL, city VARCHAR(100) NOT NULL, kind VARCHAR(28) NOT NULL, amount DECIMAL(14,2) NOT NULL, phase VARCHAR(32) NOT NULL, trip_day DATE NOT NULL, note VARCHAR(700) NOT NULL, updated BIGINT NOT NULL)",
                "desk_breakers (tool VARCHAR(80) PRIMARY KEY, failures INT NOT NULL, until_ms BIGINT NOT NULL, probe BIGINT NOT NULL)",
                "desk_plans (chat CHAR(32) PRIMARY KEY, uid CHAR(32) NOT NULL, turn_id CHAR(32) NOT NULL, body LONGTEXT NOT NULL, updated BIGINT NOT NULL)",
                "desk_hooks (hook_id VARCHAR(60) PRIMARY KEY, enabled INT NOT NULL)"
        )) execute("CREATE TABLE IF NOT EXISTS " + ddl);
        putOnce("edition", "1");
        putOnce("memo", id() + id());
    }

    void putOnce(String key, String value) {
        try { execute("INSERT INTO desk_meta(k,v) VALUES(?,?)", key, value); }
        catch (Duplicate ignored) {}
    }

    String meta(String key) { return one("SELECT v FROM desk_meta WHERE k=?", rs -> rs.getString(1), key); }

    interface Read<T> { T get(ResultSet rs) throws SQLException; }
    private interface Work<T> { T apply(Connection c) throws SQLException; }
    static final class Duplicate extends RuntimeException {}
    static final class Failure extends RuntimeException {
        Failure(SQLException e) { super("数据服务暂不可用", e); }
    }

    private <T> T connection(Work<T> work) {
        try {
            if (transaction.get() != null) return work.apply(transaction.get());
            try (var c = pool.getConnection()) { return work.apply(c); }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState()) || e.getErrorCode() == 1062) throw new Duplicate();
            throw new Failure(e);
        }
    }

    <T> T atomic(java.util.function.Supplier<T> body) {
        if (transaction.get() != null) return body.get();
        return connection(c -> {
            c.setAutoCommit(false);
            transaction.set(c);
            try {
                T value = body.get();
                c.commit();
                return value;
            } catch (Throwable t) {
                c.rollback();
                throw t;
            } finally {
                transaction.remove();
                c.setAutoCommit(true);
            }
        });
    }

    // MySQL advisory locks are bound to a single connection and released even after exceptions.
    // H2 opens a single process workspace. Its background importer uses a single worker.
    boolean tryLocked(String resource, Runnable job) {
        if (!mysql) { job.run(); return true; }
        String lock = KnowledgeBase.digest(resource.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return connection(c -> {
            try (var claim = bind(c, "SELECT GET_LOCK(?,0)",lock); var row = claim.executeQuery()) {
                if (!row.next() || row.getInt(1)!=1) return false;
            }
            try { job.run(); return true; }
            finally { try (var release = bind(c,"SELECT RELEASE_LOCK(?)",lock)) { release.execute(); } }
        });
    }

    private static PreparedStatement bind(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p;
        } catch (SQLException failure) { p.close(); throw failure; }
    }

    int execute(String sql, Object... args) {
        return connection(c -> {
            try (var p = bind(c, sql, args)) { return p.executeUpdate(); }
        });
    }

    <T> List<T> rows(String sql, Read<T> row, Object... args) {
        return connection(c -> {
            List<T> result = new ArrayList<>();
            try (var p = bind(c, sql, args); var rs = p.executeQuery()) {
                while (rs.next()) result.add(row.get(rs));
            }
            return result;
        });
    }

    <T> T one(String sql, Read<T> row, Object... args) {
        List<T> result = rows(sql, row, args);
        return result.isEmpty() ? null : result.getFirst();
    }

    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法序列化工作区状态", e); }
    }
    <T> T read(String text, Class<T> type) {
        try { return json.readValue(text, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法加载工作区状态", e); }
    }

    private <T> T cached(Function<JedisPooled,T> read, T fallback) {
        if (cache == null) return fallback;
        try { return read.apply(cache); }
        catch (redis.clients.jedis.exceptions.JedisException e) {
            LoggerFactory.getLogger(DeskStore.class).warn("Snapshot cache unavailable, using SQL");
            return fallback;
        }
    }
    String snapshot(String key) { return cached(r -> r.get("desk:chat:v1:" + key), null); }
    void snapshot(String key, String content) {
        if (content.length() <= 300000) cached(r -> r.setex("desk:chat:v1:" + key, 900, content), null);
    }
    boolean redisReady() { return cached(r -> "PONG".equals(r.ping()), false); }
    public void close() { if (cache != null) cache.close(); pool.close(); }
}
