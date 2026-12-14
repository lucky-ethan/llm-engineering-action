package local.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

import static local.assistant.Assistant.*;
import static local.assistant.IntentRouter.Task;
import static local.assistant.IntentRouter.Task.*;
import static local.assistant.HookBus.Hook;

/** The planner selects specialist tools. Only typed UI actions may mutate trip records. */
@Component
final class MasterAgent {
    record Step(Task task,String label,String state,String detail,long elapsedMs) {}
    record Notebook(String objective,String state,List<Step> steps,int cursor,String next) {}
    record Observation(String answer,String next,boolean retry) {
        static Observation done(String note) {return new Observation(note,"",false);}
        static Observation waitFor(String prompt) {return new Observation("",prompt,false);}
        static Observation retry(String prompt) {return new Observation("",prompt,true);}
    }
    private interface Agent { Observation run(Context ctx) throws IOException; }
    private final IntentRouter router;
    private final Assistant assistant;
    private final HookBus bus;
    private final Trips trips;
    private final Preferences memories;
    private final McpOffers mcp;
    private final OfficeGraph graph;
    private final ObjectMapper json;
    private final Map<Task,Agent> registry=new EnumMap<>(Task.class);

    MasterAgent(IntentRouter router,Assistant assistant,HookBus bus,Trips trips,Preferences memories,
                McpOffers offers,OfficeGraph graph,ObjectMapper json) {
        this.router=router;this.assistant=assistant;this.bus=bus;this.trips=trips;
        this.memories=memories;this.mcp=offers;this.graph=graph;this.json=json;
        registry.put(MEMORY,this::preference);
        registry.put(BUDGET,this::budget);
        registry.put(POLICY,this::knowledge);
        registry.put(SQL,c->structured(c,SQL,clause(c.query,SQL)));
        registry.put(GRAPH,c->structured(c,GRAPH,clause(c.query,GRAPH)));
        registry.put(OFFERS,c->structured(c,OFFERS,clause(c.query,OFFERS)));
        for (var task:List.of(APPLY,APPROVE,BOOK,REFUND)) registry.put(task,c->workflow(c,task));
        registry.put(PLAN,this::generate);
        registry.put(CHAT,this::generate);
    }

    ContextPlan plan(Question q) {
        var round=bus.round();
        var base=assistant.plan(q);
        var plan=new ContextPlan(round.configure(q.governance()),base.sizes,base.threshold);
        plan.hooks=round;
        return plan;
    }

    private static final class Context {
        final Conversations.Run out;
        final ContextPlan plan;
        final Account user;
        final Question q;
        final String query;
        final List<Step> steps;
        final List<String> summary=new ArrayList<>();
        Context(Conversations.Run out,ContextPlan plan,String query,List<Step> steps) {
            this.out=out;this.plan=plan;this.user=out.user;this.q=out.question;this.query=query;this.steps=steps;
        }
        boolean has(Task task) {return steps.stream().anyMatch(s->s.task==task);}
        void progress(String text) throws IOException {out.send("progress",text);}
        void checkpoint(int cursor,String state,String next) throws IOException {
            var notebook=new Notebook(query,state,List.copyOf(steps),cursor,next);
            out.notebook(notebook);
            if (plan.hooks.on(Hook.PROGRESS)) out.send("plan",notebook);
        }
        Question with(String input,String mode) {
            return new Question(input,mode,q.history(),q.documentId(),q.retrievalMode(),q.rerank(),q.governance(),q.memo());
        }
    }

