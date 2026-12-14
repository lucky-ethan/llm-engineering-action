package local.assistant;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

public final class KnowledgeBase implements AutoCloseable {
    public record Doc(String id, String name, int chunks, long bytes, int parents, String version) {}
    public record Hit(String id, String name, int section, String text) {}
    public record Match(int source, String parentChunkId, String version, int parent, int child, int siblingIndex, int siblingCount,
                        int start, int end, double score, String layer, Integer bm25Rank, Double bm25Score,
                        Integer vectorRank, Double cosine, Double rrfScore,
                        int originalRank, int finalRank, Double rerankScore) {}
    public record Trace(String cache, String store, int ttlSeconds, int l1Hits, int l2Hits, int l3Reads,
                        int missing, boolean cacheUnavailable, long micros, List<Match> matches,
                        HybridRanker.Recall recall, Reranker.Trace rerank, List<TokenUsage.Call> embeddingUsage) {}
    public record Retrieval(List<Hit> hits, Trace trace) {}
    static final class StaleDocument extends RuntimeException {
        StaleDocument() { super("这份文档已在其他页面更改，请刷新后再试。"); }
    }

    private record Chunk(Doc doc, Segments.Child child, Map<String, Integer> frequencies, int length, String passage) {}
    private record Entry(Doc doc, List<Segments.Parent> parents, List<Chunk> chunks, VectorIndex.Page page) {}
    static final int MIB = 1024 * 1024;
    private static final String CJK = "\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}";
    private static final Pattern WORD = Pattern.compile("([" + CJK + "]+)|[\\p{L}\\p{N}&&[^" + CJK + "]]+");
    private static final Set<String> STOP = Set.of("请问", "什么", "么是", "是什", "如何", "怎么", "多少",
            "哪些", "有没", "可以", "是否", "文档", "根据", "知识", "识库", "the", "is", "in", "a", "of", "what");

    private final SegmentStore store;
    private final ParentCache cache;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final VectorIndex vectors;
    private final Reranker reranker;
    private final double minCosine;

    public KnowledgeBase(Path directory) throws IOException {
        this(new FileSegments(directory), new ParentCache.Local());
    }

    KnowledgeBase(SegmentStore store, ParentCache.Shared shared) throws IOException {
        this(store, shared, null, 0.40);
    }

    KnowledgeBase(SegmentStore store, ParentCache.Shared shared, EmbeddingModel model, double minCosine) throws IOException {
        this(store, shared, model, minCosine, null, null);
    }

