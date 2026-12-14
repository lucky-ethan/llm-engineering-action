package local.assistant;

import java.io.IOException;
import java.util.List;

/** An independent vector index. The versioned local matrices also serve as a repair source. */
interface VectorDatabase extends AutoCloseable {
    record Status(String backend, String state, int synced, String message) {}
    void start();
    void reserve(String docId);
    void publish(String docId, VectorData vectors);
    void remove(String docId);
    double[] search(List<VectorData> documents, float[] query, int limit) throws IOException, InterruptedException;
    Status status();
    void close();
}
