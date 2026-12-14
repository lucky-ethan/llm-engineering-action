package local.assistant;

import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static local.assistant.DeskStore.*;

/** Each Ollama sample is journaled once, even if the SSE connection later disappears. */
@RestController
@RequestMapping("/api")
final class Ledger {
    private record Scope(String user, String chat, String turn) {}
    private final ThreadLocal<Scope> context = new ThreadLocal<>();
    private final DeskStore db;
    private final TokenUsage meter;
    final AtomicLong writeFailures = new AtomicLong();

    Ledger(DeskStore db, TokenUsage meter) {
        this.db = db;
        this.meter = meter;
        meter.subscribe(this::save);
    }
    interface Bound extends AutoCloseable { void close(); }
    Bound within(Account actor, String chat, String turn) {
        var previous = context.get();
        context.set(new Scope(actor.id(), Objects.toString(chat,""), Objects.toString(turn,"")));
        return () -> { if (previous == null) context.remove(); else context.set(previous); };
    }

    private void save(TokenUsage.Call call) {
        var ctx = context.get();
        if (ctx == null) ctx = new Scope("system","","");
        try {
            db.execute("""
                    INSERT INTO desk_usage(id,uid,chat,turn_id,created,stage,model_id,completed,n_in,n_out,n_cache,duration_ms,first_ms)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,id(),ctx.user,ctx.chat,ctx.turn,now(),call.stage(),call.model(),call.completed()?1:0,
                    call.inputTokens(),call.outputTokens(),call.cachedTokens(),call.totalMs(),call.firstTokenMs());
        } catch (RuntimeException e) {
            writeFailures.incrementAndGet();
            LoggerFactory.getLogger(Ledger.class).warn("Failed to journal one model call ({})",e.getClass().getSimpleName());
        }
    }

    private static final String COUNTS = """
            COUNT(*),COALESCE(SUM(1-completed),0),COALESCE(SUM(CASE WHEN n_in IS NULL OR n_out IS NULL THEN 1 ELSE 0 END),0),
            COALESCE(SUM(n_in),0),COALESCE(SUM(n_out),0),COUNT(n_cache),COALESCE(SUM(n_cache),0)
            """;
    private static TokenUsage.Totals totals(java.sql.ResultSet r) throws java.sql.SQLException {
        return new TokenUsage.Totals(r.getInt(1),r.getInt(2),r.getInt(3),r.getLong(4),r.getLong(5),
                r.getLong(4)+r.getLong(5),r.getInt(6),r.getLong(7));
    }

    private static final String CHAT = "stage NOT IN ('embedding','index')";
    private TokenUsage.Totals aggregate(Account actor, long from, String category, boolean system) {
        String sql = "SELECT "+COUNTS+" FROM desk_usage WHERE created>=? AND "+category;
        return system ? db.one(sql,Ledger::totals,from) : db.one(sql+" AND uid=?",Ledger::totals,from,actor.id());
    }
    TokenUsage.Snapshot snapshot(Account actor, long from, boolean system) {
        if (system) actor.requireAdmin();
        return new TokenUsage.Snapshot(Instant.ofEpochMilli(from),aggregate(actor,from,CHAT,system),
                aggregate(actor,from,"stage='summary'",system),aggregate(actor,from,"stage='embedding'",system),
                aggregate(actor,from,"stage='index'",system));
    }

    @GetMapping("/usage") TokenUsage.Snapshot sinceStart(@RequestAttribute("account") Account actor) {
        return actor.admin() ? meter.snapshot() : snapshot(actor,meter.snapshot().since().toEpochMilli(),false);
    }

    record Day(String date,long tokens,long vectors,long calls) {}
    record Group(String name,TokenUsage.Totals usage) {}
    record Stats(TokenUsage.Snapshot total,List<Day> trend,List<Group> models,List<Group> conversations,
                 double averageMs,double firstMs, long writeFailures,boolean system) {}

    @GetMapping("/insights")
    Stats insights(@RequestAttribute("account") Account actor, @RequestParam(defaultValue="false") boolean system) {
        if (system) actor.requireAdmin();
        String condition = system ? "1=1" : "uid=?";
        Object[] args = system ? new Object[]{} : new Object[]{actor.id()};
        long since = db.one("SELECT COALESCE(MIN(created),?) FROM desk_usage WHERE "+condition,
                r -> r.getLong(1),system ? new Object[]{now()} : new Object[]{now(),actor.id()});
        var models = db.rows("SELECT "+COUNTS+",model_id FROM desk_usage WHERE "+condition+" GROUP BY model_id",
                r -> new Group(r.getString(8),totals(r)),args);
        var sessions = db.rows("SELECT "+COUNTS+",chat FROM desk_usage WHERE uid=? AND chat<>'' AND "+CHAT+
                        " GROUP BY chat ORDER BY MAX(created) DESC LIMIT 20",r -> new Group(r.getString(8),totals(r)), actor.id());
        var dates = new LinkedHashMap<LocalDate,long[]>();
        LocalDate today = LocalDate.now(Trips.ZONE);
        for (int i=6; i>=0; i--) dates.put(today.minusDays(i),new long[3]);
        long start = today.minusDays(6).atStartOfDay(Trips.ZONE).toInstant().toEpochMilli();
        db.rows("SELECT created,stage,COALESCE(n_in,0)+COALESCE(n_out,0) FROM desk_usage WHERE created>=? AND "+condition, r -> {
            var d = dates.get(Instant.ofEpochMilli(r.getLong(1)).atZone(Trips.ZONE).toLocalDate());
            if (d!=null) { d[Set.of("embedding","index").contains(r.getString(2))?1:0]+=r.getLong(3); d[2]++; }
            return 0;
        }, system ? new Object[]{start} : new Object[]{start,actor.id()});
        var days = dates.entrySet().stream().map(e -> new Day(e.getKey().toString(),
                e.getValue()[0],e.getValue()[1],e.getValue()[2])).toList();
        double[] latencies = db.one("SELECT AVG(duration_ms),AVG(first_ms) FROM desk_usage WHERE "+CHAT+" AND "+condition,
                r -> new double[]{r.getDouble(1),r.getDouble(2)},args);
        return new Stats(snapshot(actor,since,system),days,models,sessions,latencies[0],latencies[1],
                system ? writeFailures.get() : 0,system);
    }

    long chatTotal(Account actor,String conversation) {
        return db.one("SELECT "+COUNTS+" FROM desk_usage WHERE uid=? AND chat=? AND "+CHAT,
                Ledger::totals,actor.id(),conversation).totalTokens();
    }
}