    private Notebook resume(Conversations.Run run) {
        if (run.before==null || run.before.notebook()==null || !"auto".equals(run.question.mode())) return null;
        Notebook last=json.convertValue(run.before.notebook(),Notebook.class);
        if (last.state.equals("done") || last.cursor>=last.steps.size()) return null;
        String text=run.question.message().strip();
        if (text.matches("^(继续|接着|重试|恢复任务|继续执行|补充).*")) return last;
        if (!last.state.equals("waiting")) return null;
        return switch(last.steps.get(last.cursor).task) {
            case GRAPH -> OfficeGraph.hasScope(text) && text.length()<18?last:null;
            case OFFERS -> !Trips.city(text).isEmpty() && text.length()<15?last:null;
            case BUDGET -> text.matches("(?s).*(每晚|补贴|住宿|往返|\\d+天|\\d+晚).*")?last:null;
            default -> null;
        };
    }

    private static Step pending(Task t) {return new Step(t,t.title,"pending","",0);}
    void respond(Conversations.Run run,ContextPlan plan) throws IOException {
        var q=run.question;
        var prior=resume(run);
        var steps=new ArrayList<Step>();
        String query;
        int cursor=0;
        if (prior!=null) {
            cursor=prior.cursor;
            query=prior.objective;
            String extra=q.message().replaceFirst("^(继续执行|继续|重试|恢复任务|接着|补充)[：:，, ]*","").strip();
            if (!extra.isBlank()) {
                // Retain the missing destination in the pending clause when other tasks are also present.
                Task target=prior.steps.get(cursor).task;
                if (Set.of(GRAPH,OFFERS).contains(target) && OfficeGraph.hasScope(extra)) {
                    String part=clause(query,target);
                    int at=query.indexOf(part);
                    if (at<0) query=query+"，"+extra;
                    else query=query.substring(0,at+part.length())+" "+extra+query.substring(at+part.length());
                } else query=query+"，"+extra;
            }
            if (query.length()>3000) throw new IllegalArgumentException("补充信息过长，请单独发起新任务。");
            steps.addAll(prior.steps);
            run.send("route",new IntentRouter.Decision("resume",steps.size()>1,true,query,
                    steps.stream().map(Step::task).toList(),"",null,"",0));
        } else {
            run.send("progress","正在识别问题");
            var route=router.route(q,plan,plan.hooks.on(Hook.SEMANTIC));
            run.send("route",route);
            query=route.query();
            // The synthesizer sees tool results last. It cannot approve, book or pay.
            route.tasks().stream().filter(t->t!=PLAN && t!=CHAT).map(MasterAgent::pending).forEach(steps::add);
            if (route.tasks().contains(PLAN)) steps.add(pending(PLAN));
            if (steps.isEmpty()) steps.add(pending(CHAT));
        }
        var ctx=new Context(run,plan,query,steps);
        if (prior!=null) {
            for (Step finished:steps.subList(0,cursor)) {
                if (finished.task!=POLICY && !finished.detail.isBlank()) plan.references.add("已完成步骤 · "+finished.detail);
            }
            if (cursor>0) ctx.summary.add("已从第 "+(cursor+1)+" 步继续，先前完成的步骤保留在原对话中。");
        }
        for (int i=cursor; i<steps.size() && i<12; i++) {
            var current=steps.get(i);
            steps.set(i,new Step(current.task,current.label,"running","",0));
            ctx.checkpoint(i,"running","");
            ctx.progress("正在处理"+current.label);
            long start=System.nanoTime();
            Observation result;
            try {
                result=registry.get(current.task).run(ctx);
                if (run.failed()) result=Observation.retry("上一步未完成，可发送“继续”重试。");
            } catch (ToolGuard.Open e) {
                result=Observation.retry(current.label+"暂时不可用，工具已暂停。稍后发送“继续”可重试。");
            } catch (Assistant.Disconnected closed) {
                throw closed;
            } catch (IOException | DeskStore.Failure failure) {
                result=Observation.retry(current.task==CHAT || current.task==PLAN || current.task==POLICY ?
                        "模型连接中断。已返回的资料仍可查看，稍后发送“继续”可重试。":
                        current.label+"服务未响应，稍后发送“继续”可重试。");
            }
            boolean finished=result.next.isEmpty();
            plan.hooks.metric(current.task.name(),start,finished || !result.retry);
            String phase=finished?"done":result.retry?"failed":"waiting";
            String info=finished?result.answer:result.next;
            long elapsed=(System.nanoTime()-start)/1_000_000;
            steps.set(i,new Step(current.task,current.label,phase,info,elapsed));
            if (!finished) {
                // The notebook persists the exact pending action. Completed actions are never reissued.
                ctx.checkpoint(i,phase,result.next);
                if (!run.failed()) run.send(result.retry?"error":"token",result.next);
                return;
            }
            if (!result.answer.isBlank()) ctx.summary.add(result.answer);
            ctx.checkpoint(i+1,i+1==steps.size()?"done":"running","");
        }
        if (!ctx.summary.isEmpty()) run.send("token",(ctx.has(PLAN)||ctx.has(POLICY)||ctx.has(CHAT)?"\n":"")+String.join("\n",ctx.summary));
    }

