package tangyuan.core;

import java.util.Arrays;

/**
 * Pure-Java CPU-side packed storage for a GPU-evaluated parametric kinetic instance group.
 * Each instance occupies {@value #WORDS_PER_INSTANCE} 32-bit words (80 bytes, std430 aligned = 5 x vec4).
 */
public final class KineticGroupData {
    public static final int MODE_SKIP = 0;
    public static final int MODE_ROTATING = 1;
    public static final int MODE_SCROLLING = 2;
    public static final int WORDS_PER_INSTANCE = 20;

    private int[] words = new int[0];
    private int count;
    private int writeCursor;
    private int version;
    private volatile boolean closed;

    public void beginWrite(int capacity) {
        int needed = Math.max(0, capacity) * WORDS_PER_INSTANCE;
        if (needed > words.length) {
            words = new int[needed];
        }
        writeCursor = 0;
    }

    private void ensureWritable() {
        int needed = (writeCursor + 1) * WORDS_PER_INSTANCE;
        if (needed > words.length) {
            int next = Math.max(needed, Math.max(WORDS_PER_INSTANCE * 16, words.length << 1));
            words = Arrays.copyOf(words, next);
        }
    }

    public void writeRotating(
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float ax, float ay, float az,
            float offsetDeg, float speedDegPerSec,
            int rgba8, int light, int overlay
    ) {
        ensureWritable();
        int o = writeCursor * WORDS_PER_INSTANCE;
        int[] w = words;
        w[o] = Float.floatToRawIntBits(x);
        w[o + 1] = Float.floatToRawIntBits(y);
        w[o + 2] = Float.floatToRawIntBits(z);
        w[o + 3] = Float.floatToRawIntBits((float) MODE_ROTATING);
        w[o + 4] = Float.floatToRawIntBits(qx);
        w[o + 5] = Float.floatToRawIntBits(qy);
        w[o + 6] = Float.floatToRawIntBits(qz);
        w[o + 7] = Float.floatToRawIntBits(qw);
        w[o + 8] = Float.floatToRawIntBits(ax);
        w[o + 9] = Float.floatToRawIntBits(ay);
        w[o + 10] = Float.floatToRawIntBits(az);
        w[o + 11] = Float.floatToRawIntBits(offsetDeg);
        w[o + 12] = Float.floatToRawIntBits(speedDegPerSec);
        w[o + 13] = 0;
        w[o + 14] = 0;
        w[o + 15] = 0;
        w[o + 16] = rgba8;
        w[o + 17] = light;
        w[o + 18] = overlay;
        w[o + 19] = 0;
        writeCursor++;
    }

    public void writeScrolling(
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float speedU, float speedV,
            float offsetU, float offsetV,
            float diffU, float diffV,
            float scaleU, float scaleV,
            int rgba8, int light, int overlay
    ) {
        ensureWritable();
        int o = writeCursor * WORDS_PER_INSTANCE;
        int[] w = words;
        w[o] = Float.floatToRawIntBits(x);
        w[o + 1] = Float.floatToRawIntBits(y);
        w[o + 2] = Float.floatToRawIntBits(z);
        w[o + 3] = Float.floatToRawIntBits((float) MODE_SCROLLING);
        w[o + 4] = Float.floatToRawIntBits(qx);
        w[o + 5] = Float.floatToRawIntBits(qy);
        w[o + 6] = Float.floatToRawIntBits(qz);
        w[o + 7] = Float.floatToRawIntBits(qw);
        w[o + 8] = Float.floatToRawIntBits(speedU);
        w[o + 9] = Float.floatToRawIntBits(speedV);
        w[o + 10] = Float.floatToRawIntBits(offsetU);
        w[o + 11] = Float.floatToRawIntBits(offsetV);
        w[o + 12] = Float.floatToRawIntBits(diffU);
        w[o + 13] = Float.floatToRawIntBits(diffV);
        w[o + 14] = Float.floatToRawIntBits(scaleU);
        w[o + 15] = Float.floatToRawIntBits(scaleV);
        w[o + 16] = rgba8;
        w[o + 17] = light;
        w[o + 18] = overlay;
        w[o + 19] = 0;
        writeCursor++;
    }

    public void endWrite() {
        count = writeCursor;
        version++;
    }

    public int[] words() {
        return words;
    }

    public int instanceCount() {
        return count;
    }

    public int version() {
        return version;
    }

    public boolean isClosed() {
        return closed;
    }

    public void close() {
        closed = true;
        count = 0;
        writeCursor = 0;
    }
}
