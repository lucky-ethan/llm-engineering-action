package local.assistant;

import java.util.List;

/** Structured facts are displayed directly. Only passages participate in vector/lexical reranking. */
record Evidence(String source, String title, String summary, List<String> columns, List<List<String>> rows,
                String query, boolean degraded) {
    Evidence { columns = List.copyOf(columns); rows = List.copyOf(rows); }
    static Evidence note(String source, String title, String summary) {
        return new Evidence(source,title,summary,List.of(),List.of(),"",false);
    }
}
