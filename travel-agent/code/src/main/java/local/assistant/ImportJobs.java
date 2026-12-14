package local.assistant;

import jakarta.annotation.PostConstruct;
import org.slf4j.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

import static local.assistant.DeskStore.*;

@RestController
@RequestMapping("/api/imports")
final class ImportJobs implements AutoCloseable {
    record Job(String id,String name,String layout,String visibility,String phase,int attempts,
               String note,String documentId,long updated) {}
    private record Task(String id,Account user,String name,String visibility,String layout,String expected,
                        byte[] input, int attempt) {}
    private final DeskStore db;
    private final Library library;
    private final KnowledgeBase kb;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("desk-import").factory());
    private final String token = id();
    private static final Logger log = LoggerFactory.getLogger(ImportJobs.class);
    ImportJobs(DeskStore db, Library library, KnowledgeBase kb) { this.db=db; this.library=library; this.kb=kb; }
    @PostConstruct void start() { worker.scheduleWithFixedDelay(this::tick, 1, 2, TimeUnit.SECONDS); }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE, headers="X-Requested-With=TravelDesk")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Job submit(@RequestAttribute("account") Account actor, @RequestParam MultipartFile file,
               @RequestParam(defaultValue="pairs") String layout,
               @RequestParam(defaultValue="private") String visibility,
               @RequestHeader(value="If-Match",required=false) String match) throws IOException {
        byte[] data = file.getBytes();
        String label = DocumentParser.check(file.getOriginalFilename(),data,layout);
        if (!Set.of("private","department","all").contains(visibility) ||
                "department".equals(visibility) && actor.department().isBlank())
            throw new IllegalArgumentException("请选择可用的共享范围。");
        if (match!=null && !match.matches("\"[0-9a-f]{64}\"")) throw new IllegalArgumentException("文档版本有误。");
        String expected = match==null ? "" : match.substring(1,65);
        String key = id();
        db.atomic(() -> {
            db.one("SELECT id FROM desk_users WHERE id=? FOR UPDATE", r->r.getString(1), actor.id());
            if (db.one("SELECT COUNT(*) FROM desk_jobs WHERE uid=? AND phase IN ('queued','parsing','retry')",
                    r->r.getInt(1),actor.id())>=10) throw new AccessFault(429,"最多同时排队 10 份文档。");
            db.execute("""
                    INSERT INTO desk_jobs(id,uid,label,visibility,layout,expected,raw_data,phase,attempts,note,updated,lease)
                    VALUES(?,?,?,?,?,?,?,'queued',0,'等待解析',?,0)
                    """,key,actor.id(),label,visibility,layout,expected,data,now());
            return null;
        });
        worker.execute(this::tick);
        return get(actor,key);
    }

    private static Job job(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Job(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getInt(6),
                r.getString(7),r.getString(8),r.getLong(9));
    }
    private static final String QUERY = "SELECT id,label,layout,visibility,phase,attempts,note,doc_id,updated FROM desk_jobs WHERE uid=?";
    @GetMapping List<Job> jobs(@RequestAttribute("account") Account user) {
        return db.rows(QUERY+" ORDER BY updated DESC LIMIT 40",ImportJobs::job,user.id());
    }
    @GetMapping("/{jobId}") Job get(@RequestAttribute("account") Account user,@PathVariable String jobId) {
        var job=db.one(QUERY+" AND id=?", ImportJobs::job,user.id(),jobId);
        if (job==null) throw AccessFault.missing();
        return job;
    }

    private void tick() {
        try {
            long time = now();
            var next = db.one("""
                    SELECT id FROM desk_jobs WHERE phase IN ('queued','parsing','retry','indexing')
                    AND lease<=? ORDER BY updated LIMIT 1
                    """,r->r.getString(1),time);
            if (next==null) return;
            if (db.execute("""
                    UPDATE desk_jobs SET worker=?,lease=?,updated=? WHERE id=? AND lease<=?
                    AND phase IN ('queued','retry','parsing','indexing')
                    """,token,time+180_000,time,next,time)!=1) return;
            var pending = db.one("SELECT phase,doc_id FROM desk_jobs WHERE id=?", r ->
                    List.of(r.getString(1),Objects.toString(r.getString(2),"")),next);
            if (pending.getFirst().equals("indexing")) {
                var doc = kb.list().stream().filter(d->d.id().equals(pending.get(1))).findFirst().orElse(null);
                if (doc == null) { finish(next, "failed","文档已移除",null); return; }
                var status = kb.vectorStatus(Map.of(doc.id(),doc));
                if (status.building() > 0) {
                    db.execute("UPDATE desk_jobs SET lease=? WHERE id=? AND worker=?", now()+1500,next,token);
                } else finish(next,"done",status.indexed()==status.total() ? "全文和向量索引就绪" : "全文可检索，向量索引稍后自动重试",doc.id());
                return;
            }
            var task = db.one("""
                    SELECT j.id,u.id,u.login,u.team,j.label,j.visibility,j.layout,j.expected,j.raw_data,j.attempts
                    FROM desk_jobs j JOIN desk_users u ON u.id=j.uid WHERE j.id=?
                    """,r-> new Task(r.getString(1),new Account(r.getString(2),r.getString(3),r.getString(4),OWNER.equals(r.getString(2))),
                    r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getBytes(9),r.getInt(10)+1),next);
            if (task == null) { finish(next,"failed","账号不可用",null); return; }
            if (!db.tryLocked(task.user.id()+":"+task.name.toLowerCase(Locale.ROOT), () -> process(task))) {
                retry(next,"同名文档正在处理，等待重试",2500);
            }
        } catch (RuntimeException e) {
            log.warn("Document job deferred after {}",e.getClass().getSimpleName());
        }
    }

    private void process(Task task) {
        if (db.execute("UPDATE desk_jobs SET phase='parsing',attempts=?,note='正在解析和切片' WHERE id=? AND worker=?",
                task.attempt,task.id,token)!=1) return;
        try {
            byte[] parsed = DocumentParser.parse(task.name,task.input,task.layout);
            String docId;
            try {
                docId = library.save(task.user,task.name,parsed,task.expected,task.visibility).id();
            } catch (KnowledgeBase.StaleDocument stale) {
                // If a worker died after commit, acknowledge only the exact content for the same user.
                if (task.attempt==1) throw stale;
                String digest = KnowledgeBase.digest(parsed);
                docId = library.list(task.user).stream().filter(d -> d.editable() && d.name().equals(task.name)
                        && d.version().equals(digest)).findFirst().orElseThrow(()->stale).id();
            }
            finish(task.id,"indexing","全文已入库，正在检查向量索引",docId);
        } catch (IllegalArgumentException | KnowledgeBase.StaleDocument e) {
            finish(task.id,"failed",e.getMessage(),null);
        } catch (IOException | RuntimeException e) {
            log.warn("Import attempt {} failed ({})",task.attempt,e.getClass().getSimpleName());
            if (task.attempt>=3) finish(task.id,"failed","写入失败，请检查存储后重新上传。",null);
            else retry(task.id,"暂时无法写入，等待重试",3000L * task.attempt);
        }
    }
    private void finish(String id,String phase,String note,String doc) {
        db.execute("UPDATE desk_jobs SET phase=?,note=?,doc_id=?,raw_data=NULL,lease=0,updated=? WHERE id=? AND worker=?",
                phase,note,doc,now(),id,token);
    }
    private void retry(String id,String note,long delay) {
        db.execute("UPDATE desk_jobs SET phase='retry',note=?,lease=?,updated=? WHERE id=? AND worker=?",note,now()+delay,now(),id,token);
    }

    public void close() {
        worker.shutdownNow();
        try { worker.awaitTermination(4,TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (worker.isTerminated()) {
            try { db.execute("UPDATE desk_jobs SET lease=0 WHERE worker=? AND lease>0",token); }
            catch (DeskStore.Failure offline) { log.warn("Could not release import leases at shutdown. They will expire automatically."); }
        }
    }
}