    KnowledgeBase(SegmentStore store, ParentCache.Shared shared, EmbeddingModel model, double minCosine,
                  VectorDatabase database, Reranker reranker) throws IOException {
        this.store = store;
        this.cache = new ParentCache(shared, store);
        this.vectors = new VectorIndex(model, store, lock.readLock(), database);
        this.reranker = reranker;
        this.minCosine = minCosine;
        try {
            if (!Double.isFinite(minCosine) || minCosine < 0 || minCosine > 1) {
                throw new IllegalArgumentException("VECTOR_MIN_SCORE 必须在 0 到 1 之间。");
            }
            store.scan((name, bytes) -> {
                Entry entry = index(name, bytes, decode(bytes));
                entries.put(entry.doc.id, entry);
            });
            // Reserve the complete library before a restored page can trigger cleanup in Qdrant.
            entries.values().forEach(entry -> entry.page.reserve());
            if (database != null) database.start();
            entries.values().forEach(entry -> entry.page.ensure(null));
            if (reranker != null) reranker.warmUp();
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    public void close() {
        vectors.close();
        if (reranker != null) reranker.close();
        try { cache.close(); }
        finally { store.close(); }
    }

    VectorIndex.Status vectorStatus() { return vectorStatus(null); }
    VectorIndex.Status vectorStatus(Map<String, Doc> access) {
        lock.readLock().lock();
        try { return vectors.status(snapshot(null, access).stream().map(Entry::page).toList(), Reranker.statusOf(reranker)); }
        finally { lock.readLock().unlock(); }
    }

    public List<Doc> list() {
        lock.readLock().lock();
        try { return entries.values().stream().map(Entry::doc).toList(); }
        finally { lock.readLock().unlock(); }
    }

    public Doc add(String filename, byte[] bytes) throws IOException {
        return add(filename, bytes, null);
    }

    // null = unconditional (legacy API), empty string = create only, digest = replace this exact revision.
    Doc add(String filename, byte[] bytes, String expected) throws IOException {
        String text = decode(bytes);
        lock.writeLock().lock();
        try {
            Entry entry = index(filename, bytes, text);
            Entry prior = entries.get(entry.doc.id);
            if (expected != null && !expected.equals(prior == null ? "" : prior.doc.version)) {
                throw new StaleDocument();
            }
            store.put(entry.doc, bytes, text, entry.parents);
            Entry old = entries.put(entry.doc.id, entry);
            if (old != null) {
                old.page.retire();
                cache.evict(old.doc, old.parents);
            }
            // Only startup restores need reservations. A replacement must evict the old points
            // even if the embedding model is currently offline and no new vectors are produced.
            entry.page.ensure(null);
            return entry.doc;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean delete(String id) throws IOException {
        return delete(id, null);
    }

    boolean delete(String id, String expected) throws IOException {
        lock.writeLock().lock();
        try {
            Entry entry = entries.get(id);
            if (entry == null) return false;
            if (expected != null && !expected.equals(entry.doc.version)) throw new StaleDocument();
            store.delete(entry.doc);
            entries.remove(id);
            entry.page.retire();
            cache.evict(entry.doc, entry.parents);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    static String decode(byte[] bytes) {
        if (bytes == null || bytes.length > MIB) throw new IllegalArgumentException("单份文档不能超过 1 MiB");
        String text;
        try {
            text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("请上传 UTF-8 编码的文本文件");
        }
        text = text.replaceFirst("^\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.isBlank() || text.chars().anyMatch(c -> Character.isISOControl(c) && !Character.isWhitespace(c))) {
            throw new IllegalArgumentException("请上传非空的纯文本文档");
        }
        return text;
    }

    private Entry index(String name, byte[] bytes, String text) {
        if (name == null || !SegmentStore.supported(name) || name.startsWith(".") || !name.equals(name.strip())
                || name.contains("/") || name.contains("\\") || name.chars().anyMatch(Character::isISOControl)
                || name.getBytes(UTF_8).length > 240) {
            throw new IllegalArgumentException("请使用有效的 .md 或 .txt 文件名");
        }
        String id = digest(Normalizer.normalize(name, Normalizer.Form.NFC).getBytes(UTF_8));
        // Canonically equivalent filenames must replace the same physical file on every OS.
        if (entries.containsKey(id)) name = entries.get(id).doc.name;
        long used = 0;
        for (Entry entry : entries.values()) {
            if (entry.doc.id.equals(id)) continue;
            if (entry.doc.name.equalsIgnoreCase(name)) throw new IllegalArgumentException("已有同名文档，请保持大小写一致");
            used += entry.doc.bytes;
        }
        if ((entries.size() >= 50 && !entries.containsKey(id)) || used + bytes.length > 8L * MIB) {
            throw new IllegalArgumentException("知识库最多保存 50 份文档，总大小不能超过 8 MiB");
        }
        var segments = new Segments(text);
        int existing = entries.values().stream().filter(e -> !e.doc.id.equals(id)).mapToInt(e -> e.doc.chunks).sum();
        if (existing + segments.children().size() > 16384) throw new IllegalArgumentException("知识库最多保存 16384 个子段");
        var doc = new Doc(id, name, segments.children().size(), bytes.length, segments.parents().size(), digest(bytes));
        List<Chunk> chunks = new ArrayList<>();
        List<String> passages = new ArrayList<>();
        for (var child : segments.children()) {
            String title = child.parent().headings();
            String passage = title + child.text(text);
            if (vectors.enabled()) passages.add(passage);
            var frequencies = terms(passage);
            terms(title).keySet().forEach(t -> frequencies.merge(t, 1, Integer::sum));
            int length = frequencies.values().stream().mapToInt(Integer::intValue).sum();
            chunks.add(new Chunk(doc, child, frequencies, length, passage));
        }
        return new Entry(doc, segments.parents(), chunks, vectors.new Page(doc, passages));
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Integer> terms(String text) {
        Map<String, Integer> counts = new HashMap<>();
        var words = WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
        while (words.find()) {
            if (words.start(1) < 0) {
                counts.merge(words.group(), 1, Integer::sum);
            } else {
                int[] points = words.group().codePoints().toArray();
                for (int i = 1; i < points.length; i++) counts.merge(new String(points, i - 1, 2), 1, Integer::sum);
            }
        }
        return counts;
    }

    public List<Hit> search(String query, int limit) throws IOException {
        return retrieve(query, limit, null).hits();
    }

    public Retrieval retrieve(String query, int limit, String documentId) throws IOException {
        return retrieve(query, limit, documentId, vectors.enabled() ? "hybrid" : "bm25");
    }

    private List<Entry> snapshot(String documentId, Map<String, Doc> access) {
        java.util.function.Predicate<Entry> visible = e -> access == null ||
                access.containsKey(e.doc.id) && e.doc.version.equals(access.get(e.doc.id).version);
        if (documentId == null) {
            return entries.values().stream().filter(visible).sorted(Comparator.comparing(e -> e.doc.name)).toList();
        }
        Entry selected = entries.get(documentId);
        if (selected == null || !visible.test(selected)) throw new IllegalArgumentException("所选文档已删除，请重新选择。");
        return List.of(selected);
    }

    public Retrieval retrieve(String query, int limit, String documentId, String retrievalMode) throws IOException {
        return retrieve(query, limit, documentId, retrievalMode, null);
    }

    public Retrieval retrieve(String query, int limit, String documentId, String retrievalMode, Boolean rerank) throws IOException {
        return retrieve(query, limit, documentId, retrievalMode, rerank, new ArrayList<>());
    }

    Retrieval retrieve(String query, int limit, String documentId, String retrievalMode, Boolean rerank,
                       List<TokenUsage.Call> embeddings) throws IOException {
        return retrieve(query, limit, documentId, retrievalMode, rerank, embeddings, null);
    }

    Retrieval retrieve(String query, int limit, String documentId, String retrievalMode, Boolean rerank,
                       List<TokenUsage.Call> embeddings, Map<String, Doc> access) throws IOException {
        String mode = HybridRanker.mode(retrievalMode);
        long started = System.nanoTime();
        for (int attempt = 0; attempt < 2; attempt++) {
            List<Entry> selected;
            lock.readLock().lock();
            try { selected = snapshot(documentId, access); }
            finally { lock.readLock().unlock(); }

            // Score immutable children outside the lock. Uploads never wait on Ollama, Qdrant or BGE.
            var chunks = selected.stream().flatMap(e -> e.chunks.stream()).toList();
            double[] lexical = null;
            VectorIndex.Scores semantic = null;
            if (query != null && !query.isBlank() && limit > 0 && !chunks.isEmpty()) {
                if (!mode.equals("vector")) {
                    var keywords = terms(query).keySet();
                    keywords.removeAll(STOP);
                    if (!keywords.isEmpty()) lexical = scores(chunks, keywords);
                }
                if (!mode.equals("bm25")) {
                    semantic = vectors.score(query.strip(), selected.stream().map(Entry::page).toList(),
                            HybridRanker.window(limit), embeddings);
                }
            }
            var ranking = HybridRanker.rank(mode, lexical, semantic, vectors.modelName(), minCosine, limit);
            var ordered = Reranker.apply(reranker, rerank, query, ranking.candidates(), i -> chunks.get(i).passage);
            lock.readLock().lock();
            try {
                // Never expand a candidate using a newer or deleted version of its parent.
                if (!selected.equals(snapshot(documentId, access))) continue;
                var lookups = cache.new Lookup();
                List<Hit> results = new ArrayList<>();
                List<Match> matches = new ArrayList<>();
                expand(chunks, ordered.matches(), limit, lookups, results, matches);
                if (access != null) results.replaceAll(h -> new Hit(h.id(), access.get(h.id()).name(), h.section(), h.text()));
                return new Retrieval(results, new Trace(cache.name(), store.name(), ParentCache.TTL_SECONDS,
                        lookups.l1Hits, lookups.l2Hits, lookups.l3Reads, lookups.missing, lookups.unavailable,
                        (System.nanoTime() - started) / 1000, matches, ranking.recall(), ordered.trace(), List.copyOf(embeddings)));
            } finally {
                lock.readLock().unlock();
            }
        }
        throw new IllegalArgumentException("检索过程中知识库已更新，请重新查询。");
    }

    // Rank children, use the highest-scoring child for ordering, and emit each complete parent only once.
    private static void expand(List<Chunk> chunks, List<Reranker.Ranked> ranked, int limit, ParentCache.Lookup lookups,
                               List<Hit> results, List<Match> matches) throws IOException {
        Map<String, Integer> sourceIds = new HashMap<>();
        for (var item : ranked) {
            var rank = item.candidate();
            Chunk candidate = chunks.get(rank.index());
            var doc = candidate.doc;
            var child = candidate.child;
            var parent = child.parent();
            String key = parent.key(doc);
            Integer source = sourceIds.get(key);
            if (source == null && results.size() + lookups.missing >= limit) continue;
            var read = lookups.read(doc, parent);
            if (read.value().isEmpty()) continue;
            if (source == null) {
                results.add(new Hit(doc.id, doc.name, child.number(), read.value()));
                source = results.size();
                sourceIds.put(key, source);
            }
            matches.add(new Match(source, key, doc.version(), parent.number(), child.number(), child.index(), child.total(),
                    child.startInParent(), child.endInParent(), rank.score(), read.layer(), rank.bm25Rank(),
                    rank.bm25Score(), rank.vectorRank(), rank.cosine(), rank.rrfScore(),
                    item.originalRank(), item.finalRank(), item.logit()));
        }
    }

    private static double[] scores(List<Chunk> chunks, Set<String> keywords) {
        double average = Math.max(1, chunks.stream().mapToInt(Chunk::length).average().orElse(0));

        // BM25, k1=1.2 and b=0.75. Only matching chunks can become citations.
        double[] scores = new double[chunks.size()];
        for (String term : keywords) {
            long df = chunks.stream().filter(c -> c.frequencies.containsKey(term)).count();
            if (df == 0) continue;
            double idf = Math.log1p((chunks.size() - df + 0.5) / (df + 0.5));
            for (int i = 0; i < chunks.size(); i++) {
                Chunk chunk = chunks.get(i);
                int tf = chunk.frequencies.getOrDefault(term, 0);
                double norm = 1.2 * (0.25 + 0.75 * chunk.length / average);
                scores[i] += idf * tf * 2.2 / (tf + norm);
            }
        }
        return scores;
    }
}
