package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;

import static local.assistant.DeskStore.*;
import static local.assistant.Assistant.*;

@RestController
@RequestMapping("/api/sessions")
final class Conversations {
    record Settings(String mode, String documentId, String retrievalMode, Boolean rerank,
                    ContextPlan.Options governance, long budget) {}
    record Chat(String id,String title,long revision,long updated,boolean active,Settings settings) {}
    record Entry(String id,String message,String mode,String answer,JsonNode frames,String phase,long created) {}
    record Snapshot(Chat session,List<Entry> turns,JsonNode notebook) {}
    record Edit(String title,Long budget) {}
    private static final long LEASE_MS = 390_000;
    private final DeskStore db;
    private final Ledger ledger;
    private static final String HEAD = "SELECT id,title,revision,updated,lease,settings FROM desk_chats WHERE uid=?";
    Conversations(DeskStore db,Ledger ledger) { this.db=db; this.ledger=ledger; }

    private Chat row(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Chat(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),
                r.getLong(5)>now(),db.read(r.getString(6), Settings.class));
    }

    @GetMapping List<Chat> list(@RequestAttribute("account") Account actor) {
        return db.rows(HEAD+" ORDER BY updated DESC",this::row,actor.id());
    }

    private Chat owned(Account actor,String chatId) {
        Chat chat=db.one(HEAD+" AND id=?",this::row,actor.id(),chatId);
        if (chat==null) throw AccessFault.missing();
        return chat;
    }

    @PostMapping Chat create(@RequestAttribute("account") Account actor) {
        String chat=id();
        db.execute("INSERT INTO desk_chats(id,uid,title,revision,updated,settings) VALUES(?,?,?,0,?,?)",
                chat,actor.id(),"新对话",now(),db.encode(new Settings("auto",null,"hybrid",null,ContextPlan.Options.DEFAULT,0)));
        return owned(actor,chat);
    }

    @PutMapping("/{chatId}") Chat edit(@RequestAttribute("account") Account actor,@PathVariable String chatId,@RequestBody Edit edit) {
        var chat=owned(actor,chatId);
        String title=edit.title==null?chat.title:edit.title.strip();
        var old=chat.settings;
        long limit=edit.budget==null ? old.budget : edit.budget;
        if (title.isBlank() || title.length()>100 || limit<0 || limit>100000000L)
            throw new IllegalArgumentException("标题须为 1～100 个字符，预算为 0 到 1 亿 Token。");
        var settings=new Settings(old.mode,old.documentId,old.retrievalMode,old.rerank,old.governance,limit);
        if (db.execute("""
                UPDATE desk_chats SET title=?,settings=?,revision=revision+1 WHERE uid=? AND id=? AND revision=?
                AND (lease IS NULL OR lease<=?)
                """,title,db.encode(settings),actor.id(),chatId,chat.revision,now())!=1) throw AccessFault.busy();
        return owned(actor,chatId);
    }

    @DeleteMapping("/{chatId}") void delete(@RequestAttribute("account") Account actor,@PathVariable String chatId) {
        owned(actor,chatId);
        db.atomic(() -> {
            if (db.execute("DELETE FROM desk_chats WHERE uid=? AND id=? AND (lease IS NULL OR lease<=?)",actor.id(),chatId,now())!=1)
                throw AccessFault.busy();
            db.execute("DELETE FROM desk_plans WHERE uid=? AND chat=?",actor.id(),chatId);
            db.execute("DELETE FROM desk_turns WHERE chat=?",chatId);
            db.execute("UPDATE desk_usage SET chat='',turn_id='' WHERE uid=? AND chat=?",actor.id(),chatId);
            return null;
        });
    }

    @GetMapping("/{chatId}") Snapshot get(@RequestAttribute("account") Account actor,@PathVariable String chatId) {
        Chat chat=owned(actor,chatId);
        String key=actor.id()+":"+chatId+":"+chat.revision;
        String cached=chat.active?null:db.snapshot(key);
        if (cached!=null) {
            try { return db.read(cached,Snapshot.class); }
            catch (IllegalStateException ignored) { /* cover a stale cache schema */ }
        }
        var turns=db.rows("SELECT id,question,mode_name,answer,frames,phase,created FROM desk_turns WHERE chat=? ORDER BY seq",
                r -> new Entry(r.getString(1),r.getString(2),r.getString(3),r.getString(4),db.read(r.getString(5),JsonNode.class),
                        "running".equals(r.getString(6)) && !chat.active ? "interrupted" : r.getString(6),r.getLong(7)),chatId);
        JsonNode notebook=db.one("SELECT body FROM desk_plans WHERE chat=? AND uid=?",r->db.read(r.getString(1),JsonNode.class),chatId,actor.id());
        var snapshot = new Snapshot(chat,turns,notebook);
        if (!chat.active && turns.stream().noneMatch(t->t.phase.equals("interrupted"))) db.snapshot(key,db.encode(snapshot));
        return snapshot;
    }

    /** All chat history for durable conversations is reconstructed on the server, never trusted from the page. */
    private Question restore(Question incoming, Snapshot before) {
        // In strict document mode carry only the last matching user query for a short follow-up.
        // No earlier answer, memo or other scope may enter the retrieval prompt.
        if ("knowledge".equals(incoming.mode())) {
            List<Message> context=List.of();
            if (!before.turns.isEmpty()) {
                Entry last=before.turns.getLast();
                String scope=Objects.toString(incoming.documentId(),"");
                if (last.mode.equals("knowledge") && last.phase.equals("done") &&
                        last.frames.findValuesAsText("documentScope").contains(scope)) {
                    String question=last.message;
                    for (var frame:last.frames) {
                        if (frame.path("type").asText().equals("route"))
                            question=frame.at("/value/query").asText(question);
                    }
                    if (question.length()<=350) context=List.of(new Message("user",question));
                }
            }
            return new Question(incoming.message(),incoming.mode(),context,incoming.documentId(),incoming.retrievalMode(),
                    incoming.rerank(),incoming.governance(),null,incoming.conversationId(),incoming.revision());
        }
        var raw = new ArrayList<Message>();
        HistoryReducer.Memo previous=null;
        boolean loaded=false;
        for (var turn : before.turns) {
            if (!turn.phase.equals("done")) continue;
            for (var frame : turn.frames) {
                if (frame.path("type").asText().equals("memo"))
                    previous=db.json.convertValue(frame.get("value"),HistoryReducer.Memo.class);
                String skill=frame.at("/value/governance/skill/action").asText("none");
                if (!skill.equals("none")) loaded=true;
            }
            if (!turn.answer.isBlank()) {
                raw.add(new Message("user",turn.message));
                String answer=turn.answer;
                if (answer.length()>8192) answer=answer.substring(0,8190)+"…";
                raw.add(new Message("assistant",answer));
            }
            if (raw.size()>64 || raw.stream().mapToInt(m->m.content().length()).sum()>96000) {
                if (previous!=null && previous.covered()<=raw.size()) {
                    raw.subList(0,previous.covered()).clear();
                    raw.addFirst(new Message("assistant",previous.text()));
                }
                previous=null;
                while (raw.size()>64 || raw.stream().mapToInt(m->m.content().length()).sum()>96000) {
                    int start = raw.getFirst().role().equals("assistant")?1:0;
                    raw.subList(start,start+2).clear();
                }
            }
        }
        var opts=incoming.governance();
        var governance=new ContextPlan.Options(opts.foldSkills(),opts.compactTools(),opts.autoSummary(),opts.threshold(),
                loaded, opts.reloadSkill());
        return new Question(incoming.message(), incoming.mode(), List.copyOf(raw), incoming.documentId(),
                incoming.retrievalMode(),incoming.rerank(),governance,previous,incoming.conversationId(),incoming.revision());
    }

    final class Run implements Events {
        final Account user;
        final String id;
        final Question question;
        final Snapshot before;
        final String turnId=DeskStore.id();
        final long revision;
        private final Events output;
        private final StringBuilder tokens=new StringBuilder();
        private final ArrayNode frames=db.json.createArrayNode();
        private String budget="";
        private boolean failed;
        Run(Account user, Question input, Events output) {
            this.user=user;
            this.id=input.conversationId();
            this.output=output;
            if (id==null) { before=null; question=input; revision=0; return; }
            before=get(user,id);
            var chat=before.session;
            if (chat.active || input.revision()!=null && input.revision()!=chat.revision) throw AccessFault.busy();
            if (chat.settings.budget>0 && ledger.chatTotal(user,id)>=chat.settings.budget)
                throw new AccessFault(409,"此会话已达到 Token 预算，请在用量面板调整后继续。");
            question=restore(input,before).validate();
            if ("knowledge".equals(input.mode()))
                frames.addObject().put("type","scope").put("documentScope",Objects.toString(input.documentId(),""));
            revision=chat.revision+1;
            var settings=new Settings(input.mode(),input.documentId(),input.retrievalMode(),input.rerank(),
                    new ContextPlan.Options(input.governance().foldSkills(), input.governance().compactTools(),
                    input.governance().autoSummary(),input.governance().threshold(),false,false),chat.settings.budget());
            String title=before.turns.isEmpty() && chat.title.equals("新对话") ?
                    input.message().codePoints().limit(44).collect(StringBuilder::new,StringBuilder::appendCodePoint,StringBuilder::append).toString() : chat.title;
            db.atomic(() -> {
                if (db.execute("""
                        UPDATE desk_chats SET title=?,revision=?,updated=?,live=?,lease=?,settings=?
                        WHERE id=? AND uid=? AND revision=? AND (lease IS NULL OR lease<=?)
                        """,title,revision,now(),turnId,now()+LEASE_MS,db.encode(settings),id,user.id(),chat.revision,now())!=1)
                    throw AccessFault.busy();
                db.execute("UPDATE desk_turns SET phase='interrupted' WHERE chat=? AND phase='running'",id);
                db.execute("""
                        INSERT INTO desk_turns(id,chat,seq,question,mode_name,answer,frames,phase,created)
                        VALUES(?,?,?,?,?,'','[]','running',?)
                        """,turnId,id,revision,question.message(),question.mode(),now());
                return null;
            });
        }

        void notebook(Object data) {
            if (id==null) return;
            db.atomic(()->{
                String active=db.one("SELECT live FROM desk_chats WHERE id=? AND uid=? FOR UPDATE",r->r.getString(1),id,user.id());
                if (!turnId.equals(active)) throw AccessFault.busy();
                db.execute("DELETE FROM desk_plans WHERE chat=? AND uid=?",id,user.id());
                db.execute("INSERT INTO desk_plans(chat,uid,turn_id,body,updated) VALUES(?,?,?,?,?)",id,user.id(),turnId,db.encode(data),now());
                return null;
            });
        }

        @Override public void send(String type,Object value) throws IOException {
            if (type.equals("error")) failed=true;
            if (type.equals("token")) tokens.append(value);
            if (type.equals("budget")) budget=value.toString();
            if (id!=null && !Set.of("progress","token","done","session").contains(type)) {
                if (type.equals("plan")) {
                    for (int n=frames.size()-1;n>=0;n--) if (frames.get(n).path("type").asText().equals("plan")) frames.remove(n);
                }
                frames.add(db.json.valueToTree(Map.of("type",type,"value",value)));
            }
            output.send(type,value);
        }
        boolean failed() { return failed; }
        void finish(boolean interrupted) {
            if (id==null) return;
            var answer=(tokens+"\n"+budget).strip();
            if (!tokens.isEmpty()) frames.add(db.json.valueToTree(Map.of("type","token","value",tokens.toString())));
            db.atomic(() -> {
                if (db.execute("UPDATE desk_chats SET updated=?,live=NULL,lease=NULL WHERE id=? AND live=? AND uid=?",now(),id,turnId,user.id())!=1)
                    throw AccessFault.busy();
                db.execute("UPDATE desk_turns SET answer=?,frames=?,phase=? WHERE id=? AND chat=?",answer,db.encode(frames),
                        interrupted?"interrupted":failed?"failed":"done",turnId,id);
                return null;
            });
        }
    }
}
