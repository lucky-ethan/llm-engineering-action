package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

/** Counters contain no prompts, completions, file names or conversation identifiers. */
@Component
final class TokenUsage {
    record Call(String stage, String model, boolean completed, Long inputTokens, Long outputTokens,
                Long cachedTokens, Double firstTokenMs, Double totalMs, Double loadMs, Double promptMs,
                Double generationMs, Double tokensPerSecond) {
        boolean embedding() { return stage.equals("embedding") || stage.equals("index"); }
    }

    // Sums are for known measurements. Missing data is distinguished from a legitimate zero.
    record Totals(int calls, int failed, int incomplete, long inputTokens, long outputTokens, long totalTokens,
                  int cacheReports, long cachedTokens) {}
    record Snapshot(Instant since, Totals chat, Totals summaries, Totals embeddings, Totals indexing) {}
    record Report(Totals chat, Totals embeddings, List<Call> calls, ContextPlan.Trace governance) {}

    private static final class Counter {
        private int calls, failed, incomplete, cacheReports;
        private long input, output, cached;

        void add(Call call) {
            calls++;
            if (!call.completed) failed++;
            if (call.inputTokens == null || call.outputTokens == null) incomplete++;
            if (call.inputTokens != null) input += call.inputTokens;
            if (call.outputTokens != null) output += call.outputTokens;
            if (call.cachedTokens != null) {
                cacheReports++;
                cached += call.cachedTokens;
            }
        }

        Totals snapshot() {
            return new Totals(calls, failed, incomplete, input, output, input + output, cacheReports, cached);
        }
    }

    private Consumer<Call> sink;
    // The indexer may complete calls before the SQL journal has finished starting.
    private final java.util.ArrayDeque<Call> starting=new java.util.ArrayDeque<>();
    void subscribe(Consumer<Call> target) {
        List<Call> initial;
        synchronized (this) {
            sink=target;
            initial=List.copyOf(starting);
            starting.clear();
        }
        initial.forEach(target);
    }
    private void journal(Call call) {
        Consumer<Call> current;
        synchronized (this) {
            current=sink;
            if (current==null && call.stage.equals("index")) {
                if (starting.size()==2048) starting.removeFirst();
                starting.addLast(call);
            }
        }
        if (current!=null) current.accept(call);
    }
    private final Instant since = Instant.now();
    private final Counter chat = new Counter(), summaries = new Counter(), embeddings = new Counter(), indexing = new Counter();

    private synchronized void add(Call call) {
        if (call.stage.equals("index")) indexing.add(call);
        else if (call.embedding()) embeddings.add(call);
        else {
            chat.add(call);
            if (call.stage.equals("summary")) summaries.add(call);
        }
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(since, chat.snapshot(), summaries.snapshot(), embeddings.snapshot(), indexing.snapshot());
    }

    static Report report(List<Call> calls, ContextPlan.Trace trace) {
        var chat = new Counter();
        var queries = new Counter();
        for (Call call : calls) (call.embedding() ? queries : chat).add(call);
        return new Report(chat.snapshot(), queries.snapshot(), List.copyOf(calls), trace);
    }

    private static Long count(JsonNode frame, String key) {
        if (frame == null) return null;
        var value = frame.path(key);
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 ? value.longValue() : null;
    }

    private static Double millis(Long nanos) { return nanos == null ? null : nanos / 1_000_000.0; }

    /** One sample per HTTP call. Only Ollama's terminal frame is authoritative. */
    final class Sample implements AutoCloseable {
        private final String stage, model;
        private final Consumer<Call> consumer;
        private final long started = System.nanoTime();
        private Double first;
        private JsonNode terminal;
        private boolean completed;

        Sample(String stage, String model, Consumer<Call> consumer) {
            this.stage = stage;
            this.model = model;
            this.consumer = consumer;
        }

        void firstToken() {
            if (first == null) first = millis(System.nanoTime() - started);
        }

        void observe(JsonNode frame) { terminal = frame; }

        void finish(JsonNode frame) {
            observe(frame);
            completed = true;
        }

        public void close() {
            Long input = count(terminal, "prompt_eval_count");
            Long output = count(terminal, "eval_count");
            if (stage.equals("embedding") || stage.equals("index")) output = 0L;
            Long cached = count(terminal, "prompt_eval_cached_count");
            if (input == null || cached != null && cached > input) cached = null;
            Long duration = count(terminal, "eval_duration");
            Double speed = output == null || duration == null || duration == 0 ? null : output * 1e9 / duration;
            var call = new Call(stage, model, completed, input, output, cached, first,
                    millis(count(terminal, "total_duration")), millis(count(terminal, "load_duration")),
                    millis(count(terminal, "prompt_eval_duration")), millis(duration), speed);
            add(call);
            journal(call);
            if (consumer != null) consumer.accept(call);
        }
    }
}
