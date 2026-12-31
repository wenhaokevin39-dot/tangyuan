package tangyuan.api;

import java.util.Arrays;
import tangyuan.core.Mesh;
import tangyuan.vanilla.QuadMath;

/**
 * Immutable opaque geometry handle exposed by Tangyuan's public API.
 * Wraps internal mesh storage without exposing tangyuan.core or GL types.
 */
public final class TangyuanMesh {
    private final Mesh raw;

    private TangyuanMesh(Mesh raw) {
        this.raw = raw;
    }

    Mesh unwrap() {
        return raw;
    }

    public int vertexCount() {
        return raw.vertexCount;
    }

    public boolean hasVertexColors() {
        return raw.hasVertexColors();
    }

    public boolean hasVertexLights() {
        return raw.hasVertexLights();
    }

    public long estimatedBytes() {
        return raw.bytes();
    }

    /** Packs 8-bit channels into little-endian RGBA8 matching vertex buffer upload layout. */
    public static int packRgba(int r, int g, int b, int a) {
        return (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24);
    }

    /** Packs MC packed lightmap coords into 1 byte: {@code block(0..15) | (sky(0..15) << 4)}. */
    public static byte packLight8(int mcPackedLight) {
        return Mesh.packLight8(mcPackedLight);
    }

    /** Creates a mesh from interleaved triangle floats: [nx, ny, nz, u, v, x, y, z]. */
    public static TangyuanMesh fromTriangles(float[] interleaved8) {
        return new TangyuanMesh(Mesh.build(interleaved8));
    }

    /** Creates a mesh with optional packed little-endian RGBA8 per-vertex colors. */
    public static TangyuanMesh fromColoredTriangles(float[] interleaved8, int[] packedRgba8) {
        return new TangyuanMesh(Mesh.buildColored(interleaved8, packedRgba8));
    }

    /** Creates a mesh with optional per-vertex RGBA8 colors and packed 8-bit lightmap values. */
    public static TangyuanMesh fromLitTriangles(float[] interleaved8, int[] packedRgba8, byte[] packedLight8) {
        return new TangyuanMesh(Mesh.buildLit(interleaved8, packedRgba8, packedLight8));
    }

    public static Builder builder(int quadCapacity) {
        return new Builder(Math.max(1, quadCapacity));
    }

    public static final class Builder {
        private float[] data;
        private int cursor;

        Builder(int quadCapacity) {
            this.data = new float[quadCapacity * 48];
        }

        private void ensureQuad() {
            if (cursor + 48 > data.length) {
                data = Arrays.copyOf(data, Math.max(data.length << 1, cursor + 48));
            }
        }

        /** Adds a unit-space quad (coordinates already in block units, no 1/16 scaling). */
        public Builder quadUnit(
                float nx, float ny, float nz,
                float x0, float y0, float z0, float u0, float v0,
                float x1, float y1, float z1, float u1, float v1,
                float x2, float y2, float z2, float u2, float v2,
                float x3, float y3, float z3, float u3, float v3
        ) {
            ensureQuad();
            cursor = QuadMath.emitQuadUnit(data, cursor, nx, ny, nz,
                    x0, y0, z0, u0, v0,
                    x1, y1, z1, u1, v1,
                    x2, y2, z2, u2, v2,
                    x3, y3, z3, u3, v3);
            return this;
        }

        /** Adds a unit-space quad with Forge packed per-vertex normals (low 24 bits, fallback to face normal). */
        public Builder quadUnitVertexNormals(
                float fnx, float fny, float fnz,
                float x0, float y0, float z0, float u0, float v0, int n0,
                float x1, float y1, float z1, float u1, float v1, int n1,
                float x2, float y2, float z2, float u2, float v2, int n2,
                float x3, float y3, float z3, float u3, float v3, int n3
        ) {
            ensureQuad();
            cursor = QuadMath.emitQuadUnitVertexNormals(data, cursor, fnx, fny, fnz,
                    x0, y0, z0, u0, v0, n0,
                    x1, y1, z1, u1, v1, n1,
                    x2, y2, z2, u2, v2, n2,
                    x3, y3, z3, u3, v3, n3);
            return this;
        }

        /** Adds a pixel-space quad (positions scaled by 1/16, matching ModelPart cubes). */
        public Builder quadPixels(
                float nx, float ny, float nz,
                float x0, float y0, float z0, float u0, float v0,
                float x1, float y1, float z1, float u1, float v1,
                float x2, float y2, float z2, float u2, float v2,
                float x3, float y3, float z3, float u3, float v3
        ) {
            ensureQuad();
            cursor = QuadMath.emitQuad(data, cursor, nx, ny, nz,
                    x0, y0, z0, u0, v0,
                    x1, y1, z1, u1, v1,
                    x2, y2, z2, u2, v2,
                    x3, y3, z3, u3, v3);
            return this;
        }

        public TangyuanMesh build() {
            float[] trimmed = (cursor == data.length) ? data : Arrays.copyOf(data, cursor);
            return new TangyuanMesh(Mesh.build(trimmed));
        }
    }
}
