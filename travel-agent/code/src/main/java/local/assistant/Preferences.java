package local.assistant;

import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.regex.Pattern;
import static local.assistant.DeskStore.*;

@RestController
@RequestMapping("/api/memories")
final class Preferences {
    record Preference(String id,String category,String text,long updated,boolean indexed) {}
    record Input(String category,String text) {}
    private record Vector(Preference fact,byte[] bytes,String model) {}
    private record Match(Preference fact,double score) {}
    private static final Pattern INTENT=Pattern.compile("^(?:请|帮我|请帮我)?(?:记住|记下|保存偏好|以后都要记得)[：:,，\\s]*(.{1,350})$",Pattern.DOTALL);
    // Only a standalone first-person travel preference can qualify. No free-form model extraction.
    private static final Pattern HABIT=Pattern.compile("^我(?:通常|一般|出差时|出差)?"
            +"(?:不坐|不搭|不乘|不接受|避免|喜欢|偏好|习惯|优先选择|常坐|更喜欢|喜欢坐|优先坐|只坐)"
            +"(?:红眼航班|早班飞机|晚班飞机|高铁|动车|飞机|国航|东航|南航|靠窗座位|过道座位|靠窗|靠过道|二等座|一等座|无烟房|大床房)$");
    private static final Pattern FOLLOWUP=Pattern.compile("[，,。；;]?\\s*(?:同时|接着|然后|再|另外|顺便|并)(?=(?:帮我|请|查看|查|核对|算|安排|规划|估算|比较|推荐))");
    private static final Pattern PRIVATE=Pattern.compile("密码|身份证|银行卡|验证码|密钥|护照号|token|api[ _-]?key|\\d{11,}",Pattern.CASE_INSENSITIVE);
    private static final Map<String,String> GROUPS=new LinkedHashMap<>();
    static {
        GROUPS.put("住宿","酒店|住宿|房间|房费|民宿|宾馆");
        GROUPS.put("航司","航空公司|航司|国航|南航|东航");
        GROUPS.put("座位","座位|靠窗|过道|二等座|一等座");
        GROUPS.put("交通","航班|动车|飞机|高铁|红眼|火车");
        GROUPS.put("饮食","饮食|忌口|素食|餐食|吃辣");
        GROUPS.put("时间","早班|晚班|出发时间|午休|早上");
    }
    static Optional<String> instruction(String input) {
        if (input.strip().matches("^(记住了?什么|记住了?哪些.*|你.*记住.*)[？?。]?$")) return Optional.empty();
        var matcher=INTENT.matcher(FOLLOWUP.split(input.strip(),2)[0]);
        return matcher.matches()?Optional.of(matcher.group(1).strip()):Optional.empty();
    }
    static String followup(String input) {
        String[] parts=FOLLOWUP.split(input.strip(),2);
        return parts.length==2?parts[1]:"";
    }
    static Optional<String> habit(String input) {
        String text=input.strip().replaceFirst("[。！!.]$","").strip();
        return HABIT.matcher(text).matches()?Optional.of(text):Optional.empty();
    }

    static void validateInstruction(String input) {
        instruction(input).ifPresent(Preferences::safe);
    }
    private static void safe(String value) {
        if (PRIVATE.matcher(value).find()) throw new IllegalArgumentException("请勿将密码、证件或支付信息存入偏好。");
    }
    static boolean reading(String q) {
        return q.matches("^(我的偏好|已保存的偏好|偏好列表|我的长期记忆)[？?。]?$") ||
                q.matches(".*(你还?记得我|记住了?什么|记得哪些偏好|记住了?哪些|有(哪些|什么).{0,8}偏好|"
                        +"(查看|查一下|列出|展示|看看|回顾).{0,8}(偏好|长期记忆)|我的偏好(是|有)).*");
    }
    private final DeskStore db;
    private final EmbeddingModel model;
    private final Ledger ledger;

    Preferences(DeskStore db, EmbeddingModel embeddings,Ledger ledger) {
        this.db=db; this.model=embeddings; this.ledger=ledger;
    }

