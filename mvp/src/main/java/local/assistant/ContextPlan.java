package local.assistant;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Per-request transformations. Neither the history nor the original tool response is mutated. */
final class ContextPlan {
    record Options(Boolean foldSkills, Boolean compactTools, Boolean autoSummary, Integer threshold,
                   boolean skillLoaded, boolean reloadSkill) {
        static final Options DEFAULT = new Options(true, true, true, null, false, false);
        void validate() {
            if (threshold != null && (threshold < 256 || threshold > 4800)) {
                throw new IllegalArgumentException("自动摘要阈值须在 256 到 4800 Token 之间。");
            }
        }
    }
    record Change(String action, int before, int after) {
        static final Change NONE = new Change("none", 0, 0);
    }
    record Trace(String estimator, boolean stablePrefix, Change skill, Change tools, Change history,
                 int threshold, int protectedFacts, List<String> warnings) {}

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd EEEE HH:mm", Locale.CHINA);
    private static final Pattern PLAN = Pattern.compile("行程|差旅规划|安排.{0,12}出差|出差.{0,12}安排|规划.{0,12}路线");
    private static final Pattern RELOAD = Pattern.compile("(重新加载|重读|重新阅读).{0,6}行程(规划)?指南");
    private static final String GUIDE = readGuide();
    private static final String FOLDED = "行程规划指南已读，正文已折叠。需要核对细则时可调用 load_trip_guide 重新加载。";

    final List<TokenUsage.Call> calls = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    Map<String, KnowledgeBase.Doc> access;
    java.util.function.Consumer<KnowledgeBase.Retrieval> beforeSources=results->{};
    final List<String> references = new ArrayList<>();
    final Map<String,Assistant.Specialist> specialists = new LinkedHashMap<>();
    HookBus.Round hooks;
    boolean disableBudget, evidenceReady, skipHistory, itinerary;
    boolean visible(String name) { return hooks==null || hooks.visible(name); }
    <T> T guarded(String name,HookBus.Operation<T> call) throws IOException {
        return hooks==null?call.call():hooks.use(name,call);
    }
    final Options options;
    final PromptSizer sizes;
    final int threshold;
    private boolean stablePrefix;
    private Change skill = Change.NONE;
    Change tools = Change.NONE;
    Change history = Change.NONE;
    int protectedFacts;

    ContextPlan(Options options, PromptSizer sizes, int defaultThreshold) {
        this.options = options;
        this.sizes = sizes;
        this.threshold = options.threshold == null ? defaultThreshold : options.threshold;
    }

    private static String readGuide() {
        try {
            return new ClassPathResource("skills/itinerary/SKILL.md").getContentAsString(UTF_8).strip();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    // P0. The stable instruction is always the first message. Freeze dynamic data for this turn.
    List<Object> prefix(String system, Clock clock) {
        stablePrefix = true;
        var messages = new ArrayList<Object>();
        messages.add(new Assistant.Message("system", system));
        messages.add(new Assistant.Message("system", "当前时间（北京时间） " + TIME.format(ZonedDateTime.now(clock))));
        return messages;
    }

    // P1. Only a previously loaded, application-owned guide can be folded. No arbitrary file paths.
    void addGuide(List<Object> messages, String question) {
        boolean reload = options.reloadSkill || RELOAD.matcher(question).find();
        if (!reload && !options.skillLoaded && !itinerary && !PLAN.matcher(question).find()) return;
        boolean fold = options.skillLoaded && !reload && !Boolean.FALSE.equals(options.foldSkills);
        String text = fold ? FOLDED : GUIDE;
        String action = fold ? "folded" : reload ? "reloaded" : options.skillLoaded ? "retained" : "loaded";
        skill = new Change(action, sizes.count(GUIDE), sizes.count(text));
        messages.add(new Assistant.Message("system", text));
    }

    void toolSize(String action,int before,int after) {
        String state=tools.before>tools.after || before>after?"compacted":action;
        tools=new Change(state,tools.before+before,tools.after+after);
    }

    boolean folded() { return skill.action.equals("folded"); }

    String reload() {
        skill = new Change("reloaded", skill.before, skill.before);
        return GUIDE;
    }

    Trace trace() {
        boolean used = stablePrefix && calls.stream().anyMatch(c -> c.stage().equals("chat"));
        return new Trace(sizes.name(), used, skill, tools, history, threshold, protectedFacts, List.copyOf(warnings));
    }
}
