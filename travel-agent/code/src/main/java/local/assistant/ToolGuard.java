package local.assistant;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.LongSupplier;

/** Per-tool durable circuit with an atomic half-open probe, independent of the conversation. */
@Component
final class ToolGuard {
    static final List<String> TOOLS=List.of("mcp","graph","sql","search_documents","route","chat");
    record State(String tool,String state,int failures,long retryAt) {}
    record Permit(String name,long probe,boolean enabled) {}
    private record Row(int failures,long until,long probe) {}
    static final class Open extends RuntimeException {
        Open(String name) {super(name+" 暂时不可用，服务恢复后可重试。");}
    }
    private final DeskStore db;
    private final LongSupplier clock;
    @org.springframework.beans.factory.annotation.Autowired ToolGuard(DeskStore db) {this(db,DeskStore::now);}
    ToolGuard(DeskStore db,LongSupplier clock) {
        this.db=db;
        this.clock=clock;
        for (String tool:TOOLS) {
            try { db.execute("INSERT INTO desk_breakers(tool,failures,until_ms,probe) VALUES(?,0,0,0)",tool); }
            catch (DeskStore.Duplicate ignored) {}
        }
    }
    private Row get(String tool,boolean lock) {
        if (!TOOLS.contains(tool)) throw new IllegalArgumentException("未知工具。");
        return db.one("SELECT failures,until_ms,probe FROM desk_breakers WHERE tool=?"+(lock?" FOR UPDATE":""),
                r->new Row(r.getInt(1),r.getLong(2),r.getLong(3)),tool);
    }
    private State state(String name,Row r) {
        long time=clock.getAsLong();
        return new State(name,r.until>time?"OPEN":r.until>0?"HALF_OPEN":"CLOSED",r.failures,
                r.until>time?r.until:r.probe>time?r.probe:0);
    }
    State state(String name) {return state(name,get(name,false));}
    boolean available(String tool) {return state(tool).retryAt==0;}
    Permit acquire(String tool,boolean enabled) {
        if (!enabled) return new Permit(tool,0,false);
        return db.atomic(()->{
            Row data=get(tool,true);
            if (state(tool,data).retryAt>0) throw new Open(tool);
            long probe=0;
            if (data.until>0) {
                probe=clock.getAsLong()+90_000;
                db.execute("UPDATE desk_breakers SET probe=? WHERE tool=?",probe,tool);
            }
            return new Permit(tool,probe,true);
        });
    }
    void complete(Permit permit,boolean successful) {
        if (!permit.enabled) return;
        db.atomic(()->{
            Row data=get(permit.name,true);
            // Ignore late completions from a previous circuit generation.
            if (permit.probe!=data.probe || data.until>0 && permit.probe==0) return null;
            int failures=successful?0:data.failures+1;
            long until=failures>=3?clock.getAsLong()+30_000:0;
            db.execute("UPDATE desk_breakers SET failures=?,until_ms=?,probe=0 WHERE tool=?",failures,until,permit.name);
            return null;
        });
    }
    void reset(String name) {
        if (!TOOLS.contains(name)) throw new IllegalArgumentException("未知工具。");
        db.execute("UPDATE desk_breakers SET failures=0,until_ms=0,probe=0 WHERE tool=?",name);
    }
}
