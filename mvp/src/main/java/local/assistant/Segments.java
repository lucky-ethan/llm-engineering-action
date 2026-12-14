package local.assistant;

import java.util.*;
import java.util.regex.Pattern;

/** Positions refer to normalized UTF-16 text, so source ranges can be used directly by the browser. */
final class Segments {
    static final int MAX_CHILDREN = 4096;
    private static final int PARENT = 1500, CHILD = 480, OVERLAP = 64;
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})[ \\t]+(.{1,100})$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");

    record Parent(int number, String headings, int start, int end) {
        String text(String document) { return headings + document.substring(start, end); }
        String key(KnowledgeBase.Doc doc) {
            // Include the splitter revision, document identity and content digest, never the filename.
            return "traveldesk:parent:v1:" + doc.id() + ":" + doc.version() + ":" + number;
        }
    }
    record Child(int number, Parent parent, int index, int total, int from, int to) {
        String text(String document) { return document.substring(from, to); }
        int startInParent() { return parent.headings.length() + from - parent.start; }
        int endInParent() { return startInParent() + to - from; }
    }
    private record Range(int start, int end) {}

    private final String text;
    private final List<Parent> parents = new ArrayList<>();
    private final List<Child> children = new ArrayList<>();
    private final NavigableMap<Integer, Integer> fences = new TreeMap<>();

    Segments(String text) {
        this.text = text;
        String[] headings = new String[6];
        Arrays.fill(headings, "");
        int start = 0, fenceStart = -1;
        String marker = "";
        for (int line = 0; line < text.length();) {
            int end = text.indexOf('\n', line);
            if (end < 0) end = text.length();
            String value = text.substring(line, end);
            var delimiter = FENCE.matcher(value);
            if (delimiter.matches()) {
                String token = delimiter.group(1);
                if (fenceStart < 0) {
                    marker = token;
                    fenceStart = line;
                } else if (token.startsWith(marker) && delimiter.group(2).isBlank()) {
                    fences.put(fenceStart, end);
                    fenceStart = -1;
                }
            } else if (fenceStart < 0) {
                var heading = HEADING.matcher(value);
                if (heading.matches()) {
                    section(String.join("", headings), start, line);
                    int depth = heading.group(1).length();
                    headings[depth - 1] = value + "\n";
                    Arrays.fill(headings, depth, 6, "");
                    start = Math.min(text.length(), end + 1);
                }
            }
            line = end + 1;
        }
        if (fenceStart >= 0) fences.put(fenceStart, text.length());
        section(String.join("", headings), start, text.length());
        if (parents.isEmpty()) section("", 0, text.length());
    }

    List<Parent> parents() { return parents; }
    List<Child> children() { return children; }

    private void section(String headings, int start, int end) {
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) end--;
        for (Range range : windows(start, end, PARENT)) {
            Parent parent = new Parent(parents.size() + 1, headings, range.start, range.end);
            parents.add(parent);
            var parts = windows(range.start, range.end, CHILD);
            for (int i = 0; i < parts.size(); i++) {
                if (children.size() >= MAX_CHILDREN) throw new IllegalArgumentException("单份文档不能超过 4096 个子段");
                Range part = parts.get(i);
                children.add(new Child(children.size() + 1, parent, i + 1, parts.size(), part.start, part.end));
            }
        }
    }

    // Prefer a natural break. A whole code block may exceed the child target but never the parent bound.
    private List<Range> windows(int start, int end, int size) {
        List<Range> ranges = new ArrayList<>();
        while (start < end) {
            int stop = Math.min(start + size, end);
            boolean beforeFence = false;
            if (stop < end) {
                int minimum = start + size / 2;
                for (int i = stop - 1; i >= minimum; i--) {
                    if ("\n。！？".indexOf(text.charAt(i)) >= 0) {
                        stop = i + 1;
                        break;
                    }
                }
                var block = fences.floorEntry(stop);
                if (block != null && block.getValue() > stop && block.getValue() - block.getKey() <= PARENT) {
                    beforeFence = block.getKey() > start;
                    stop = beforeFence ? block.getKey() : Math.min(block.getValue(), end);
                }
                if (stop < end && Character.isLowSurrogate(text.charAt(stop))) stop--;
            }
            ranges.add(new Range(start, stop));
            if (stop == end) break;
            int next = beforeFence ? stop : Math.max(start + 1, stop - OVERLAP);
            var previous = fences.floorEntry(next);
            if (previous != null && previous.getValue() > next && previous.getValue() <= stop) next = previous.getValue();
            if (next < end && Character.isLowSurrogate(text.charAt(next))) next++;
            start = next;
        }
        return ranges;
    }
}
