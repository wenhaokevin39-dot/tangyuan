package tangyuan.vanilla;

/**
 * Pure Java quad-to-triangle conversion math for vanilla ModelPart cubes.
 * Free of Minecraft/LWJGL imports so unit tests verify exact triangulation offline.
 */
public final class QuadMath {
    public static final float INV_16 = 1.0f / 16.0f;
    private static final int[] TRI_INDICES = {0, 1, 2, 0, 2, 3};

    private QuadMath() {
    }

    /**
     * Converts {@code quadCount} quads into a triangle float array in [nx, ny, nz, u, v, x, y, z] layout.
     *
     * @param quadPosUv   4 vertices per quad, each [x, y, z, u, v] (20 floats per quad)
     * @param quadNormals 1 normal per quad [nx, ny, nz] (3 floats per quad)
     * @param quadCount   number of quads
     * @param u0          sprite min U (unused when {@code hasSprite == false})
     * @param u1          sprite max U (unused when {@code hasSprite == false})
     * @param v0          sprite min V (unused when {@code hasSprite == false})
     * @param v1          sprite max V (unused when {@code hasSprite == false})
     * @param hasSprite   whether to linearly interpolate UVs into [u0..u1, v0..v1]
     */
    public static float[] triangulateQuads(
            float[] quadPosUv,
            float[] quadNormals,
            int quadCount,
            float u0,
            float u1,
            float v0,
            float v1,
            boolean hasSprite
    ) {
        float[] out = new float[quadCount * 6 * 8];
        int dst = 0;
        for (int q = 0; q < quadCount; q++) {
            int nOff = q * 3;
            float nx = quadNormals[nOff];
            float ny = quadNormals[nOff + 1];
            float nz = quadNormals[nOff + 2];
            int qOff = q * 20;
            for (int k = 0; k < 6; k++) {
                int vi = TRI_INDICES[k];
                int vOff = qOff + vi * 5;
                float x = quadPosUv[vOff] * INV_16;
                float y = quadPosUv[vOff + 1] * INV_16;
                float z = quadPosUv[vOff + 2] * INV_16;
                float u = quadPosUv[vOff + 3];
                float v = quadPosUv[vOff + 4];
                if (hasSprite) {
                    u = u0 + (u1 - u0) * u;
                    v = v0 + (v1 - v0) * v;
                }
                out[dst++] = nx;
                out[dst++] = ny;
                out[dst++] = nz;
                out[dst++] = u;
                out[dst++] = v;
                out[dst++] = x;
                out[dst++] = y;
                out[dst++] = z;
            }
        }
        return out;
    }

    /** Writes a single quad vertex's triangulated pair into {@code out} starting at {@code dst}. */
    public static int emitQuad(
            float[] out,
            int dst,
            float nx, float ny, float nz,
            float x0, float y0, float z0, float u0, float v0,
            float x1, float y1, float z1, float u1, float v1,
            float x2, float y2, float z2, float u2, float v2,
            float x3, float y3, float z3, float u3, float v3
    ) {
        // Triangle 0: (0, 1, 2)
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u0; out[dst++] = v0; out[dst++] = x0 * INV_16; out[dst++] = y0 * INV_16; out[dst++] = z0 * INV_16;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u1; out[dst++] = v1; out[dst++] = x1 * INV_16; out[dst++] = y1 * INV_16; out[dst++] = z1 * INV_16;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u2; out[dst++] = v2; out[dst++] = x2 * INV_16; out[dst++] = y2 * INV_16; out[dst++] = z2 * INV_16;
        // Triangle 1: (0, 2, 3)
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u0; out[dst++] = v0; out[dst++] = x0 * INV_16; out[dst++] = y0 * INV_16; out[dst++] = z0 * INV_16;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u2; out[dst++] = v2; out[dst++] = x2 * INV_16; out[dst++] = y2 * INV_16; out[dst++] = z2 * INV_16;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u3; out[dst++] = v3; out[dst++] = x3 * INV_16; out[dst++] = y3 * INV_16; out[dst++] = z3 * INV_16;
        return dst;
    }

    /** Writes a unit-space quad (e.g. BakedQuad already in [0, 1] block space, NO 1/16 scaling). */
    public static int emitQuadUnit(
            float[] out,
            int dst,
            float nx, float ny, float nz,
            float x0, float y0, float z0, float u0, float v0,
            float x1, float y1, float z1, float u1, float v1,
            float x2, float y2, float z2, float u2, float v2,
            float x3, float y3, float z3, float u3, float v3
    ) {
        // Triangle 0: (0, 1, 2)
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u0; out[dst++] = v0; out[dst++] = x0; out[dst++] = y0; out[dst++] = z0;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u1; out[dst++] = v1; out[dst++] = x1; out[dst++] = y1; out[dst++] = z1;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u2; out[dst++] = v2; out[dst++] = x2; out[dst++] = y2; out[dst++] = z2;
        // Triangle 1: (0, 2, 3)
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u0; out[dst++] = v0; out[dst++] = x0; out[dst++] = y0; out[dst++] = z0;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u2; out[dst++] = v2; out[dst++] = x2; out[dst++] = y2; out[dst++] = z2;
        out[dst++] = nx; out[dst++] = ny; out[dst++] = nz; out[dst++] = u3; out[dst++] = v3; out[dst++] = x3; out[dst++] = y3; out[dst++] = z3;
        return dst;
    }

    /**
     * Writes a unit-space quad using Forge per-vertex packed normals (low 24 bits of {@code data[v*8+7]}),
     * falling back to the face normal when all 3 signed bytes are zero.
     */
    public static int emitQuadUnitVertexNormals(
            float[] out,
            int dst,
            float fnx, float fny, float fnz,
            float x0, float y0, float z0, float u0, float v0, int n0,
            float x1, float y1, float z1, float u1, float v1, int n1,
            float x2, float y2, float z2, float u2, float v2, int n2,
            float x3, float y3, float z3, float u3, float v3, int n3
    ) {
        dst = writeVertPackedNormal(out, dst, fnx, fny, fnz, x0, y0, z0, u0, v0, n0);
        dst = writeVertPackedNormal(out, dst, fnx, fny, fnz, x1, y1, z1, u1, v1, n1);
        dst = writeVertPackedNormal(out, dst, fnx, fny, fnz, x2, y2, z2, u2, v2, n2);
        dst = writeVertPackedNormal(out, dst, fnx, fny, fnz, x0, y0, z0, u0, v0, n0);
        dst = writeVertPackedNormal(out, dst, fnx, fny, fnz, x2, y2, z2, u2, v2, n2);
        dst = writeVertPackedNormal(out, dst, fnx, fny, fnz, x3, y3, z3, u3, v3, n3);
        return dst;
    }

    private static int writeVertPackedNormal(
            float[] out, int dst,
            float fnx, float fny, float fnz,
            float x, float y, float z, float u, float v, int packed
    ) {
        byte bnx = (byte) packed;
        byte bny = (byte) (packed >> 8);
        byte bnz = (byte) (packed >> 16);
        if ((bnx | bny | bnz) != 0) {
            out[dst++] = bnx / 127.0f;
            out[dst++] = bny / 127.0f;
            out[dst++] = bnz / 127.0f;
        } else {
            out[dst++] = fnx;
            out[dst++] = fny;
            out[dst++] = fnz;
        }
        out[dst++] = u;
        out[dst++] = v;
        out[dst++] = x;
        out[dst++] = y;
        out[dst++] = z;
        return dst;
    }
}