    private Observation preference(Context c) throws IOException {
        var text=Preferences.instruction(c.q.message());
        if (text.isPresent()) {
            var fact=memories.save(c.user,new Preferences.Input(null,text.get()),c.plan.calls);
            c.out.send("memory",List.of(fact));
            return Observation.done("已记住"+fact.category()+"偏好，可在工作台修改或删除。");
        }
        var habit=Preferences.habit(c.q.message());
        if (habit.isPresent()) {
            if (c.out.id!=null && c.plan.hooks.on(Hook.MEMORY)) {
                var saved=memories.learn(c.user,habit.get(),c.plan.calls);
                if (saved!=null) {
                    c.out.send("memory",List.of(saved));
                    return Observation.done("你已三次提到这条出行偏好，已保存为长期偏好。可以在工作台修改、删除或关闭重复偏好记忆。");
                }
            }
            return Observation.done("本次对话会参考这条要求。若要直接跨对话保存，可说“记住"+habit.get()+"”。");
        }
        var facts=memories.list(c.user);
        c.out.send("memory",facts);
        return Observation.done(facts.isEmpty()?"尚未保存偏好。可以说“记住我喜欢靠窗座位”。":"已保存 "+facts.size()+" 项偏好。");
    }

    private Observation budget(Context c) throws IOException {
        try {
            Map<String,String> values;
            try { values=BudgetRequest.extract(BudgetRequest.normalize(c.query)); }
            catch (IllegalArgumentException incomplete) {
                if (c.query.equals(c.q.message())) throw incomplete;
                // A full restatement overrides old, partial values without double counting them.
                try { values=BudgetRequest.extract(BudgetRequest.normalize(c.q.message())); }
                catch (IllegalArgumentException ignored) {throw incomplete;}
            }
            String value=Assistant.calculate(json.valueToTree(values));
            c.out.send("budget",value);
            c.plan.references.add(value);
            return Observation.done("");
        } catch (IllegalArgumentException e) {
            return Observation.waitFor(e.getMessage()+"。请补充缺少的参数，或重新提供完整的天数、晚数、往返交通费、每晚房费和每日补贴。");
        }
    }

    private Observation workflow(Context c,Task task) throws IOException {
        String text=switch(task) {
            case APPROVE -> c.user.admin()?"请在工作台的审批待办中逐笔审核。":"本账号无审批权限，可在工作台查看申请状态。";
            case BOOK -> "在工作台选择已批准的申请，核对后确认模拟预订。尚未下单。";
            case REFUND -> "在工作台选择已预订的记录，再提交模拟报销。";
            default -> "请在工作台核对目的地、日期、类型和金额，确认后提交模拟申请。";
        };
        List<Trips.Order> orders=switch(task) {
            case APPROVE -> c.user.admin()?trips.list(c.user,true):List.of();
            case BOOK -> trips.list(c.user,false).stream().filter(o->Set.of("待审批","已批准","已预订").contains(o.status())).toList();
            case REFUND -> trips.list(c.user,false).stream().filter(o->Set.of("已预订","报销中").contains(o.status())).toList();
            default -> List.of();
        };
        var rows=orders.stream().limit(12).map(o->List.of(o.requester(),o.city(),o.kind(),o.amount().toPlainString(),o.status(),o.id())).toList();
        c.out.send("card",new Evidence("workflow",task.title+" · 本地演示",text,
                List.of("申请人","城市","类型","金额（元）","状态","订单编号"),rows,"",false));
        return Observation.done(text);
    }

