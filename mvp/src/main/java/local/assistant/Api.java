package local.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;

@RestController
@RequestMapping("/api")
final class Api {
    private static final Logger log = LoggerFactory.getLogger(Api.class);
    private final KnowledgeBase kb;
    private final Ollama model;
    private final MasterAgent assistant;
    private final ObjectMapper json;
    private final Ledger ledger;
    private final Library library;
    private final Conversations sessions;
    private final Semaphore slots = new Semaphore(2);

    Api(KnowledgeBase kb, Ollama model, MasterAgent assistant, ObjectMapper json, Ledger ledger, Library library, Conversations sessions) {
        this.kb = kb;
        this.model = model;
        this.assistant = assistant;
        this.json = json;
        this.ledger=ledger;
        this.library=library;
        this.sessions=sessions;
    }

    @GetMapping("/status")
    Ollama.Status status() { return model.status(); }

    @GetMapping("/documents")
    List<Library.Document> documents(@RequestAttribute("account") Account actor) { return library.list(actor); }

    @GetMapping("/knowledge/index")
    ResponseEntity<VectorIndex.Status> indexStatus(@RequestAttribute("account") Account actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(kb.vectorStatus(library.scope(actor)));
    }

    record SearchRequest(String query, String documentId, Integer limit, String retrievalMode, Boolean rerank) {}

    @PostMapping(value = "/knowledge/search", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<KnowledgeBase.Retrieval> search(@RequestAttribute("account") Account actor, @RequestBody SearchRequest request) throws IOException {
        int limit = request.limit == null ? 3 : request.limit;
        if (request.query == null || request.query.isBlank() || request.query.length() > 1500)
            throw new IllegalArgumentException("请输入 1 到 1500 个字符。");
        if (limit < 1 || limit > 8) throw new IllegalArgumentException("返回的父段数须在 1 到 8 之间。");
        try (var scope = ledger.within(actor, null, null)) {
            var access=library.scope(actor);
            var result=kb.retrieve(request.query,limit,request.documentId,request.retrievalMode,
                    request.rerank,new ArrayList<>(),access);
            library.verify(actor,access,result);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
        }
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            headers = "X-Requested-With=TravelDesk")
    Library.Document upload(@RequestAttribute("account") Account actor, @RequestParam MultipartFile file,
                             @RequestParam(required=false) String visibility,
                             @RequestParam(defaultValue="pairs") String layout,
                             @RequestHeader(value = "If-Match", required = false) String match,
                             @RequestHeader(value = "If-None-Match", required = false) String absent) throws IOException {
        if (absent != null && (match != null || !absent.equals("*"))) {
            throw new IllegalArgumentException("创建新文件请单独使用 If-None-Match: *");
        }
        byte[] text = DocumentParser.parse(file.getOriginalFilename(),file.getBytes(),layout);
        return library.save(actor,file.getOriginalFilename(),text,absent != null ? "" : version(match),visibility);
    }

    record Sharing(String visibility) {}
    @PutMapping("/documents/{id}/visibility")
    void share(@RequestAttribute("account") Account actor,@PathVariable String id,@RequestBody Sharing change) {
        library.share(actor,id,change.visibility);
    }

    @DeleteMapping("/documents/{id}")
    ResponseEntity<Void> delete(@RequestAttribute("account") Account actor,@PathVariable String id,
                                @RequestHeader(value = "If-Match", required = false) String match) throws IOException {
        return library.remove(actor,id, version(match)) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    private String version(String tag) {
        if (tag == null) return null;
        if (!tag.matches("\"[0-9a-f]{64}\"")) throw new IllegalArgumentException("请提供有效的文档版本号。");
        return tag.substring(1, tag.length() - 1);
    }

    @PostMapping(value = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<StreamingResponseBody> ask(@RequestAttribute("account") Account actor, @RequestBody Assistant.Question request) {
        request.validate();
        if ("auto".equals(request.mode())) Preferences.validateInstruction(request.message());
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore()).body(stream -> {
            var writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8);
            Assistant.Events emit = (type, value) -> {
                String event=json.writeValueAsString(Map.of("type", type, "value", value));
                try {
                    writer.write("data: " + event + "\n\n");
                    writer.flush();
                } catch (IOException closed) { throw new Assistant.Disconnected(closed); }
            };
            if (!slots.tryAcquire()) {
                emit.send("usage", TokenUsage.report(List.of(), null));
                emit.send("error", "本地模型正在处理其他问题，请稍后再试。");
                emit.send("done", true);
                return;
            }
            try {
                Conversations.Run run;
                try { run = sessions.new Run(actor,request,emit); }
                catch (AccessFault | IllegalArgumentException e) {
                    emit.send("usage",TokenUsage.report(List.of(),null));
                    emit.send("error",e.getMessage());
                    emit.send("done",true);
                    return;
                }
                boolean stopped=true;
                try (var trace=ledger.within(actor,run.id,run.turnId)) {
                    if (run.id!=null) run.send("session",Map.of("id",run.id,"revision",run.revision));
                    var plan = assistant.plan(run.question);
                    plan.access = library.scope(actor);
                    plan.beforeSources = result -> library.verify(actor,plan.access,result);
                    try {
                        assistant.respond(run,plan);
                    } catch (Assistant.Disconnected closed) {
                        throw closed;
                    } catch (IOException e) {
                        log.warn("Chat stream interrupted: {}", e.getClass().getSimpleName());
                        run.send("error", "模型连接中断。请检查本机 Ollama 和所选模型。已检索到的原文仍可展开查看。");
                    } catch (IllegalArgumentException | AccessFault | ToolGuard.Open e) {
                        run.send("error",e.getMessage());
                    } catch (RuntimeException e) {
                        log.warn("Chat step failed: {}",e.getClass().getSimpleName());
                        run.send("error","本次任务未能完成，请检查本机服务并重试。");
                    } finally {
                        run.send("usage",TokenUsage.report(plan.calls,plan.trace()));
                    }
                    stopped=false;
                } finally { run.finish(stopped); }
            } finally { slots.release(); }
            emit.send("done", true);
        });
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(KnowledgeBase.StaleDocument.class)
    ResponseEntity<?> stale(KnowledgeBase.StaleDocument e) {
        return ResponseEntity.status(412).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<?> tooLarge() {
        return ResponseEntity.status(413).body(Map.of("message", "单份上传文件不能超过 10 MiB。"));
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<?> storageFailure(IOException e) {
        log.warn("Knowledge storage error: {}", e.getClass().getSimpleName());
        return ResponseEntity.status(503).body(Map.of("message", "无法读写知识库，请检查存储服务或重新上传文档。"));
    }
}
