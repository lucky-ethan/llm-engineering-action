package local.assistant;

import java.nio.ByteBuffer;
import java.util.HexFormat;

import static java.nio.charset.StandardCharsets.UTF_8;

/** A versioned, disposable matrix. It contains child vectors only, no queries or source text. */
record VectorData(String key, float[][] rows) {
    private static final int HEADER = 32 + 2 * Integer.BYTES;
    private static final int CHECKSUM = 32;

    static String key(KnowledgeBase.Doc doc, String model, String digest) {
        // Change the schema when modifying the splitter, document prefix or encoding.
        return KnowledgeBase.digest(("children-v1\n" + doc.id() + "\n" + doc.version() + "\n" + model + "\n" + digest)
                .getBytes(UTF_8));
    }

    int dimensions() { return rows[0].length; }

    static int maxBytes(int children) {
        return HEADER + children * VectorIndex.MAX_DIMENSIONS * Float.BYTES + CHECKSUM;
    }

    byte[] encode() {
        var buffer = ByteBuffer.allocate(HEADER + rows.length * dimensions() * Float.BYTES + CHECKSUM);
        buffer.put(HexFormat.of().parseHex(key)).putInt(rows.length).putInt(dimensions());
        for (float[] vector : rows) for (float value : vector) buffer.putFloat(value);
        buffer.put(checksum(buffer.array()));
        return buffer.array();
    }

    static VectorData decode(byte[] data, String key, int children) {
        if (data == null || data.length < HEADER + CHECKSUM || data.length > maxBytes(children)) return null;
        var buffer = ByteBuffer.wrap(data);
        byte[] id = new byte[32];
        buffer.get(id);
        if (!key.equals(HexFormat.of().formatHex(id)) || buffer.getInt() != children) return null;
        int dim = buffer.getInt();
        if (dim < 1 || dim > VectorIndex.MAX_DIMENSIONS || buffer.remaining() != children * dim * Float.BYTES + CHECKSUM
                || !java.util.Arrays.equals(data, data.length - CHECKSUM, data.length, checksum(data), 0, CHECKSUM)) {
            return null;
        }
        float[][] rows = new float[children][dim];
        for (float[] vector : rows) {
            double norm = 0;
            for (int i = 0; i < dim; i++) {
                float value = buffer.getFloat();
                vector[i] = value;
                norm += (double) value * value;
            }
            if (!Double.isFinite(norm) || Math.abs(norm - 1) > .001) return null;
        }
        return new VectorData(key, rows);
    }

    private static byte[] checksum(byte[] data) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            hash.update(data, 0, data.length - CHECKSUM);
            return hash.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