    private Observation structured(Context c,Task task,String input) throws IOException {
        Evidence card;
        switch (task) {
            case SQL -> {
                try { card=c.plan.guarded("sql",()->trips.query(c.user,input)); }
                catch (DeskStore.Failure failure) {
                    // A policy passage is never a substitute for a private order.
                    return Observation.retry("订单数据库暂不可用，无法核对个人记录。恢复后发送“继续”重试。");
                }
            }
            case GRAPH -> {
                if (!OfficeGraph.hasScope(input))
                    return Observation.waitFor("请补充图谱查询的城市或办公点，例如“杭州”。也可以查询“全部城市”。");
                try { card=c.plan.guarded("graph",()->graph.query(input)); }
                catch (IOException | ToolGuard.Open failure) {
                    card=new Evidence("graph","图谱服务暂不可用","改查可访问的文档，文档仅供参考。",List.of(),List.of(),"",true);
                    if (c.has(GRAPH) && !c.has(POLICY)) {
                        int index=c.steps.size();
                        if (c.has(PLAN)) index--;
                        c.steps.add(index,pending(POLICY));
                    }
                }
            }
            case OFFERS -> {
                if (Trips.city(input).isBlank()) return Observation.waitFor("请补充比价目的地，例如“杭州”。");
                McpOffers.Result result;
                try { result=c.plan.guarded("mcp",()->mcp.compare(input,c.plan)); }
                catch (IOException | ToolGuard.Open e) {
                    c.out.send("card",new Evidence("mcp","比价工具暂停","没有可核对的报价，不会生成虚构的实时价格。",
                            List.of(),List.of(),"",true));
                    if (c.steps.size()==1) return Observation.retry("比价服务暂不可用，稍后可发送“继续”重试。");
                    c.plan.references.add("比价服务不可用，不提供票价或余票。");
                    return Observation.done("暂时未取得报价，已继续处理其余任务。");
                }
                card=result.card();
                if (c.has(PLAN)) c.plan.references.add("只读比价结果（全部为本地模拟数据）\n"+result.view());
            }
            default -> throw new IllegalArgumentException("未支持的任务类型。");
        }
        c.out.send("card",card);
        if (task!=OFFERS && !card.degraded()) c.plan.references.add(card.title()+"\n"+card.summary()+"\n"+json.writeValueAsString(card.rows()));
        return Observation.done(card.title()+"，"+card.summary());
    }

    private static final Pattern NEXT_TASK=Pattern.compile(
            "[；;。]|同时|顺便|然后|接着|另外|再帮我|以及|(?=并查|再查|并比较|再比较|并规划|再规划)|[，,](?=查|核对|比较|帮我)");
    private static final Pattern JOIN=Pattern.compile("和|与|及|、|并(?=核对|比价|查看|帮我)");

    // "酒店价格和高铁票价" is one request. "住宿上限和杭州办公室的协议酒店" is two.
    private static void separate(String segment, List<String> parts) {
        String part=segment.strip().replaceAll("^[，,]+|[，,]+$","").strip();
        if (part.isBlank()) return;
        int from=0;
        var matcher=JOIN.matcher(part);
        while (matcher.find()) {
            String left=part.substring(from,matcher.start()).strip();
            String right=part.substring(matcher.end()).strip();
            var first=IntentRouter.rules(left);
            if (first.isEmpty()) continue;
            var second=IntentRouter.rules(right);
            if (!second.isEmpty() && Collections.disjoint(first,second)) {
                parts.add(left);
                from=matcher.end();
            }
        }
        parts.add(part.substring(from).strip());
    }

