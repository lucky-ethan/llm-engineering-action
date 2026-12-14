package local.assistant;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.sql.*;
import java.util.List;

/** Optional SQL repository. Both the document and its parent rows change in a single transaction. */
final class JdbcSegments implements SegmentStore {
    private final HikariDataSource pool;
    private static final String DOCS = """
            CREATE TABLE IF NOT EXISTS travel_document (
              doc_id CHAR(64) PRIMARY KEY, revision CHAR(64) NOT NULL,
              filename VARCHAR(255) NOT NULL, original MEDIUMBLOB NOT NULL
            )
            """;
    private static final String SEGMENTS = """
            CREATE TABLE IF NOT EXISTS knowledge_segment (
              doc_id CHAR(64) NOT NULL, revision CHAR(64) NOT NULL,
              parent_no INTEGER NOT NULL, body TEXT NOT NULL,
              PRIMARY KEY (doc_id, revision, parent_no),
              FOREIGN KEY (doc_id) REFERENCES travel_document(doc_id) ON DELETE CASCADE
            )
            """;
    private static final String VECTORS = """
            CREATE TABLE IF NOT EXISTS knowledge_vector (
              doc_id CHAR(64) PRIMARY KEY, revision CHAR(64) NOT NULL, payload LONGBLOB NOT NULL,
              FOREIGN KEY (doc_id) REFERENCES travel_document(doc_id) ON DELETE CASCADE
            )
            """;

    JdbcSegments(String jdbcUrl, String user, String password) throws IOException {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(jdbcUrl);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setConnectionTimeout(3000);
        cfg.setMaximumPoolSize(4);
        cfg.setMinimumIdle(0);
        pool = new HikariDataSource(cfg);
        try (var conn = pool.getConnection(); var statement = conn.createStatement()) {
            statement.execute(DOCS);
            statement.execute(SEGMENTS);
            statement.execute(VECTORS);
        } catch (SQLException e) {
            pool.close();
            throw new IOException("无法初始化知识库表。", e);
        }
    }

    public String name() { return "mysql"; }
    public void close() { pool.close(); }

    public void scan(Visitor visitor) throws IOException {
        try (var conn = pool.getConnection(); var stmt = conn.prepareStatement(
                "SELECT filename, original FROM travel_document ORDER BY filename"); var rows = stmt.executeQuery()) {
            while (rows.next()) visitor.accept(rows.getString(1), rows.getBytes(2));
        } catch (SQLException e) {
            throw new IOException("读取知识库文档失败。", e);
        }
    }

    public void put(KnowledgeBase.Doc doc, byte[] raw, String text, List<Segments.Parent> parents) throws IOException {
        try (var conn = pool.getConnection()) {
            conn.setAutoCommit(false);
            try (var file = conn.prepareStatement(
                    "INSERT INTO travel_document (doc_id,revision,filename,original) VALUES (?,?,?,?)");
                 var section = conn.prepareStatement(
                    "INSERT INTO knowledge_segment (doc_id,revision,parent_no,body) VALUES (?,?,?,?)")) {
                remove(conn, doc.id());
                file.setString(1, doc.id());
                file.setString(2, doc.version());
                file.setString(3, doc.name());
                file.setBytes(4, raw);
                file.executeUpdate();
                for (var parent : parents) {
                    section.setString(1, doc.id());
                    section.setString(2, doc.version());
                    section.setInt(3, parent.number());
                    section.setString(4, parent.text(text));
                    section.addBatch();
                }
                section.executeBatch();
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("保存知识库文档失败。", e);
        }
    }

    private void remove(Connection conn, String id) throws SQLException {
        try (var stmt = conn.prepareStatement("DELETE FROM travel_document WHERE doc_id=?")) {
            stmt.setString(1, id);
            stmt.executeUpdate();
        }
    }

    public void delete(KnowledgeBase.Doc doc) throws IOException {
        try (var conn = pool.getConnection()) {
            remove(conn, doc.id());
        } catch (SQLException e) {
            throw new IOException("删除知识库文档失败。", e);
        }
    }

    public String read(KnowledgeBase.Doc doc, Segments.Parent parent) throws IOException {
        try (var conn = pool.getConnection(); var stmt = conn.prepareStatement(
                "SELECT body FROM knowledge_segment WHERE doc_id=? AND revision=? AND parent_no=?")) {
            stmt.setString(1, doc.id());
            stmt.setString(2, doc.version());
            stmt.setInt(3, parent.number());
            try (var row = stmt.executeQuery()) {
                return row.next() ? row.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IOException("读取知识库父段失败。", e);
        }
    }

    public byte[] loadVectors(KnowledgeBase.Doc doc) throws IOException {
        try (var conn = pool.getConnection(); var stmt = conn.prepareStatement(
                "SELECT payload FROM knowledge_vector WHERE doc_id=? AND revision=?")) {
            stmt.setString(1, doc.id());
            stmt.setString(2, doc.version());
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) return null;
                try (var in = rows.getBinaryStream(1)) {
                    return in.readNBytes(VectorData.maxBytes(doc.chunks()) + 1);
                }
            }
        } catch (SQLException e) {
            throw new IOException("读取向量索引失败。", e);
        }
    }

    public void saveVectors(KnowledgeBase.Doc doc, byte[] data) throws IOException {
        try (var conn = pool.getConnection(); var stmt = conn.prepareStatement(
                "REPLACE INTO knowledge_vector(doc_id,revision,payload) VALUES(?,?,?)")) {
            stmt.setString(1, doc.id());
            stmt.setString(2, doc.version());
            stmt.setBytes(3, data);
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("保存向量索引失败。", e);
        }
    }
}
