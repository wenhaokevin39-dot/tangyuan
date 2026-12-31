package tangyuan.gl;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import tangyuan.api.PassKind;
import tangyuan.core.Mesh;
import tangyuan.core.RenderPass;

/**
 * Pure-Java verification for Tangyuan 0.17.0 pre-shader foundation:
 * 1. Mesh lazy at_tangent + handedness (NormI8) & mc_midTexCoord (quad-pair + standalone tri).
 * 2. Zero memory allocated for extended shader attributes until explicitly requested.
 * 3. VanillaResidentBackend per-program RejectedProgramSet isolation & PassKind enum.
 */
public final class ShaderPrepCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkNear(float a, float b, float eps, String msg) {
        if (Math.abs(a - b) > eps) {
            throw new AssertionError(msg + ": got=" + a + " expected=" + b);
        }
    }

    public static void main(String[] args) {
        // 1. Quad in XY plane (+Z normal, standard UV: u along +X, v along +Y)
        // Tri 0: p0=(0,0,0) uv(0,0), p1=(1,0,0) uv(1,0), p2=(1,1,0) uv(1,1)
        // Tri 1: p0=(0,0,0) uv(0,0), p2=(1,1,0) uv(1,1), p3=(0,1,0) uv(0,1)
        // Expected tangent: (+1, 0, 0), bitangent: (0, +1, 0)
        // cross(T, N) = (1,0,0) x (0,0,1) = (0,-1,0) -> dot(B, cross(T, N)) = -1 < 0 -> handedness w = -1.0f!
        float[] quadVerts = {
            // Tri 0: nx, ny, nz, u, v, x, y, z
            0, 0, 1, 0.0f, 0.0f, 0, 0, 0,
            0, 0, 1, 1.0f, 0.0f, 1, 0, 0,
            0, 0, 1, 1.0f, 1.0f, 1, 1, 0,
            // Tri 1 (shares v0 and v2 -> detected as quad pair!)
            0, 0, 1, 0.0f, 0.0f, 0, 0, 0,
            0, 0, 1, 1.0f, 1.0f, 1, 1, 0,
            0, 0, 1, 0.0f, 1.0f, 0, 1, 0,
        };
        Mesh quadMesh = Mesh.build(quadVerts);
        // Must be zero bytes before lazy request!
        check(!quadMesh.hasShaderAttributes(), "shader attributes must remain lazy until requested");
        long baseBytes = quadMesh.bytes();

        int[] tangents = quadMesh.packedTangents();
        float[] midUvs = quadMesh.midTexCoords();
        check(quadMesh.hasShaderAttributes(), "shader attributes should be built after query");
        check(tangents.length == 6 && midUvs.length == 12, "array lengths");
        check(quadMesh.bytes() > baseBytes, "bytes() must include lazy shader attribute storage");

        // Verify exact NormI8 tangent (+1, 0, 0, -1) on all 6 vertices
        int expectedPacked = Mesh.packNormI8(1f, 0f, 0f, -1f);
        for (int i = 0; i < 6; i++) {
            check(tangents[i] == expectedPacked,
                    "quad tangent mismatch at v=" + i + " got=0x" + Integer.toHexString(tangents[i])
                            + " expected=0x" + Integer.toHexString(expectedPacked));
            // Quad-pair midpoint must be exact 4-corner center (0.5, 0.5), NOT triangle centroid (2/3, 1/3)!
            checkNear(midUvs[i * 2], 0.5f, 1e-6f, "quad midU at v=" + i);
            checkNear(midUvs[i * 2 + 1], 0.5f, 1e-6f, "quad midV at v=" + i);
        }

        // 2. Mirrored UV quad (v runs along -Y -> B = (0, -1, 0), dot(B, cross(T, N)) = +1 > 0 -> w = +1.0f!)
        float[] mirrorQuad = {
            0, 0, 1, 0.2f, 0.8f, 0, 0, 0,
            0, 0, 1, 0.6f, 0.8f, 1, 0, 0,
            0, 0, 1, 0.6f, 0.4f, 1, 1, 0,
            0, 0, 1, 0.2f, 0.8f, 0, 0, 0,
            0, 0, 1, 0.6f, 0.4f, 1, 1, 0,
            0, 0, 1, 0.2f, 0.4f, 0, 1, 0,
        };
        Mesh mirrorMesh = Mesh.build(mirrorQuad);
        int[] mTan = mirrorMesh.packedTangents();
        float[] mMid = mirrorMesh.midTexCoords();
        int expectedMirrored = Mesh.packNormI8(1f, 0f, 0f, 1f);
        for (int i = 0; i < 6; i++) {
            check(mTan[i] == expectedMirrored,
                    "mirrored tangent mismatch got=0x" + Integer.toHexString(mTan[i])
                            + " expected=0x" + Integer.toHexString(expectedMirrored));
            checkNear(mMid[i * 2], 0.4f, 1e-6f, "mirror midU");
            checkNear(mMid[i * 2 + 1], 0.6f, 1e-6f, "mirror midV");
        }

        // 3. Standalone triangle (not a quad pair -> triangle UV centroid)
        float[] singleTri = {
            0, 1, 0, 0.0f, 0.0f, 0, 0, 0,
            0, 1, 0, 0.0f, 0.3f, 0, 0, 1,
            0, 1, 0, 0.6f, 0.0f, 1, 0, 0,
        };
        Mesh triMesh = Mesh.build(singleTri);
        float[] tMid = triMesh.midTexCoords();
        for (int i = 0; i < 3; i++) {
            checkNear(tMid[i * 2], 0.2f, 1e-6f, "tri midU");
            checkNear(tMid[i * 2 + 1], 0.1f, 1e-6f, "tri midV");
        }
        int[] tTan = triMesh.packedTangents();
        // Verify unpacked tangent is unit-length and orthogonal to normal (0,1,0)
        byte tx = (byte) (tTan[0] & 0xFF);
        byte ty = (byte) ((tTan[0] >>> 8) & 0xFF);
        byte tz = (byte) ((tTan[0] >>> 16) & 0xFF);
        Vector3f tv = new Vector3f(tx / 127f, ty / 127f, tz / 127f);
        checkNear(tv.length(), 1.0f, 0.02f, "tri tangent length");
        checkNear(tv.y, 0.0f, 0.02f, "tri tangent orthogonal to +Y normal");

        // 4. Degenerate UV triangle must never produce NaN or zero-length crash
        float[] degTri = {
            0, 1, 0, 0.5f, 0.5f, 0, 0, 0,
            0, 1, 0, 0.5f, 0.5f, 1, 0, 0,
            0, 1, 0, 0.5f, 0.5f, 0, 0, 1,
        };
        Mesh degMesh = Mesh.build(degTri);
        int[] dTan = degMesh.packedTangents();
        check(dTan.length == 3, "degenerate tangent length");

        // 5. Per-program RejectedProgramSet isolation + growth
        VanillaResidentBackend.RejectedProgramSet rej = new VanillaResidentBackend.RejectedProgramSet();
        for (int p = 100; p < 125; p++) {
            check(rej.add(p), "first add must return true for " + p);
            check(!rej.add(p), "duplicate add must return false for " + p);
        }
        check(rej.size() == 25, "rejected set size");
        check(rej.contains(100) && rej.contains(124) && !rej.contains(999), "contains check");
        rej.clear();
        check(rej.size() == 0 && !rej.contains(100), "clear check");

        // 6. PassKind enum presence
        check(PassKind.values().length == 3 && PassKind.MAIN != PassKind.SHADOW, "PassKind enum");

        // 7. Leak-free direct native NEW_ENTITY 36-byte CPU fallback packer verification
        // Run through a real non-resident RenderPass so Part.positions()/normals() are populated identically to runtime.
        final int[] verifiedBytes = {0};
        RenderPass.Backend<String, ByteBuffer> packVerifier = new RenderPass.Backend<>() {
            @Override
            public ByteBuffer pack(List<RenderPass.Part> parts, int verts) {
                return StreamingBackend.packNewEntity(parts, verts);
            }

            @Override
            public void draw(String key, ByteBuffer buf, int vertices, RenderPass.Stats metrics) {
                check(vertices == 3, "expected 3 vertices, got " + vertices);
                check(buf.remaining() == 3 * StreamingBackend.NEW_ENTITY_STRIDE, "exact 36B stride");
                buf.order(ByteOrder.nativeOrder());
                // Check vertex 2: pos=(1,0,0), rgba=(1.0, 0.5, 0.25, 1.0), uv=(0.6, 0.0), overlay=0x000A0003, light=0x00F00080, normal=(0,1,0)
                int off = 2 * StreamingBackend.NEW_ENTITY_STRIDE;
                checkNear(buf.getFloat(off), 1.0f, 1e-6f, "v2.x");
                checkNear(buf.getFloat(off + 4), 0.0f, 1e-6f, "v2.y");
                checkNear(buf.getFloat(off + 8), 0.0f, 1e-6f, "v2.z");
                check((buf.get(off + 12) & 0xFF) == 255, "v2.r");
                check((buf.get(off + 13) & 0xFF) == 127, "v2.g");
                check((buf.get(off + 14) & 0xFF) == 63, "v2.b");
                check((buf.get(off + 15) & 0xFF) == 255, "v2.a");
                checkNear(buf.getFloat(off + 16), 0.6f, 1e-6f, "v2.u");
                checkNear(buf.getFloat(off + 20), 0.0f, 1e-6f, "v2.v");
                check(buf.getShort(off + 24) == 3 && buf.getShort(off + 26) == 10, "v2.overlay");
                check(buf.getShort(off + 28) == 0x0080 && buf.getShort(off + 30) == 0x00F0, "v2.light");
                check(buf.get(off + 32) == 0 && buf.get(off + 33) == 127 && buf.get(off + 34) == 0 && buf.get(off + 35) == 0, "v2.normal+pad");
                verifiedBytes[0] = buf.remaining();
            }

            @Override
            public void release(ByteBuffer buffer) {
                StreamingBackend.freePacked(buffer);
            }
        };
        Matrix4f id = new Matrix4f();
        for (int iter = 0; iter < 500; iter++) {
            RenderPass<String, ByteBuffer> pass = new RenderPass<>(Runnable::run, packVerifier, id, false, false, RenderPass.Order.MATERIAL, false);
            pass.submit("mat", triMesh, id, 1.0f, 0.5f, 0.25f, 1.0f, 0x00F00080, 0x000A0003);
            RenderPass.Stats st = pass.finish(1000);
            check(st.errors == 0 && st.drawn == 1, "pack+release pass error at iter=" + iter);
        }
        check(verifiedBytes[0] == 108, "verified 3 * 36 = 108 bytes");

        System.out.println("ShaderPrepCheck: lazy Iris NormI8 tangents, quad-pair/tri midTexCoords, per-program fallback set, PassKind, and leak-free 36B NEW_ENTITY packer passed");
    }
}