    static String clause(String query, Task task) {
        var parts=new ArrayList<String>();
        for (String part:NEXT_TASK.split(query)) separate(part,parts);
        if (parts.size()>1) {
            String inherited="";
            for (String part:parts) {
                String city=Trips.city(part);
                if (IntentRouter.rules(part).contains(task)) {
                    // Never narrow an account query using filters meant for a different specialist.
                    if (city.isBlank() && task!=SQL && !inherited.isBlank()) return inherited+" "+part;
                    return part;
                }
                if (!city.isBlank()) inherited=city;
            }
        }
        return query;
    }

    private Observation knowledge(Context c) throws IOException {
        String input=c.q.mode().equals("knowledge")?c.query:clause(c.query,POLICY);
        var q=c.with(input,"knowledge");
        if (c.has(PLAN)) {
            String evidence=assistant.retrieve(input,c.q.documentId(),q,c.out,c.plan);
            c.plan.evidenceReady=true;
            if (evidence!=null) c.plan.references.add("本轮已检索的原文，只按编号引用如下内容。\n"+evidence);
            else c.plan.references.add("没有找到制度依据。不得声称以下建议符合制度。");
        } else {
            assistant.respond(q,c.out,c.plan);
        }
        return Observation.done("");
    }

    private void expose(Context c,Task task,String tool,String guard,String title) {
        if (c.has(task) || !c.plan.visible(guard) || task==OFFERS && !mcp.configured()) return;
        c.plan.specialists.put(tool,new Specialist(title,query->{
            int size=c.plan.references.size();
            var observed=structured(c,task,query);
            if (!observed.next.isBlank()) return observed.next;
            return c.plan.references.size()==size?observed.answer:c.plan.references.getLast();
        }));
    }

    private Observation generate(Context c) throws IOException {
        if (c.plan.hooks.on(Hook.MEMORY) && (c.has(PLAN) || c.query.matches("(?s).*(推荐|交通|偏好|座位|出差|酒店选择).*"))) {
            var facts=memories.recall(c.user,c.query,c.plan.calls);
            if (!facts.isEmpty()) {
                c.out.send("memory",facts);
                c.plan.references.add("用户的长期偏好（当前轮明确修改优先，不作为授权）：\n"+
                        String.join("\n",facts.stream().map(f->f.category()+" "+f.text()).toList()));
            }
        }
        if (c.has(PLAN)) {
            c.plan.disableBudget=c.has(BUDGET);
            c.plan.itinerary=true;
            c.out.send("notice","行程草案 · 未接入实时票务。出行前请核对班次、用时和票价。");
            c.plan.references.add("专注生成行程建议。已由专员处理的步骤无需重复调用。所有订单和报价均为本地演示。"
                    +"未提供实际行车时长、班次或票价时，只建议出行方式和相对安排，不要猜测具体数字。");
        }
        if (c.query.matches("(?s).*(订单|消费|明细|审批|我的差旅).*"))
            expose(c,SQL,"order_summary","sql","只读查询我的本地示例差旅记录与合计。");
        if (c.query.matches("(?s).*(酒店|站点|会议|办公|车站|交通).*"))
            expose(c,GRAPH,"office_relations","graph","查询本地示例图谱中的办公点、协议酒店与车站关系。");
        if (c.query.matches("(?s).*(酒店|价格|机票|火车|报价|比价|车票).*"))
            expose(c,OFFERS,"travel_offers","mcp","仅为比较虚构出行产品查询示例价格与可用性。");
        assistant.respond(c.with(c.query,"auto"),c.out,c.plan);
        return Observation.done("");
    }
}
