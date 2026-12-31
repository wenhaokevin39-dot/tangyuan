package tangyuan.gl;

import java.util.Queue;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Pure-Java math verification for ParticleGpuPipeline:
 * 1. Billboard corner expansion (camRight/camUp + roll) matches vanilla SingleQuadParticle
 *    Quaternionf(camRot).rotateZ(roll) across arbitrary camera angles and particle rolls.
 * 2. GL_TRIANGLE_STRIP [0,1,2,3] winding matches vanilla QUADS (0,1,2) & (0,2,3) on both triangles.
 * 3. Exact UV corner mapping, ABGR8 color clamping/packing, and lightmap coordinate unpacking.
 */
public final class ParticleMathCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkNear(float a, float b, float eps, String msg) {
        if (Math.abs(a - b) > eps) {
            throw new AssertionError(msg + ": got=" + a + " expected=" + b);
        }
    }

    public static void main(String[] args) {
        // 1. Verify GPU billboard math vs vanilla SingleQuadParticle across multiple camera rotations & rolls
        float[][] camAngles = {
            {0f, 0f, 0f},
            {0.7f, -0.4f, 0f},
            {-2.3f, 1.1f, 0.25f},
            {3.14159f, -1.5f, -0.8f},
        };
        float[] rolls = {0f, 0.5f, -1.234f, 2.75f};

        // Vanilla quad corners in SingleQuadParticle.m_5744_:
        // 0: (-1,-1,0) -> uv (u1,v1)
        // 1: (-1,+1,0) -> uv (u1,v0)
        // 2: (+1,+1,0) -> uv (u0,v0)
        // 3: (+1,-1,0) -> uv (u0,v1)
        // Our GL_TRIANGLE_STRIP maps strip vertex [0,1,2,3] -> vanilla corner [0,1,3,2]
        int[] stripToVanilla = {0, 1, 3, 2};
        float[][] vanillaCornerXY = {{-1, -1}, {-1, 1}, {1, 1}, {1, -1}};
        float u0 = 0.125f, v0 = 0.25f, u1 = 0.375f, v1 = 0.5f;
        float[][] vanillaUV = {{u1, v1}, {u1, v0}, {u0, v0}, {u0, v1}};

        Vector3f camRight = new Vector3f();
        Vector3f camUp = new Vector3f();
        Vector3f gpuPos = new Vector3f();
        Vector3f vanPos = new Vector3f();
        float[] gpuUv = new float[2];

        for (float[] ca : camAngles) {
            Quaternionf camRot = new Quaternionf().rotateYXZ(ca[0], ca[1], ca[2]);
            camRight.set(1, 0, 0).rotate(camRot);
            camUp.set(0, 1, 0).rotate(camRot);

            for (float roll : rolls) {
                Quaternionf vanQ = (roll == 0f) ? new Quaternionf(camRot) : new Quaternionf(camRot).rotateZ(roll);
                float cx = 12.5f, cy = -3.25f, cz = 41.75f, size = 0.42f;

                Vector3f[] s = new Vector3f[4];
                Vector3f[] v = new Vector3f[4];
                for (int i = 0; i < 4; i++) {
                    v[i] = new Vector3f(vanillaCornerXY[i][0], vanillaCornerXY[i][1], 0f)
                            .rotate(vanQ).mul(size).add(cx, cy, cz);
                }
                for (int vid = 0; vid < 4; vid++) {
                    ParticleGpuPipeline.expandBillboardCorner(vid, cx, cy, cz, size, roll, camRight, camUp, gpuPos);
                    s[vid] = new Vector3f(gpuPos);
                    int vi = stripToVanilla[vid];
                    vanPos.set(v[vi]);
                    checkNear(gpuPos.x, vanPos.x, 1e-4f, "x mismatch vid=" + vid);
                    checkNear(gpuPos.y, vanPos.y, 1e-4f, "y mismatch vid=" + vid);
                    checkNear(gpuPos.z, vanPos.z, 1e-4f, "z mismatch vid=" + vid);

                    ParticleGpuPipeline.cornerUv(vid, u0, v0, u1, v1, gpuUv);
                    checkNear(gpuUv[0], vanillaUV[vi][0], 1e-6f, "u mismatch vid=" + vid);
                    checkNear(gpuUv[1], vanillaUV[vi][1], 1e-6f, "v mismatch vid=" + vid);
                }

                // Verify identical triangle winding for both triangles of GL_TRIANGLE_STRIP vs QUADS
                // QUADS tri 0: (v0, v1, v2); Strip tri 0 (even): (s0, s1, s2)
                Vector3f nVan0 = new Vector3f(v[1]).sub(v[0]).cross(new Vector3f(v[2]).sub(v[0]));
                Vector3f nStr0 = new Vector3f(s[1]).sub(s[0]).cross(new Vector3f(s[2]).sub(s[0]));
                check(nVan0.dot(nStr0) > 0f, "Triangle 0 winding inverted!");

                // QUADS tri 1: (v0, v2, v3); Strip tri 1 (odd -> OpenGL swaps to s2, s1, s3)
                Vector3f nVan1 = new Vector3f(v[2]).sub(v[0]).cross(new Vector3f(v[3]).sub(v[0]));
                Vector3f nStr1 = new Vector3f(s[1]).sub(s[2]).cross(new Vector3f(s[3]).sub(s[2]));
                check(nVan1.dot(nStr1) > 0f, "Triangle 1 winding inverted!");
            }
        }

        // 2. ABGR8 packing & clamping
        check(ParticleGpuPipeline.packAbgr8(1f, 0f, 0f, 1f) == 0xFF0000FF, "red pack");
        check(ParticleGpuPipeline.packAbgr8(0f, 1f, 0f, 0.5f) == 0x8000FF00, "green half-alpha pack");
        check(ParticleGpuPipeline.packAbgr8(-2f, 5f, Float.NaN, 1.5f) == 0xFF00FF00, "clamp pack");

        // 3. Lightmap UV2 unpacking & clamp
        check(ParticleGpuPipeline.lightCoordU(0x00F000F0) == 15 && ParticleGpuPipeline.lightCoordV(0x00F000F0) == 15, "fullbright");
        check(ParticleGpuPipeline.lightCoordU(0x00A00030) == 3 && ParticleGpuPipeline.lightCoordV(0x00A00030) == 10, "mixed light");
        check(ParticleGpuPipeline.lightCoordU(0x0000FFFF) == 15 && ParticleGpuPipeline.lightCoordV(0xFFFF0000) == 15, "clamped light");

        // 4. Strict Queue<Particle> contract & AsyncParticles yield default check
        try {
            Class<?> ret = ParticleGpuPipeline.class.getMethod("interceptQueue", Object.class, Queue.class).getReturnType();
            check(Queue.class.isAssignableFrom(ret), "interceptQueue must return a Queue subtype, got " + ret);
        } catch (NoSuchMethodException e) {
            throw new AssertionError("Missing interceptQueue(Object, Queue)", e);
        }
        check(!ParticleGpuPipeline.isYieldedToAsyncParticles(),
                "isYieldedToAsyncParticles() must be false in unit test environment");

        System.out.println("ParticleMathCheck: billboard expansion, roll, winding, UV, ABGR8, lightmap, and Queue contract parity passed");
    }
}
