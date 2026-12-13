package local.assistant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** L3. A missing parent returns null; connectivity and disk errors must never be cached as a miss. */
interface SegmentStore extends AutoCloseable {
    interface Visitor { void accept(String name, byte[] bytes) throws IOException; }

    String name();
    void scan(Visitor visitor) throws IOException;
    void put(KnowledgeBase.Doc doc, byte[] raw, String text, List<Segments.Parent> parents) throws IOException;
    void delete(KnowledgeBase.Doc doc) throws IOException;
    String read(KnowledgeBase.Doc doc, Segments.Parent parent) throws IOException;
    byte[] loadVectors(KnowledgeBase.Doc doc) throws IOException;
    void saveVectors(KnowledgeBase.Doc doc, byte[] data) throws IOException;
    default void close() {}

    static boolean supported(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".txt");
    }
}

/** Keep the original file format. Only child word counts and offsets need to live in the index. */
final class FileSegments implements SegmentStore {
    private final Path directory;

    FileSegments(Path directory) throws IOException {
        this.directory = Files.createDirectories(directory);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("知识库目录不能是符号链接");
    }

    public String name() { return "file"; }

    public void scan(Visitor visitor) throws IOException {
        try (var files = Files.list(directory)) {
            for (var file : files.filter(f -> Files.isRegularFile(f, NOFOLLOW_LINKS)).sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(".") && SegmentStore.supported(name)) visitor.accept(name, bytes(file));
            }
        }
    }

    private byte[] bytes(Path file) throws IOException {
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            return input.readNBytes(KnowledgeBase.MIB + 1);
        }
    }

    public void put(KnowledgeBase.Doc doc, byte[] raw, String text, List<Segments.Parent> parents) throws IOException {
        Path target = directory.resolve(doc.name());
        if (Files.isSymbolicLink(target)) throw new IllegalArgumentException("不能覆盖符号链接");
        Path temporary = Files.createTempFile(directory, ".upload-", ".tmp");
        try {
            Files.write(temporary, raw);
            Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING);
            discardVectors(doc);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public void delete(KnowledgeBase.Doc doc) throws IOException {
        Files.deleteIfExists(directory.resolve(doc.name()));
        discardVectors(doc);
    }

    // Derived data is never scanned as a document. Only a SHA-256 identifier appears in its path.
    private Path vectorPath(KnowledgeBase.Doc doc) {
        return directory.resolve(".vectors-" + doc.id() + ".bin");
    }

    private void discardVectors(KnowledgeBase.Doc doc) {
        try {
            Files.deleteIfExists(vectorPath(doc));
        } catch (IOException ignored) {
            // The original has already been committed. A stale cache cannot pass the revision check.
        }
    }

    public byte[] loadVectors(KnowledgeBase.Doc doc) throws IOException {
        Path file = vectorPath(doc);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null;
        try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            int maxBytes = VectorData.maxBytes(doc.chunks());
            if (Files.size(file) > maxBytes) return null;
            return in.readNBytes(maxBytes + 1);
        }
    }

    public void saveVectors(KnowledgeBase.Doc doc, byte[] data) throws IOException {
        Path temp = Files.createTempFile(directory, ".vectors-", ".tmp");
        try {
            Files.write(temp, data);
            Files.move(temp, vectorPath(doc), ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public String read(KnowledgeBase.Doc doc, Segments.Parent parent) throws IOException {
        try {
            byte[] bytes = bytes(directory.resolve(doc.name()));
            if (!KnowledgeBase.digest(bytes).equals(doc.version())) {
                throw new IOException("知识库文件已被外部修改，请重新上传或重启服务。");
            }
            return parent.text(KnowledgeBase.decode(bytes));
        } catch (NoSuchFileException missing) {
            return null;
        }
    }
}
