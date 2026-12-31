package tangyuan.api;

import tangyuan.core.KineticGroupData;

/**
 * Public API handle for a GPU-evaluated parametric kinetic instance group (API 1.2).
 * Allows adapters (such as Tourbillon) to upload static rotating/scrolling instance parameters
 * once and evaluate frustum culling, quaternion transforms, and UV scroll entirely in GL 4.3 compute.
 */
public final class TangyuanKineticGroup {
    public static final int MODE_SKIP = KineticGroupData.MODE_SKIP;
    public static final int MODE_ROTATING = KineticGroupData.MODE_ROTATING;
    public static final int MODE_SCROLLING = KineticGroupData.MODE_SCROLLING;
    public static final int FLOATS_PER_INSTANCE = KineticGroupData.WORDS_PER_INSTANCE;

    private final KineticGroupData raw;

    private TangyuanKineticGroup() {
        this.raw = new KineticGroupData();
    }

    public static TangyuanKineticGroup create() {
        return new TangyuanKineticGroup();
    }

    KineticGroupData unwrap() {
        return raw;
    }

    public void beginWrite(int capacity) {
        raw.beginWrite(capacity);
    }

    public void writeRotating(
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float ax, float ay, float az,
            float offsetDeg, float speedDegPerSec,
            int rgba8, int light, int overlay
    ) {
        raw.writeRotating(x, y, z, qx, qy, qz, qw, ax, ay, az, offsetDeg, speedDegPerSec, rgba8, light, overlay);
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
        raw.writeScrolling(x, y, z, qx, qy, qz, qw, speedU, speedV, offsetU, offsetV,
                diffU, diffV, scaleU, scaleV, rgba8, light, overlay);
    }

    public void endWrite() {
        raw.endWrite();
    }

    public int instanceCount() {
        return raw.instanceCount();
    }

    public int version() {
        return raw.version();
    }

    public boolean isClosed() {
        return raw.isClosed();
    }

    public void close() {
        raw.close();
    }
}
