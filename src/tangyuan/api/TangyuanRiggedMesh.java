package tangyuan.api;

import java.util.Arrays;
import tangyuan.core.Mesh;
import tangyuan.vanilla.QuadMath;

/**
 * Immutable rigid-bone-palette skinned geometry handle exposed by Tangyuan's public API.
 * Each vertex carries an integer boneId indexing into a per-instance mat4 palette stored in SSBO binding 7.
 * Palette entry m03 (float index boneIndex * 16 + 3) encodes the per-bone illuminated flag (> 0.5 => FULL_BRIGHT).
 */
public final class TangyuanRiggedMesh {
    private final Mesh raw;

    private TangyuanRiggedMesh(Mesh raw) {
        this.raw = raw;
    }

    Mesh unwrap() {
        return raw;
    }

    public int vertexCount() {
        return raw.vertexCount;
    }

    public int boneCount() {
        return raw.boneCount;
    }

    public long estimatedBytes() {
        return raw.bytes();
    }

    /** Zeroes all 16 floats of a bone matrix so the bone collapses to degenerate hidden geometry. */
    public static void writeHiddenBone(float[] palette, int boneIndex) {
        int off = boneIndex * 16;
        Arrays.fill(palette, off, off + 16, 0.0f);
    }

    /** Marks a bone as illuminated (full-bright UV2 = 240,240) via the reserved m03 flag slot. */
    public static void markBoneIlluminated(float[] palette, int boneIndex) {
        palette[boneIndex * 16 + 3] = 1.0f;
    }

    /** Clears a bone's illuminated flag. */
    public static void clearBoneIlluminated(float[] palette, int boneIndex) {
        palette[boneIndex * 16 + 3] = 0.0f;
    }

    public static Builder builder(int quadCapacity, int boneCount) {
        if (boneCount <= 0) {
            throw new IllegalArgumentException("boneCount must be > 0, got " + boneCount);
        }
        return new Builder(Math.max(1, quadCapacity), boneCount);
    }

    public static final class Builder {
        private final int boneCount;
        private float[] data;
        private int[] boneIds;
        private int cursor;
        private int vertCursor;

        Builder(int quadCapacity, int boneCount) {
            this.boneCount = boneCount;
            this.data = new float[quadCapacity * 48];
            this.boneIds = new int[quadCapacity * 6];
        }

        private void ensureVerts(int floatsNeeded, int vertsNeeded) {
            if (cursor + floatsNeeded > data.length) {
                data = Arrays.copyOf(data, Math.max(data.length << 1, cursor + floatsNeeded));
            }
            if (vertCursor + vertsNeeded > boneIds.length) {
                boneIds = Arrays.copyOf(boneIds, Math.max(boneIds.length << 1, vertCursor + vertsNeeded));
            }
        }

        private void validateBoneId(int boneId) {
            if (boneId < 0 || boneId >= boneCount) {
                throw new IllegalArgumentException("boneId out of range [0," + boneCount + "): " + boneId);
            }
        }

        private void putVertex(float nx, float ny, float nz, float u, float v, float x, float y, float z, int boneId) {
            int o = cursor;
            data[o] = nx;
            data[o + 1] = ny;
            data[o + 2] = nz;
            data[o + 3] = u;
            data[o + 4] = v;
            data[o + 5] = x;
            data[o + 6] = y;
            data[o + 7] = z;
            cursor = o + 8;
            boneIds[vertCursor++] = boneId;
        }

        public Builder quadUnit(
                int boneId,
                float nx, float ny, float nz,
                float x0, float y0, float z0, float u0, float v0,
                float x1, float y1, float z1, float u1, float v1,
                float x2, float y2, float z2, float u2, float v2,
                float x3, float y3, float z3, float u3, float v3
        ) {
            validateBoneId(boneId);
            ensureVerts(48, 6);
            cursor = QuadMath.emitQuadUnit(data, cursor, nx, ny, nz,
                    x0, y0, z0, u0, v0,
                    x1, y1, z1, u1, v1,
                    x2, y2, z2, u2, v2,
                    x3, y3, z3, u3, v3);
            for (int i = 0; i < 6; i++) boneIds[vertCursor++] = boneId;
            return this;
        }

        public Builder quadPixels(
                int boneId,
                float nx, float ny, float nz,
                float x0, float y0, float z0, float u0, float v0,
                float x1, float y1, float z1, float u1, float v1,
                float x2, float y2, float z2, float u2, float v2,
                float x3, float y3, float z3, float u3, float v3
        ) {
            validateBoneId(boneId);
            ensureVerts(48, 6);
            cursor = QuadMath.emitQuad(data, cursor, nx, ny, nz,
                    x0, y0, z0, u0, v0,
                    x1, y1, z1, u1, v1,
                    x2, y2, z2, u2, v2,
                    x3, y3, z3, u3, v3);
            for (int i = 0; i < 6; i++) boneIds[vertCursor++] = boneId;
            return this;
        }

        public Builder triangleUnit(
                int boneId,
                float nx0, float ny0, float nz0, float u0, float v0, float x0, float y0, float z0,
                float nx1, float ny1, float nz1, float u1, float v1, float x1, float y1, float z1,
                float nx2, float ny2, float nz2, float u2, float v2, float x2, float y2, float z2
        ) {
            validateBoneId(boneId);
            ensureVerts(24, 3);
            putVertex(nx0, ny0, nz0, u0, v0, x0, y0, z0, boneId);
            putVertex(nx1, ny1, nz1, u1, v1, x1, y1, z1, boneId);
            putVertex(nx2, ny2, nz2, u2, v2, x2, y2, z2, boneId);
            return this;
        }

        public TangyuanRiggedMesh build() {
            float[] trimmedVerts = (cursor == data.length) ? data : Arrays.copyOf(data, cursor);
            int[] trimmedBones = (vertCursor == boneIds.length) ? boneIds : Arrays.copyOf(boneIds, vertCursor);
            return new TangyuanRiggedMesh(Mesh.buildRigged(trimmedVerts, trimmedBones, boneCount));
        }
    }
}
