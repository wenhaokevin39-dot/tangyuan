package tangyuan.core;

import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.joml.FrustumIntersection;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/** Immutable triangle snapshot. Vertex order: normal xyz, UV, local xyz. */
public final class Mesh {
    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);
    public final int id = NEXT_ID.getAndIncrement();
    /** Last Resident arena generation and starting vertex offset (render-thread owned). */
    public int glArenaGen = -1;
    public int glFirstVertex = -1;
    /** Separate IrisResident arena generation and starting vertex offset (render-thread owned). */
    public int irisGlArenaGen = -1;
    public int irisGlFirstVertex = -1;

    private final float[] verts;
    private final int[] boneIds;
    private final int[] vertexColors;
    private final byte[] vertexLights;
    public final int boneCount;
    private final int hash;
    public final int vertexCount, sourceLimit;
    public final float minX, minY, minZ, maxX, maxY, maxZ;
    private final float cx, cy, cz, radius;
    private volatile int[] packedTangents;
    private volatile float[] midTexCoords;

    private Mesh(float[] v, int[] bIds, int bCount, int[] vColors, byte[] vLights, int count, int limit,
                 float minX, float minY, float minZ, float maxX, float maxY, float maxZ,
                 float x, float y, float z, float r) {
        verts = v;
        boneIds = bIds;
        vertexColors = vColors;
        vertexLights = vLights;
        boneCount = bCount;
        vertexCount = count;
        sourceLimit = limit;
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
        cx = x;
        cy = y;
        cz = z;
        radius = r;
        int h = Arrays.hashCode(v);
        if (bIds != null) {
            h = 31 * h + Arrays.hashCode(bIds);
        }
        if (vColors != null) {
            h = 31 * h + Arrays.hashCode(vColors);
        }
        if (vLights != null) {
            h = 31 * h + Arrays.hashCode(vLights);
        }
        hash = h;
    }

    /** Packs MC packed lightmap coords into 1 byte: {@code block(0..15) | (sky(0..15) << 4)}. */
    public static byte packLight8(int mcPackedLight) {
        int bl = Math.max(0, Math.min(15, ((mcPackedLight & 0xFFFF) + 8) >>> 4));
        int sl = Math.max(0, Math.min(15, (((mcPackedLight >>> 16) & 0xFFFF) + 8) >>> 4));
        return (byte) (bl | (sl << 4));
    }

    public static int unpackBlockLight(byte light8) {
        return (light8 & 0x0F) << 4;
    }

    public static int unpackSkyLight(byte light8) {
        return ((light8 & 0xFF) >>> 4) << 4;
    }

    public boolean isRigged() {
        return boneIds != null;
    }

    public int boneId(int vertexIndex) {
        return boneIds[vertexIndex];
    }

    public boolean hasVertexColors() {
        return vertexColors != null;
    }

    public int vertexColor(int vertexIndex) {
        return vertexColors != null ? vertexColors[vertexIndex] : 0xFFFFFFFF;
    }

    public boolean hasVertexLights() {
        return vertexLights != null;
    }

    public byte vertexLightByte(int vertexIndex) {
        return vertexLights != null ? vertexLights[vertexIndex] : 0;
    }

    public int hashCode() {
        return hash;
    }

    public boolean equals(Object o) {
        return o == this
                || (o instanceof Mesh m
                && hash == m.hash
                && boneCount == m.boneCount
                && Arrays.equals(verts, m.verts)
                && Arrays.equals(boneIds, m.boneIds)
                && Arrays.equals(vertexColors, m.vertexColors)
                && Arrays.equals(vertexLights, m.vertexLights));
    }

    public boolean matches(FloatBuffer src) {
        if (isRigged() || hasVertexColors() || hasVertexLights() || src.limit() != sourceLimit) return false;
        for (int i = 0; i < sourceLimit; i++) {
            if (Float.floatToIntBits(verts[i]) != Float.floatToIntBits(src.get(i))) return false;
        }
        return true;
    }

    public long bytes() {
        int[] t = packedTangents;
        float[] m = midTexCoords;
        return 4L * sourceLimit
                + (boneIds != null ? 4L * boneIds.length : 0L)
                + (vertexColors != null ? 4L * vertexColors.length : 0L)
                + (vertexLights != null ? (long) vertexLights.length : 0L)
                + (t != null ? 4L * t.length : 0L)
                + (m != null ? 4L * m.length : 0L);
    }

    public boolean hasShaderAttributes() {
        return packedTangents != null && midTexCoords != null;
    }

    /** Lazily computes and caches Oculus/Iris-compatible NormI8 packed at_tangent (xyz + handedness w). */
    public int[] packedTangents() {
        int[] t = packedTangents;
        if (t == null) {
            ensureShaderAttributes();
            t = packedTangents;
        }
        return t;
    }

    /** Lazily computes and caches Oculus/Iris-compatible mc_midTexCoord (u, v per vertex). */
    public float[] midTexCoords() {
        float[] m = midTexCoords;
        if (m == null) {
            ensureShaderAttributes();
            m = midTexCoords;
        }
        return m;
    }

    public static int packNormI8(float x, float y, float z, float w) {
        int xi = ((int) (clampUnit(x) * 127.0f)) & 0xFF;
        int yi = ((int) (clampUnit(y) * 127.0f)) & 0xFF;
        int zi = ((int) (clampUnit(z) * 127.0f)) & 0xFF;
        int wi = ((int) (clampUnit(w) * 127.0f)) & 0xFF;
        return xi | (yi << 8) | (zi << 16) | (wi << 24);
    }

    private static float clampUnit(float v) {
        if (!Float.isFinite(v)) return 0.0f;
        return v < -1.0f ? -1.0f : (v > 1.0f ? 1.0f : v);
    }

    private synchronized void ensureShaderAttributes() {
        if (packedTangents != null && midTexCoords != null) return;
        int vc = vertexCount;
        int[] tan = new int[vc];
        float[] mid = new float[vc * 2];
        float[] src = verts;
        int triCount = vc / 3;
        for (int t = 0; t < triCount; t++) {
            int i0 = t * 3;
            int o0 = i0 * 8;
            int o1 = o0 + 8;
            int o2 = o0 + 16;

            // Detect standard quad-pair emission (p0,p1,p2) + (p0,p2,p3) for exact 4-corner mc_midTexCoord
            boolean quadPair = false;
            if (t + 1 < triCount) {
                int q0 = o0 + 24;
                int q1 = q0 + 8;
                quadPair = src[o0 + 5] == src[q0 + 5] && src[o0 + 6] == src[q0 + 6] && src[o0 + 7] == src[q0 + 7]
                        && src[o0 + 3] == src[q0 + 3] && src[o0 + 4] == src[q0 + 4]
                        && src[o2 + 5] == src[q1 + 5] && src[o2 + 6] == src[q1 + 6] && src[o2 + 7] == src[q1 + 7]
                        && src[o2 + 3] == src[q1 + 3] && src[o2 + 4] == src[q1 + 4];
            }

            if (quadPair) {
                int q2 = o0 + 40;
                float midU = (src[o0 + 3] + src[o1 + 3] + src[o2 + 3] + src[q2 + 3]) * 0.25f;
                float midV = (src[o0 + 4] + src[o1 + 4] + src[o2 + 4] + src[q2 + 4]) * 0.25f;
                int packed0 = computeTriTangent(src, o0, o1, o2);
                int packed1 = computeTriTangent(src, o0 + 24, o0 + 32, q2);
                for (int k = 0; k < 3; k++) {
                    tan[i0 + k] = packed0;
                    tan[i0 + 3 + k] = packed1;
                    int m0 = (i0 + k) * 2;
                    int m1 = (i0 + 3 + k) * 2;
                    mid[m0] = midU; mid[m0 + 1] = midV;
                    mid[m1] = midU; mid[m1 + 1] = midV;
                }
                t++;
            } else {
                float midU = (src[o0 + 3] + src[o1 + 3] + src[o2 + 3]) * (1.0f / 3.0f);
                float midV = (src[o0 + 4] + src[o1 + 4] + src[o2 + 4]) * (1.0f / 3.0f);
                int packed = computeTriTangent(src, o0, o1, o2);
                for (int k = 0; k < 3; k++) {
                    tan[i0 + k] = packed;
                    int mk = (i0 + k) * 2;
                    mid[mk] = midU;
                    mid[mk + 1] = midV;
                }
            }
        }
        midTexCoords = mid;
        packedTangents = tan;
    }

    /** Exact Oculus/Iris NormalHelper.computeTangent parity (NormI8 xyz + handedness w). */
    private static int computeTriTangent(float[] src, int o0, int o1, int o2) {
        float nx = src[o0], ny = src[o0 + 1], nz = src[o0 + 2];
        float u0 = src[o0 + 3], v0 = src[o0 + 4];
        float x0 = src[o0 + 5], y0 = src[o0 + 6], z0 = src[o0 + 7];

        float e1x = src[o1 + 5] - x0, e1y = src[o1 + 6] - y0, e1z = src[o1 + 7] - z0;
        float e2x = src[o2 + 5] - x0, e2y = src[o2 + 6] - y0, e2z = src[o2 + 7] - z0;
        float du1 = src[o1 + 3] - u0, dv1 = src[o1 + 4] - v0;
        float du2 = src[o2 + 3] - u0, dv2 = src[o2 + 4] - v0;

        float det = du1 * dv2 - du2 * dv1;
        float f = (det == 0.0f) ? 1.0f : (1.0f / det);

        float tx = f * (dv2 * e1x - dv1 * e2x);
        float ty = f * (dv2 * e1y - dv1 * e2y);
        float tz = f * (dv2 * e1z - dv1 * e2z);
        float tLenSq = tx * tx + ty * ty + tz * tz;
        if (tLenSq > 1e-12f && Float.isFinite(tLenSq)) {
            float inv = 1.0f / (float) Math.sqrt(tLenSq);
            tx *= inv; ty *= inv; tz *= inv;
        } else {
            // Degenerate UV fallback: pick deterministic unit tangent orthogonal to normal
            if (Math.abs(ny) < 0.9f) {
                tx = nz; ty = 0.0f; tz = -nx;
            } else {
                tx = 1.0f; ty = 0.0f; tz = 0.0f;
            }
            float fl = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
            if (fl > 1e-6f) { tx /= fl; ty /= fl; tz /= fl; }
            return packNormI8(tx, ty, tz, 1.0f);
        }

        float bx = f * (-du2 * e1x + du1 * e2x);
        float by = f * (-du2 * e1y + du1 * e2y);
        float bz = f * (-du2 * e1z + du1 * e2z);
        float bLenSq = bx * bx + by * by + bz * bz;
        if (bLenSq > 1e-12f && Float.isFinite(bLenSq)) {
            float inv = 1.0f / (float) Math.sqrt(bLenSq);
            bx *= inv; by *= inv; bz *= inv;
        }

        // Iris NormalHelper: cross(T, N), handedness = dot(B, cross(T, N)) < 0 ? -1 : +1
        float cx = ty * nz - tz * ny;
        float cy = tz * nx - tx * nz;
        float cz = tx * ny - ty * nx;
        float w = (bx * cx + by * cy + bz * cz) < 0.0f ? -1.0f : 1.0f;
        return packNormI8(tx, ty, tz, w);
    }

    public float attribute(int index) {
        return verts[index];
    }

    public static Mesh build(FloatBuffer src) {
        FloatBuffer dup = src.duplicate();
        dup.position(0);
        int limit = dup.limit();
        if (limit % 24 != 0) throw new IllegalArgumentException("Incomplete triangle");
        float[] arr = new float[limit];
        dup.get(arr);
        return buildFromOwnedArray(arr, null, 0, null, null);
    }

    /** Convenience builder taking a triangle float array in [nx, ny, nz, u, v, x, y, z] layout. */
    public static Mesh build(float[] verts) {
        if (verts == null || verts.length % 24 != 0) throw new IllegalArgumentException("Incomplete triangle");
        return buildFromOwnedArray(verts.clone(), null, 0, null, null);
    }

    /** Builds a rigid mesh with optional packed little-endian RGBA8 per-vertex colors. */
    public static Mesh buildColored(float[] verts, int[] vertexColors) {
        return buildLit(verts, vertexColors, null);
    }

    /** Builds a rigid mesh with optional per-vertex RGBA8 colors and packed 8-bit lightmap values. */
    public static Mesh buildLit(float[] verts, int[] vertexColors, byte[] vertexLights) {
        if (verts == null || verts.length % 24 != 0) {
            throw new IllegalArgumentException("Incomplete triangle");
        }
        int vc = verts.length / 8;
        int[] ownedColors = null;
        if (vertexColors != null) {
            if (vertexColors.length != vc) {
                throw new IllegalArgumentException("vertexColors length must equal vertexCount (" + vc + ")");
            }
            ownedColors = vertexColors.clone();
        }
        byte[] ownedLights = null;
        if (vertexLights != null) {
            if (vertexLights.length != vc) {
                throw new IllegalArgumentException("vertexLights length must equal vertexCount (" + vc + ")");
            }
            boolean anyNonZero = false;
            for (int i = 0; i < vc; i++) {
                if (vertexLights[i] != 0) {
                    anyNonZero = true;
                    break;
                }
            }
            if (anyNonZero) {
                ownedLights = vertexLights.clone();
            }
        }
        return buildFromOwnedArray(verts.clone(), null, 0, ownedColors, ownedLights);
    }

    /** Builds a rigid-bone-palette skinned mesh with one bone ID per vertex. */
    public static Mesh buildRigged(float[] verts, int[] boneIds, int boneCount) {
        if (verts == null || verts.length % 24 != 0) {
            throw new IllegalArgumentException("Incomplete triangle");
        }
        int vc = verts.length / 8;
        if (boneIds == null || boneIds.length != vc) {
            throw new IllegalArgumentException("boneIds length must equal vertexCount (" + vc + ")");
        }
        if (boneCount <= 0) {
            throw new IllegalArgumentException("boneCount must be > 0, got " + boneCount);
        }
        int[] ownedBones = boneIds.clone();
        for (int i = 0; i < ownedBones.length; i++) {
            int b = ownedBones[i];
            if (b < 0 || b >= boneCount) {
                throw new IllegalArgumentException("boneId out of range [0," + boneCount + "): " + b + " at vertex " + i);
            }
        }
        return buildFromOwnedArray(verts.clone(), ownedBones, boneCount, null, null);
    }

    private static Mesh buildFromOwnedArray(float[] arr, int[] ownedBones, int bCount, int[] ownedColors, byte[] ownedLights) {
        int limit = arr.length;
        int vc = limit / 8;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < vc; i++) {
            int o = i * 8;
            float x = arr[o + 5];
            float y = arr[o + 6];
            float z = arr[o + 7];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }
        if (vc == 0) {
            return new Mesh(arr, ownedBones, bCount, ownedColors, ownedLights, 0, limit, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f);
        }
        float cx = (minX + maxX) * 0.5f;
        float cy = (minY + maxY) * 0.5f;
        float cz = (minZ + maxZ) * 0.5f;
        float dx = maxX - cx;
        float dy = maxY - cy;
        float dz = maxZ - cz;
        float radius = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        return new Mesh(arr, ownedBones, bCount, ownedColors, ownedLights, vc, limit, minX, minY, minZ, maxX, maxY, maxZ, cx, cy, cz, radius);
    }

    /**
     * Transforms vertex normals using transpose(inverse(mat3(m))) when invertible,
     * falling back to raw vertex normals for degenerate zero-scale matrices (never NaN).
     */
    public float[] transformNormals(Matrix4f m) {
        int vc = vertexCount;
        float[] src = verts;
        float[] out = new float[vc * 3];
        Matrix3f nm = new Matrix3f(m);
        float det = nm.determinant();
        boolean invertible = Math.abs(det) > 1e-8f;
        if (invertible) {
            nm.invert().transpose();
        }
        float n00 = nm.m00(), n01 = nm.m01(), n02 = nm.m02();
        float n10 = nm.m10(), n11 = nm.m11(), n12 = nm.m12();
        float n20 = nm.m20(), n21 = nm.m21(), n22 = nm.m22();
        for (int i = 0; i < vc; i++) {
            int o = i * 8;
            int d = i * 3;
            float nx = src[o];
            float ny = src[o + 1];
            float nz = src[o + 2];
            if (invertible) {
                float tx = n00 * nx + n10 * ny + n20 * nz;
                float ty = n01 * nx + n11 * ny + n21 * nz;
                float tz = n02 * nx + n12 * ny + n22 * nz;
                float len = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
                if (len > 1e-6f) {
                    float inv = 1.0f / len;
                    out[d] = tx * inv;
                    out[d + 1] = ty * inv;
                    out[d + 2] = tz * inv;
                } else {
                    out[d] = nx;
                    out[d + 1] = ny;
                    out[d + 2] = nz;
                }
            } else {
                out[d] = nx;
                out[d + 1] = ny;
                out[d + 2] = nz;
            }
        }
        return out;
    }

    /** CPU fallback: checks whether the vertex's bone has the illuminated flag (m03 > 0.5). */
    public boolean isBoneIlluminated(int vertexIndex, float[] boneStorage, int boneFloatOffset) {
        if (boneIds == null || boneStorage == null) return false;
        int b = boneIds[vertexIndex];
        return boneStorage[boneFloatOffset + b * 16 + 3] > 0.5f;
    }

    /** CPU fallback: transforms vertex positions using rootPose * bone[boneId] (zeroing m03 flag). */
    public float[] transformRigged(Matrix4f rootPose, float[] boneStorage, int boneFloatOffset, int boneCount) {
        int vc = vertexCount;
        float[] src = verts;
        int[] bIds = boneIds;
        float[] pos = new float[vc * 3];
        Matrix4f bone = new Matrix4f();
        Matrix4f skin = new Matrix4f();
        int prevBone = -1;
        for (int i = 0; i < vc; i++) {
            int b = bIds[i];
            if (b != prevBone) {
                int bo = boneFloatOffset + b * 16;
                bone.set(boneStorage, bo);
                bone.m03(0.0f);
                rootPose.mul(bone, skin);
                prevBone = b;
            }
            int o = i * 8;
            int d = i * 3;
            float x = src[o + 5];
            float y = src[o + 6];
            float z = src[o + 7];
            pos[d] = skin.m00() * x + skin.m10() * y + skin.m20() * z + skin.m30();
            pos[d + 1] = skin.m01() * x + skin.m11() * y + skin.m21() * z + skin.m31();
            pos[d + 2] = skin.m02() * x + skin.m12() * y + skin.m22() * z + skin.m32();
        }
        return pos;
    }

    /** CPU fallback: transforms vertex normals using transpose(inverse(mat3(rootPose * bone[boneId]))). */
    public float[] transformRiggedNormals(Matrix4f rootPose, float[] boneStorage, int boneFloatOffset, int boneCount) {
        int vc = vertexCount;
        float[] src = verts;
        int[] bIds = boneIds;
        float[] out = new float[vc * 3];
        Matrix4f bone = new Matrix4f();
        Matrix4f skin = new Matrix4f();
        Matrix3f nm = new Matrix3f();
        int prevBone = -1;
        boolean invertible = false;
        float n00 = 0, n01 = 0, n02 = 0, n10 = 0, n11 = 0, n12 = 0, n20 = 0, n21 = 0, n22 = 0;
        for (int i = 0; i < vc; i++) {
            int b = bIds[i];
            if (b != prevBone) {
                int bo = boneFloatOffset + b * 16;
                bone.set(boneStorage, bo);
                bone.m03(0.0f);
                rootPose.mul(bone, skin);
                nm.set(skin);
                invertible = Math.abs(nm.determinant()) > 1e-8f;
                if (invertible) {
                    nm.invert().transpose();
                    n00 = nm.m00(); n01 = nm.m01(); n02 = nm.m02();
                    n10 = nm.m10(); n11 = nm.m11(); n12 = nm.m12();
                    n20 = nm.m20(); n21 = nm.m21(); n22 = nm.m22();
                }
                prevBone = b;
            }
            int o = i * 8;
            int d = i * 3;
            float nx = src[o];
            float ny = src[o + 1];
            float nz = src[o + 2];
            if (invertible) {
                float tx = n00 * nx + n10 * ny + n20 * nz;
                float ty = n01 * nx + n11 * ny + n21 * nz;
                float tz = n02 * nx + n12 * ny + n22 * nz;
                float len = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
                if (len > 1e-6f) {
                    float inv = 1.0f / len;
                    out[d] = tx * inv;
                    out[d + 1] = ty * inv;
                    out[d + 2] = tz * inv;
                } else {
                    out[d] = nx;
                    out[d + 1] = ny;
                    out[d + 2] = nz;
                }
            } else {
                out[d] = nx;
                out[d + 1] = ny;
                out[d + 2] = nz;
            }
        }
        return out;
    }

    boolean visible(Matrix4f m, FrustumIntersection fs) {
        if (vertexCount == 0) return false;
        if (isRigged()) return true;
        if (fs == null) return true;
        Mesh mc = this;
        // JOML is column-major: m<col><row>, translation lives in m30/m31/m32.
        float m00 = m.m00(), m01 = m.m01(), m02 = m.m02();
        float m10 = m.m10(), m11 = m.m11(), m12 = m.m12();
        float m20 = m.m20(), m21 = m.m21(), m22 = m.m22();
        float m30 = m.m30(), m31 = m.m31(), m32 = m.m32();

        float sx = m00 * mc.cx + m10 * mc.cy + m20 * mc.cz + m30;
        float sy = m01 * mc.cx + m11 * mc.cy + m21 * mc.cz + m31;
        float sz = m02 * mc.cx + m12 * mc.cy + m22 * mc.cz + m32;
        float scale = Math.max(Math.max(colLen(m00, m01, m02), colLen(m10, m11, m12)), colLen(m20, m21, m22));
        return fs.testSphere(sx, sy, sz, mc.radius * scale);
    }

    float[] transform(Matrix4f m, FrustumIntersection fs) {
        if (!visible(m, fs)) return null;
        int vc = vertexCount;
        float m00 = m.m00(), m01 = m.m01(), m02 = m.m02(), m10 = m.m10(), m11 = m.m11(), m12 = m.m12();
        float m20 = m.m20(), m21 = m.m21(), m22 = m.m22(), m30 = m.m30(), m31 = m.m31(), m32 = m.m32();
        float[] src = verts;
        float[] pos = new float[vc * 3];
        for (int i = 0; i < vc; i++) {
            int o = i * 8;
            int d = i * 3;
            float x = src[o + 5];
            float y = src[o + 6];
            float z = src[o + 7];
            pos[d] = m00 * x + m10 * y + m20 * z + m30;
            pos[d + 1] = m01 * x + m11 * y + m21 * z + m31;
            pos[d + 2] = m02 * x + m12 * y + m22 * z + m32;
        }
        return pos;
    }

    private static float colLen(float x, float y, float z) {
        return (float) Math.sqrt(x * x + y * y + z * z);
    }
}
