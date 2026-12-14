package local.assistant;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.text.Normalizer;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static local.assistant.DeskStore.*;

/** Enforce visibility before scoring, not after choosing the top results. */
@Component
final class Library {
    record Document(String id, String name, int chunks, long bytes, int parents, String version,
                    boolean editable, String visibility, String owner) {
        KnowledgeBase.Doc view() { return new KnowledgeBase.Doc(id, name, chunks, bytes, parents, version); }
    }
    record Meta(String id, String uid, String label, String filename, String visibility, String version,
                String department, String owner) {}
    private final KnowledgeBase kb;
    private final DeskStore db;
    Library(KnowledgeBase kb, DeskStore db) throws IOException {
        this.db = db;
        this.kb = kb;
        var example = new ClassPathResource("static/example.md").getContentAsByteArray();
        String hash = KnowledgeBase.digest(example);
        if (db.mysql && db.meta("sample") == null && kb.list().isEmpty()) {
            kb.add("差旅管理办法（示例）.md", example);
        }
        db.putOnce("sample", "1");
        for (var doc : kb.list()) {
            // User-owned derived files have opaque names. Never claim an incomplete upload for another account.
            if (doc.name().matches("ud_[0-9a-f]{64}\\.md")) continue;
            try {
                db.execute("INSERT INTO desk_docs(id,uid,label,filename,visibility,version_id) VALUES(?,?,?,?,?,?)",
                        doc.id(), OWNER, doc.name(), doc.name(), doc.version().equals(hash) ? "all" : "private", doc.version());
            } catch (DeskStore.Duplicate ignored) {
                db.execute("UPDATE desk_docs SET version_id=?, visibility='private' WHERE id=? AND version_id<>?",
                        doc.version(), doc.id(), doc.version());
            }
        }
    }

    private List<Meta> metadata(Account actor) {
        return db.rows("""
                SELECT d.id,d.uid,d.label,d.filename,d.visibility,d.version_id,u.team,u.login
                FROM desk_docs d JOIN desk_users u ON d.uid=u.id
                WHERE d.uid=? OR d.visibility='all' OR (d.visibility='department' AND u.team<>''
                    AND u.team=(SELECT member_team.team FROM desk_users member_team WHERE member_team.id=?))
                """, r -> new Meta(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getString(7),r.getString(8)), actor.id(),actor.id());
    }

    List<Document> list(Account actor) {
        Map<String,Meta> metadata = new HashMap<>();
        for (var meta : metadata(actor)) metadata.put(meta.id, meta);
        List<Document> results = new ArrayList<>();
        for (var doc : kb.list()) {
            Meta m = metadata.get(doc.id());
            if (m == null || !m.version.equals(doc.version())) continue;
            results.add(present(doc, m, actor));
        }
        return results;
    }
    private Document present(KnowledgeBase.Doc doc, Meta m, Account actor) {
        return new Document(doc.id(),m.label,doc.chunks(),doc.bytes(),doc.parents(),doc.version(),
                actor.id().equals(m.uid),m.visibility,m.owner);
    }

    Map<String, KnowledgeBase.Doc> scope(Account actor) {
        Map<String, KnowledgeBase.Doc> scope = new LinkedHashMap<>();
        for (var doc : list(actor)) scope.put(doc.id(), doc.view());
        return Map.copyOf(scope);
    }

    // Inference can take seconds. Check the current memberships, ACLs and versions again at delivery.
    void verify(Account actor, Map<String,KnowledgeBase.Doc> atStart, KnowledgeBase.Retrieval results) {
        if (results.hits().isEmpty()) return;
        var latest=scope(actor);
        for (var hit:results.hits()) {
            var doc=latest.get(hit.id());
            if (doc==null || !doc.equals(atStart.get(hit.id())))
                throw new AccessFault(409,"检索期间资料或共享范围已变化，请重新查询。");
        }
    }

    private static String scopeName(Account user, String visibility) {
        if (visibility == null || visibility.isBlank()) return "private";
        if (!List.of("all", "department", "private").contains(visibility))
            throw new IllegalArgumentException("请选择个人、部门或全员可见。");
        if ("department".equals(visibility) && user.department().isBlank())
            throw new IllegalArgumentException("管理员设置部门后可使用部门共享。");
        return visibility;
    }

    static String label(String value) {
        if (value == null || !value.equals(value.strip()) || value.startsWith(".") || value.isBlank()
                || value.contains("/") || value.contains("\\") || value.length() > 150
                || value.getBytes(UTF_8).length > 240 || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("文件名无效。");
        return Normalizer.normalize(value, Normalizer.Form.NFC);
    }

    private Meta owned(Account actor, String doc) {
        return metadata(actor).stream().filter(m -> m.id.equals(doc) && m.uid.equals(actor.id()))
                .findFirst().orElseThrow(AccessFault::missing);
    }

    synchronized Document save(Account actor, String name, byte[] plain, String expected, String visibility) throws IOException {
        String label = label(name);
        var prior = metadata(actor).stream().filter(m -> m.uid.equals(actor.id()) &&
                label(m.label).equalsIgnoreCase(label)).findFirst().orElse(null);
        String sharing = scopeName(actor, visibility == null && prior != null ? prior.visibility : visibility);
        String path = prior != null ? prior.filename : "ud_" +
                KnowledgeBase.digest((actor.id() + "/" + label.toLowerCase(Locale.ROOT)).getBytes(UTF_8)) + ".md";
        var doc = kb.add(path, plain, expected);
        if (prior == null) {
            db.execute("INSERT INTO desk_docs(id,uid,label,filename,visibility,version_id) VALUES(?,?,?,?,?,?)",
                    doc.id(),actor.id(),label,path,sharing,doc.version());
        } else {
            db.execute("UPDATE desk_docs SET visibility=?,version_id=? WHERE uid=? AND id=?",
                    sharing,doc.version(),actor.id(),doc.id());
        }
        return present(doc,new Meta(doc.id(),actor.id(),label,path,sharing,doc.version(),actor.department(),actor.name()),actor);
    }

    synchronized void share(Account actor, String id, String value) {
        owned(actor, id);
        db.execute("UPDATE desk_docs SET visibility=? WHERE uid=? AND id=?", scopeName(actor,value),actor.id(),id);
    }

    synchronized boolean remove(Account actor, String id, String expected) throws IOException {
        owned(actor, id);
        boolean removed = kb.delete(id, expected);
        if (removed) db.execute("DELETE FROM desk_docs WHERE uid=? AND id=?", actor.id(),id);
        return removed;
    }
}
