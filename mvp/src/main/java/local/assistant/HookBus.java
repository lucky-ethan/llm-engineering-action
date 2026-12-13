package local.assistant;

import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

@RestController
@RequestMapping("/api/ops")
final class HookBus {
    enum Point { PRE_CALL, PRE_REASONING, POST_REASONING, PRE_ACTING, POST_ACTING }
    enum Hook {
        MEMORY(Point.PRE_CALL,"长期偏好召回"),
        SEMANTIC(Point.PRE_CALL,"向量意图路由"),
        FOLD(Point.PRE_REASONING,"折叠行程指南"),
        COMPACT(Point.PRE_REASONING,"精简工具结果"),
        SUMMARY(Point.PRE_REASONING,"自动摘要"),
        TIMING(Point.POST_REASONING,"分步耗时统计"),
        CIRCUIT(Point.PRE_ACTING,"工具熔断与半开恢复"),
        PROGRESS(Point.POST_ACTING,"任务步骤推送");
        final Point point;
        final String title;
        Hook(Point point,String title) {this.point=point;this.title=title;}
    }
    record Toggle(String id,String name,Point point,boolean enabled) {}
    record Edit(boolean enabled) {}
    record Metric(String name,long calls,long failed,long elapsedMs) {}
    private static final class Rolling {
        final LongAdder uses=new LongAdder(),errors=new LongAdder(),time=new LongAdder();
    }
    private final DeskStore db;
    private final ToolGuard guard;
    private final OfficeGraph graph;
    private final McpOffers offers;
    private final Ledger ledger;
    private final Map<String,Rolling> counters=new ConcurrentHashMap<>();

    HookBus(DeskStore db,ToolGuard guard,OfficeGraph graph,McpOffers offers,Ledger ledger) {
        this.db=db;this.guard=guard;this.graph=graph;this.offers=offers;this.ledger=ledger;
    }

    private EnumSet<Hook> enabled() {
        var active=EnumSet.allOf(Hook.class);
        for (String value:db.rows("SELECT hook_id FROM desk_hooks WHERE enabled=0",r->r.getString(1)))
            active.removeIf(h->h.name().equals(value));
        return active;
    }

    final class Round {
        final Set<Hook> active=Set.copyOf(enabled());
        boolean on(Hook hook) { return active.contains(hook); }
        ContextPlan.Options configure(ContextPlan.Options old) {
            return new ContextPlan.Options(on(Hook.FOLD) && !Boolean.FALSE.equals(old.foldSkills()),
                    on(Hook.COMPACT) && !Boolean.FALSE.equals(old.compactTools()),
                    on(Hook.SUMMARY) && !Boolean.FALSE.equals(old.autoSummary()),old.threshold(),
                    old.skillLoaded(),old.reloadSkill());
        }
        boolean visible(String tool) {return !on(Hook.CIRCUIT) || guard.available(tool);}
        ToolGuard.Permit before(String tool) {return guard.acquire(tool,on(Hook.CIRCUIT));}
        void after(ToolGuard.Permit permit,boolean successful) {guard.complete(permit,successful);}
        void metric(String step,long start,boolean success) {
            if (!on(Hook.TIMING)) return;
            var stats=counters.computeIfAbsent(step,k->new Rolling());
            stats.uses.increment();
            if (!success) stats.errors.increment();
            stats.time.add((System.nanoTime()-start)/1_000_000);
        }
        <T> T use(String name,Operation<T> action) throws IOException {
            var permit=before(name);
            boolean good=true;
            try { return action.call(); }
            catch (Assistant.Disconnected e) { throw e; } // Stopping a stream is not a model failure.
            catch (IOException | DeskStore.Failure e) {good=false; throw e;}
            finally { after(permit,good); }
        }
    }
    interface Operation<T> { T call() throws IOException; }
    Round round() {return new Round();}

    @GetMapping Map<String,Object> health(@RequestAttribute("account") Account user) {
        user.requireAdmin();
        var states=ToolGuard.TOOLS.stream().map(guard::state).toList();
        var active=enabled();
        var hooks=Arrays.stream(Hook.values()).map(h->new Toggle(h.name(),h.title,h.point,active.contains(h))).toList();
        var metrics=counters.entrySet().stream().map(e->new Metric(e.getKey(),e.getValue().uses.sum(),e.getValue().errors.sum(),
                e.getValue().time.sum())).sorted(Comparator.comparing(Metric::name)).toList();
        return Map.of("database",db.mysql?"MySQL":"H2","redis",db.mysql?(db.redisReady()?"可用":"回退数据库"):"未启用",
                "graph",graph.status(),"mcp",offers.status(),"hooks",hooks,"tools",states,"metrics",metrics,
                "meterFailures",ledger.writeFailures.get());
    }
    @PutMapping("/hooks/{name}") void toggle(@RequestAttribute("account") Account user,@PathVariable String name,@RequestBody Edit edit) {
        user.requireAdmin();
        if (Arrays.stream(Hook.values()).noneMatch(h->h.name().equals(name))) throw new IllegalArgumentException("未知 Hook。");
        db.atomic(()->{
            db.execute("DELETE FROM desk_hooks WHERE hook_id=?",name);
            db.execute("INSERT INTO desk_hooks(hook_id,enabled) VALUES(?,?)",name,edit.enabled?1:0);
            return null;
        });
    }
    @PostMapping("/tools/{name}/reset") void reset(@RequestAttribute("account") Account user,@PathVariable String name) {
        user.requireAdmin();
        guard.reset(name);
    }
}
