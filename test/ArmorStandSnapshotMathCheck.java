package tangyuan.vanilla;

import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix4f;
import tangyuan.core.Mesh;
import tangyuan.core.RenderPass;

/**
 * Pure unit tests for Tangyuan 0.15.0:
 *   1. ArmorStandSnapshotCache local-matrix round-trip across camera translation & rotation
 *   2. Consumer capturedMask completeness check
 *   3. RenderPass pooled Batch reuse across multiple frames with zero stale leakage
 */
public final class ArmorStandSnapshotMathCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static boolean approx(float a, float b, float eps) {
        return Math.abs(a - b) < eps;
    }

    public static void main(String[] args) {
        // 1. Local-matrix round-trip math across camera translation + rotation
        Matrix4f recBase = new Matrix4f()
                .translate(12.5f, -3.25f, -40.75f)
                .rotateY((float) Math.toRadians(37.0))
                .rotateX((float) Math.toRadians(-11.0));
        Matrix4f invRecBase = new Matrix4f(recBase).invert();
        Matrix4f limbRel = new Matrix4f()
                .translate(0.125f, 1.375f, -0.0625f)
                .rotateZYX(0.3f, -0.7f, 0.5f)
                .scale(1.0f, 1.0f, 1.0f);
        Matrix4f recordedPartPose = new Matrix4f(recBase).mul(limbRel);
        Matrix4f local = new Matrix4f();
        check(ArmorStandSnapshotCache.computeLocalPose(invRecBase, recordedPartPose, local), "computeLocalPose");
        float[] localMats = new float[16];
        local.get(localMats, 0);

        // New frame with completely different camera translation & rotation
        Matrix4f newBase = new Matrix4f()
                .translate(-85.0f, 14.5f, 22.25f)
                .rotateY((float) Math.toRadians(-142.0))
                .rotateX((float) Math.toRadians(28.0));
        Matrix4f tmp = new Matrix4f();
        Matrix4f replayed = new Matrix4f();
        ArmorStandSnapshotCache.replayWorldPose(newBase, localMats, 0, tmp, replayed);
        Matrix4f expected = new Matrix4f(newBase).mul(limbRel);
        float[] rArr = new float[16], eArr = new float[16];
        replayed.get(rArr, 0);
        expected.get(eArr, 0);
        for (int i = 0; i < 16; i++) {
            check(approx(rArr[i], eArr[i], 1e-4f), "round-trip mismatch at idx " + i + ": " + rArr[i] + " vs " + eArr[i]);
        }

        // 2. Consumer completeness bitmask checks
        check(!ArmorStandSnapshotCache.isAllConsumersCaptured(0, 0), "0 consumers must abort");
        check(ArmorStandSnapshotCache.isAllConsumersCaptured(1, 0b1), "1/1 captured");
        check(!ArmorStandSnapshotCache.isAllConsumersCaptured(2, 0b01), "1/2 must abort");
        check(ArmorStandSnapshotCache.isAllConsumersCaptured(3, 0b111), "3/3 captured");
        check(!ArmorStandSnapshotCache.isAllConsumersCaptured(3, 0b101), "missing middle consumer must abort");
        check(!ArmorStandSnapshotCache.isAllConsumersCaptured(17, (1 << 17) - 1), "> MAX_CONSUMERS must abort");

        // 3. RenderPass pooled Batch reuse across multiple frames with zero stale leakage
        float[] tri = {0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0};
        Mesh mA = Mesh.build(tri);
        float[] tri2 = tri.clone();
        tri2[5] = 0.5f;
        Mesh mB = Mesh.build(tri2);
        Matrix4f id = new Matrix4f();

        List<String> seenKeys = new ArrayList<>();
        List<Integer> seenMeshIds = new ArrayList<>();
        int[] flushLifecycle = {0, 0};
        RenderPass.Backend<String, Integer> recBackend = new RenderPass.Backend<>() {
            @Override public Integer pack(List<RenderPass.Part> parts, int verts) { return verts; }
            @Override public void draw(String key, Integer buf, int verts, RenderPass.Stats s) {}
            @Override public void release(Integer buf) {}
            @Override public void beginResidentFlush() { flushLifecycle[0]++; }
            @Override public void endResidentFlush() { flushLifecycle[1]++; }
            @Override public boolean tryResident(String key, List<RenderPass.Part> visible, boolean tn, RenderPass.Stats s) {
                for (RenderPass.Part p : visible) {
                    seenKeys.add(key);
                    seenMeshIds.add(p.mesh.id);
                }
                return true;
            }
        };

        RenderPass.PartPool pool = new RenderPass.PartPool();
        for (int frame = 0; frame < 5; frame++) {
            seenKeys.clear();
            seenMeshIds.clear();
            RenderPass<String, Integer> rp = new RenderPass<>(
                    null, recBackend, id, false, true, RenderPass.Order.OPAQUE, false, pool);
            if ((frame & 1) == 0) {
                rp.submit("matA", mA, id, 1, 1, 1, 1, 0);
                rp.submit("matB", mB, id, 1, 1, 1, 1, 0);
                rp.submit("matA", mA, id, 1, 1, 1, 1, 0);
            } else {
                rp.submit("matC", mB, id, 1, 1, 1, 1, 0);
            }
            RenderPass.Stats st = rp.finish(1);
            pool.reset();
            check(flushLifecycle[0] == frame + 1 && flushLifecycle[1] == frame + 1, "flush lifecycle balanced");
            check(st.errors == 0, "no errors on frame " + frame);
            if ((frame & 1) == 0) {
                check(st.drawn == 3 && seenKeys.equals(List.of("matA", "matA", "matB"))
                                && seenMeshIds.equals(List.of(mA.id, mA.id, mB.id)),
                        "unexpected even frame " + frame + ": " + seenKeys + " " + seenMeshIds);
            } else {
                check(st.drawn == 1 && seenKeys.equals(List.of("matC"))
                                && seenMeshIds.equals(List.of(mB.id)),
                        "stale leakage on odd frame " + frame + ": " + seenKeys + " " + seenMeshIds);
            }
        }
        pool.clear();

        // 4. Tangyuan 0.22.0: BannerSnapshotCache sway math, standing/wall local transforms & flag pivot
        float sway0 = BannerSnapshotCache.computeFlagXRot(10, 64, -20, 1000L, 0.0f);
        float sway50 = BannerSnapshotCache.computeFlagXRot(10, 64, -20, 1050L, 0.0f);
        float sway100 = BannerSnapshotCache.computeFlagXRot(10, 64, -20, 1100L, 0.0f);
        check(approx(sway0, sway100, 1e-6f), "banner sway must have period 100 ticks: " + sway0 + " vs " + sway100);
        check(Math.abs(sway0 - sway50) > 1e-3f, "banner sway must oscillate at half-period");
        float expectedPeak = (-0.0125f + 0.01f) * (float) Math.PI;
        float expectedTrough = (-0.0125f - 0.01f) * (float) Math.PI;
        check(sway0 >= expectedTrough - 1e-5f && sway0 <= expectedPeak + 1e-5f,
                "banner sway out of vanilla bounds: " + sway0);

        Matrix4f camPose = new Matrix4f()
                .translate(-15.25f, 4.5f, 33.75f)
                .rotateY((float) Math.toRadians(52.0));
        Matrix4f standLocal = new Matrix4f();
        BannerSnapshotCache.buildStandingBannerLocal(67.5f, standLocal);
        Matrix4f standBanner = new Matrix4f(camPose).mul(standLocal);
        Matrix4f standFlag = new Matrix4f();
        BannerSnapshotCache.buildFlagFromBanner(standBanner, sway0, standFlag);

        Matrix4f invStandBanner = new Matrix4f(standBanner).invert();
        Matrix4f invStandFlag = new Matrix4f(standFlag).invert();
        Matrix4f delta = new Matrix4f();
        check(BannerSnapshotCache.isNearIdentity(delta.set(invStandBanner).mul(standBanner)),
                "standing pole/bar must match bannerMat");
        check(!BannerSnapshotCache.isNearIdentity(delta.set(invStandBanner).mul(standFlag)),
                "standing flag must NOT match static bannerMat");
        check(BannerSnapshotCache.isNearIdentity(delta.set(invStandFlag).mul(standFlag)),
                "standing flag must match flagMat");

        Matrix4f wallLocal = new Matrix4f();
        BannerSnapshotCache.buildWallBannerLocal(90.0f, wallLocal);
        Matrix4f wallBanner = new Matrix4f(camPose).mul(wallLocal);
        Matrix4f wallFlag = new Matrix4f();
        BannerSnapshotCache.buildFlagFromBanner(wallBanner, sway50, wallFlag);
        check(BannerSnapshotCache.isNearIdentity(delta.set(wallBanner).invert().mul(wallBanner)),
                "wall bar must match wallBanner");
        check(BannerSnapshotCache.isNearIdentity(delta.set(wallFlag).invert().mul(wallFlag)),
                "wall flag must match wallFlag");
        // Verify wall banner pivot moves along local -Y by 2.0 * (-SCALE) = +1.3333 world units
        float dy = wallFlag.m31() - wallBanner.m31();
        check(approx(dy, 2.0f * (2.0f / 3.0f), 1e-3f), "banner flag pivot Y offset mismatch: " + dy);

        // 5. Tangyuan 0.22.1: BannerSnapshotCache dispatch mainBufferSource nesting stack
        check(!BannerSnapshotCache.isInMainDispatch(), "dispatch stack starts empty");
        BannerSnapshotCache.enterDispatchFlag(true);
        check(BannerSnapshotCache.isInMainDispatch(), "outer main dispatch must be true");
        BannerSnapshotCache.enterDispatchFlag(false);
        check(!BannerSnapshotCache.isInMainDispatch(), "nested non-main dispatch must be false");
        BannerSnapshotCache.exitDispatch();
        check(BannerSnapshotCache.isInMainDispatch(), "restored outer main dispatch must be true");
        BannerSnapshotCache.exitDispatch();
        check(!BannerSnapshotCache.isInMainDispatch(), "dispatch stack empty after exit");

        System.out.println("ArmorStandSnapshotMathCheck: local-matrix round-trip, consumer bitmask, RenderPass pooling, and BannerSnapshotCache math/dispatch passed");
    }
}