    private static Preference row(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Preference(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5)!=null);
    }
    @GetMapping List<Preference> list(@RequestAttribute("account") Account user) {
        return db.rows("SELECT id,category,fact,updated,model_id FROM desk_memories WHERE uid=? ORDER BY updated DESC",
                Preferences::row,user.id());
    }
    @DeleteMapping("/{key}") void forget(@RequestAttribute("account") Account user,@PathVariable String key) {
        db.atomic(()->{
            lock(user);
            if (db.execute("DELETE FROM desk_memories WHERE id=? AND uid=?",key,user.id())!=1) throw AccessFault.missing();
            // An earlier conversation must never recreate a preference after it is deleted.
            if (since(user)>=0) setSince(user,now());
            return null;
        });
    }

    record Learning(boolean enabled) {}
    private void lock(Account user) {
        db.one("SELECT id FROM desk_users WHERE id=? FOR UPDATE",r->r.getString(1),user.id());
    }
    private long since(Account user) {
        String value=db.meta("learn:"+user.id());
        return value==null?0:Long.parseLong(value);
    }
    private void setSince(Account user,long cutoff) {
        String key="learn:"+user.id();
        db.putOnce(key,"0");
        db.execute("UPDATE desk_meta SET v=? WHERE k=?",String.valueOf(cutoff),key);
    }
    @GetMapping("/learning") Learning learning(@RequestAttribute("account") Account user) {
        return new Learning(since(user)>=0);
    }
    @PutMapping("/learning") Learning toggle(@RequestAttribute("account") Account user,@RequestBody Learning body) {
        return db.atomic(()->{
            lock(user);
            if ((since(user)>=0)!=body.enabled) setSince(user,body.enabled?now():-1L);
            return body;
        });
    }

    Preference learn(Account user,String fact,List<TokenUsage.Call> calls) {
        long cutoff=since(user);
        String category=group(fact);
        if (cutoff<0 || habit(fact).isEmpty() || list(user).stream().anyMatch(p->p.category.equals(category)))
            return null;
        // Count only prior committed user statements. Browser history, assistant replies and document text do not count.
        var earlier=db.rows("""
                SELECT t.question FROM desk_turns t JOIN desk_chats c ON t.chat=c.id
                WHERE c.uid=? AND t.created>? AND t.mode_name='auto' AND t.phase='done' AND CHAR_LENGTH(t.question)<=50
                ORDER BY t.created DESC LIMIT 128
                """,r->r.getString(1),user.id(),cutoff);
        if (earlier.stream().filter(q->habit(q).filter(fact::equals).isPresent()).limit(2).count()<2) return null;
        return save(user,new Input(category,fact),calls,cutoff);
    }

    @PostMapping Preference add(@RequestAttribute("account") Account user,@RequestBody Input input) {
        try (var ignored=ledger.within(user,null,null)) {
            return save(user,input,new ArrayList<>());
        }
    }

    private static String group(String text) {
        var matches = GROUPS.entrySet().stream().filter(e->Pattern.compile(e.getValue()).matcher(text).find()).toList();
        return matches.size()==1?matches.getFirst().getKey():"综合";
    }

    Preference save(Account user,Input input,List<TokenUsage.Call> usage) {
        return save(user,input,usage,null);
    }

    private Preference save(Account user,Input input,List<TokenUsage.Call> usage,Long inferredSince) {
        String value=Objects.toString(input.text,"").strip();
        String group = input.category==null || input.category.isBlank()?group(value):input.category.strip();
        if (!group.matches("[\\p{IsHan}A-Za-z0-9 _-]{1,22}") || value.isEmpty() || value.length()>350 ||
                value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("偏好需为单行文本，最多 350 个字符。");
        safe(value);
        byte[] vector=null;
        String digest=null;
        try {
            String current=model.name()+"@"+model.digest();
            float[] values=model.embedQuery(List.of(value),usage::add)[0];
            var buffer=ByteBuffer.allocate(values.length*4);
            for (float v:values) buffer.putFloat(v);
            vector=buffer.array();
            digest=current;
        } catch (IOException|RuntimeException ignored) { /* lexical fallback */ }
        final String current=digest;
        final byte[] bytes=vector;
        return db.atomic(()->{
            lock(user);
            String key=db.one("SELECT id FROM desk_memories WHERE uid=? AND category=?",r->r.getString(1),user.id(),group);
            if (inferredSince!=null && (key!=null || since(user)!=inferredSince || list(user).size()>=32)) return null;
            long updated=now();
            if (key==null) {
                if (list(user).size()>=32) throw new IllegalArgumentException("最多保存 32 项偏好，请先删除旧项。");
                key=id();
                db.execute("INSERT INTO desk_memories(id,uid,category,fact,updated,embedding,model_id) VALUES(?,?,?,?,?,?,?)",
                        key,user.id(),group,value,updated,bytes,current);
            } else db.execute("UPDATE desk_memories SET fact=?,updated=?,embedding=?,model_id=? WHERE id=? AND uid=?",
                    value,updated,bytes,current,key,user.id());
            return new Preference(key,group,value,updated,current!=null);
        });
    }

    List<Preference> recall(Account user,String question,List<TokenUsage.Call> usage) {
        List<Vector> items=db.rows("SELECT id,category,fact,updated,model_id,embedding FROM desk_memories WHERE uid=? ORDER BY updated DESC",
                r -> new Vector(row(r),r.getBytes(6),r.getString(5)),user.id());
        if (items.isEmpty()) return List.of();
        float[] query=null;
        String rev=null;
        try {
            rev=model.name()+"@"+model.digest();
            query=model.embedQuery(List.of(model.query(question)),usage::add)[0];
        } catch (IOException|RuntimeException ignored) { /* lexical fallback */ }
        List<Match> matches=new ArrayList<>();
        boolean plan=question.matches(".*(规划|行程|方案|出差|安排|偏好).*");
        for (Vector item:items) {
            boolean category=question.contains(item.fact.category) ||
                    GROUPS.containsKey(item.fact.category) && Pattern.compile(GROUPS.get(item.fact.category)).matcher(question).find();
            double cosine=0;
            if (query!=null && rev.equals(item.model) && item.bytes!=null && item.bytes.length==query.length*4) {
                double score=0, a=0, b=0;
                var data=ByteBuffer.wrap(item.bytes);
                for (float q:query) { float v=data.getFloat(); score+=q*v; a+=q*q; b+=v*v; }
                if (a*b>0) cosine=score/Math.sqrt(a*b);
            }
            if (category || plan || cosine>=.42) matches.add(new Match(item.fact,cosine+(category?1:0)));
        }
        matches.sort(Comparator.comparingDouble(Match::score).reversed());
        return matches.stream().limit(5).map(Match::fact).toList();
    }
}
