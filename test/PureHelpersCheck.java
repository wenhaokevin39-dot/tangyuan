package tangyuan;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import tangyuan.profile.TimingStack;
import tangyuan.vanilla.QuadMath;
import tangyuan.vanilla.SeenPartStack;
import tangyuan.vanilla.VanillaColdCache;

/** Pure Java unit tests for QuadMath, SeenPartStack, and TimingStack (zero MC/LWJGL dependency). */
public final class PureHelpersCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void testTimingStack() {
        TimingStack stack = new TimingStack(2);
        TimingStack.Entry outer = new TimingStack.Entry("outer", "OuterRenderer");
        TimingStack.Entry mid = new TimingStack.Entry("mid", "MidRenderer");
        TimingStack.Entry inner = new TimingStack.Entry("inner", "InnerRenderer");

        // outer: [0, 100], mid: [10, 80] (70), inner: [20, 50] (30) + [60, 75] (15)
        stack.push(outer, 0L);
        stack.push(mid, 10L);
        stack.push(inner, 20L);
        stack.pop(50L);
        stack.push(inner, 60L);
        stack.pop(75L);
        check(stack.pop(80L) == 70 && stack.lastSelfNs() == 25, "slow call elapsed and self time");
        stack.pop(100L);

        check(stack.depth() == 0, "stack empty after matching pops");
        check(inner.actualDraws == 2 && inner.totalNs == 45 && inner.selfNs == 45 && inner.maxNs == 30, "inner timing");
        check(mid.actualDraws == 1 && mid.totalNs == 70 && mid.selfNs == 25 && mid.maxNs == 70, "mid timing");
        check(outer.actualDraws == 1 && outer.totalNs == 100 && outer.selfNs == 30 && outer.maxNs == 100, "outer timing");

        // Re-entrant same Entry + negative delta safety
        TimingStack.Entry self = new TimingStack.Entry("self", "SelfRenderer");
        stack.push(self, 200L);
        stack.push(self, 220L);
        stack.pop(210L); // clock rewind -> clamped to 0
        stack.pop(250L);
        check(self.totalNs == 50 && self.selfNs == 50 && self.maxNs == 50, "clock rewind must never go negative");
    }

    private static void testQuadMath() {
        float[] posUv = {
                0, 0, 0, 0, 0,
                16, 0, 0, 1, 0,
                16, 16, 0, 1, 1,
                0, 16, 0, 0, 1,
                0, 0, 16, 0, 0,
                16, 0, 16, 1, 0,
                16, 16, 16, 1, 1,
                0, 16, 16, 0, 1
        };
        float[] norms = {0, 0, -1, 0, 0, 1};
        float[] plain = QuadMath.triangulateQuads(posUv, norms, 2, 0, 1, 0, 1, false);
        check(plain.length == 2 * 6 * 8, "expected 6 vertices * 8 floats per quad");
        // Verify /16.0f scaling and winding (0, 1, 2), (0, 2, 3) on quad 0
        int[] expectedVert = {0, 1, 2, 0, 2, 3};
        for (int k = 0; k < 6; k++) {
            int o = k * 8;
            int vi = expectedVert[k];
            check(plain[o] == 0f && plain[o + 1] == 0f && plain[o + 2] == -1f, "normal mismatch");
            check(plain[o + 3] == posUv[vi * 5 + 3] && plain[o + 4] == posUv[vi * 5 + 4], "plain UV mismatch");
            check(plain[o + 5] == posUv[vi * 5] / 16f && plain[o + 6] == posUv[vi * 5 + 1] / 16f && plain[o + 7] == posUv[vi * 5 + 2] / 16f,
                    "1/16 scaling or winding mismatch at vertex " + k);
        }
        // Sprite UV interpolation into [0.25..0.75, 0.5..1.0]
        float[] spr = QuadMath.triangulateQuads(posUv, norms, 1, 0.25f, 0.75f, 0.5f, 1.0f, true);
        check(spr[3] == 0.25f && spr[4] == 0.5f, "sprite UV (0,0) mismatch");
        check(spr[8 + 3] == 0.75f && spr[8 + 4] == 0.5f, "sprite UV (1,0) mismatch");
        check(spr[16 + 3] == 0.75f && spr[16 + 4] == 1.0f, "sprite UV (1,1) mismatch");

        // Unit-space emitQuadUnit (no 1/16 scaling) for BakedModel
        float[] unit = new float[48];
        int end = QuadMath.emitQuadUnit(unit, 0,
                0, 1, 0,
                0f, 1f, 0f, 0.1f, 0.2f,
                1f, 1f, 0f, 0.9f, 0.2f,
                1f, 1f, 1f, 0.9f, 0.8f,
                0f, 1f, 1f, 0.1f, 0.8f);
        check(end == 48, "emitQuadUnit must write 48 floats");
        check(unit[0] == 0f && unit[1] == 1f && unit[2] == 0f, "unit normal mismatch");
        check(unit[5] == 0f && unit[6] == 1f && unit[7] == 0f, "unit v0 must not be scaled by 1/16");
        check(unit[8 + 5] == 1f && unit[8 + 6] == 1f && unit[8 + 7] == 0f, "unit v1 must not be scaled by 1/16");
        check(unit[16 + 5] == 1f && unit[16 + 6] == 1f && unit[16 + 7] == 1f, "unit v2 must not be scaled by 1/16");
        check(unit[40 + 5] == 0f && unit[40 + 6] == 1f && unit[40 + 7] == 1f, "unit v3 winding mismatch");

        // Forge per-vertex packed normals (low 24 bits: bnx | bny<<8 | bnz<<16) with zero fallback to face normal
        int packedPosXNegZ = (127 & 0xFF) | ((0 & 0xFF) << 8) | (((byte) -127 & 0xFF) << 16);
        int packedZeroWithHighByte = 0x7F000000; // high byte non-zero, low 24 bits zero -> must fall back to face normal
        float[] pn = new float[48];
        int pnEnd = QuadMath.emitQuadUnitVertexNormals(pn, 0,
                0f, 1f, 0f,
                0f, 0f, 0f, 0f, 0f, packedPosXNegZ,
                1f, 0f, 0f, 1f, 0f, packedZeroWithHighByte,
                1f, 1f, 0f, 1f, 1f, 0,
                0f, 1f, 0f, 0f, 1f, packedPosXNegZ);
        check(pnEnd == 48, "emitQuadUnitVertexNormals must write 48 floats");
        check(Math.abs(pn[0] - 1.0f) < 1e-6f && pn[1] == 0f && Math.abs(pn[2] + 1.0f) < 1e-6f, "packed v0 normal mismatch");
        check(pn[8] == 0f && pn[9] == 1f && pn[10] == 0f, "zero low-24-bit v1 must fall back to face normal");
        check(pn[16] == 0f && pn[17] == 1f && pn[18] == 0f, "zero v2 must fall back to face normal");
        check(Math.abs(pn[40] - 1.0f) < 1e-6f && pn[41] == 0f && Math.abs(pn[42] + 1.0f) < 1e-6f, "packed v3 normal mismatch");
    }

    private static void testSeenPartStack() {
        SeenPartStack stack = new SeenPartStack();
        Object partA = new Object();
        Object partB = new Object();
        Object partC = new Object();

        stack.pushScope();
        check(stack.nextLayer(partA) == 0, "first draw of partA -> 0");
        check(stack.nextLayer(partA) == 1, "second draw of partA -> 1");
        check(stack.nextLayer(partB) == 0, "first draw of partB -> 0");
        check(stack.nextLayer(partA) == 2, "third draw of partA -> 2");
        check(stack.nextLayer(partA) == 3, "fourth draw of partA -> 3");
        check(stack.nextLayer(partA) == 4, "fifth draw of partA -> 4 (overflow)");

        // Nested scope must stay completely isolated from outer scope counts
        stack.pushScope();
        check(stack.nextLayer(partA) == 0, "nested partA starts at 0");
        check(stack.nextLayer(partA) == 1, "nested partA second -> 1");
        check(stack.nextLayer(partC) == 0, "nested partC starts at 0");
        stack.popScope();

        // Outer scope resumes seamlessly after nested pop
        check(stack.nextLayer(partA) == 5, "outer partA resumes at 5");
        check(stack.nextLayer(partB) == 1, "outer partB resumes at 1");
        check(stack.nextLayer(partC) == 0, "outer partC was not polluted by inner scope");
        stack.popScope();
        check(stack.depth() == 0 && stack.top() == 0, "stack empty after matching pops");

        // Fresh scope starts clean and forces dynamic growth beyond initial 64 slots
        stack.pushScope();
        for (int i = 0; i < 80; i++) {
            Object p = new Object();
            check(stack.nextLayer(p) == 0, "growth part " + i + " first -> 0");
            check(stack.nextLayer(p) == 1, "growth part " + i + " second -> 1");
        }
        stack.popScope();
        check(stack.depth() == 0 && stack.top() == 0, "stack empty after growth pop");
    }

    private static void testVanillaColdCache() throws Exception {
        // 1. Frame stamp quantization & DEAD sanitization
        long base = 1_000_000_000_000L;
        VanillaColdCache.beginFrame(base);
        check(VanillaColdCache.frameStamp() == base, "beginFrame rewind should adopt base");
        VanillaColdCache.beginFrame(base + 500_000_000L);
        check(VanillaColdCache.frameStamp() == base, "within 1s quantum stamp must stay constant");
        VanillaColdCache.beginFrame(base + 999_999_999L);
        check(VanillaColdCache.frameStamp() == base, "just below 1s quantum stamp must stay constant");
        VanillaColdCache.beginFrame(base + 1_000_000_000L);
        check(VanillaColdCache.frameStamp() == base + 1_000_000_000L, "at 1s quantum stamp must advance");
        VanillaColdCache.beginFrame(base + 500_000_000L);
        check(VanillaColdCache.frameStamp() == base + 500_000_000L, "rewind must refresh stamp");
        VanillaColdCache.beginFrame(Long.MIN_VALUE);
        check(VanillaColdCache.frameStamp() == Long.MIN_VALUE + 1L, "DEAD stamp must be sanitized");

        // 2. Inactive state returns null; connect() without Fangtang returns false and enables standalone safety valve
        check(!VanillaColdCache.active(), "inactive by default");
        check(!VanillaColdCache.isFangtangManaged(), "not fangtang-managed by default");
        check(!VanillaColdCache.isStandaloneActive(), "standalone not active before connect()");
        check(VanillaColdCache.track(new Object(), 64L, base) == null, "track returns null when inactive");
        check(!VanillaColdCache.connect(), "connect returns false without Fangtang on classpath");
        check(VanillaColdCache.isStandaloneActive(), "connect without Fangtang activates standalone safety valve");
        check(!VanillaColdCache.isFangtangManaged(), "must not claim fangtang-managed without Fangtang");
        check(VanillaColdCache.active(), "pool must be active in standalone mode");
        check(!VanillaColdCache.connect(), "repeat connect without Fangtang still returns false");

        // 3. Test standalone soft/hard eviction & reset preserving standalone mode via reflection
        Method resetForTest = VanillaColdCache.class.getDeclaredMethod("resetForTest", boolean.class);
        resetForTest.setAccessible(true);
        Method sweepForTest = VanillaColdCache.class.getDeclaredMethod("runStandaloneSweepForTest", long.class, long.class, long.class);
        sweepForTest.setAccessible(true);

        resetForTest.invoke(null, true);
        Object payload = new Object();
        long tNow = base + 200_000_000_000L;
        long tCold = tNow - 65_000_000_000L;

        // Soft pressure: cold (2000B) + hot (1000B) = 3000B, soft=1500B, hard=4000B
        // Must evict cold slot (even though 2000 > 3000-1500=1500!) and keep hot slot
        VanillaColdCache.Slot<Object> sCold = VanillaColdCache.track(payload, 2000L, tCold);
        VanillaColdCache.Slot<Object> sHot = VanillaColdCache.track(payload, 1000L, tNow);
        check(sCold != null && sHot != null, "standalone slots tracked");
        long softFreed = (long) sweepForTest.invoke(null, tNow, 1500L, 4000L);
        check(softFreed == 2000L, "standalone soft sweep must evict oversized cold slot, freed=" + softFreed);
        check(sCold.isDead() && sCold.get(tNow) == null, "cold slot must be dead");
        check(!sHot.isDead() && sHot.get(tNow) == payload, "hot slot must survive soft sweep");
        check(VanillaColdCache.standaloneEvictions() == 1L && VanillaColdCache.standaloneFreedBytes() == 2000L,
                "standalone counters mismatch after soft sweep");

        // Hard pressure: 3 hot slots (oldest=1000B, mid=1000B, newest=1000B) = 3000B, soft=500B, hard=1500B
        // No cold slots; must force-evict oldest & mid (2000B) leaving newest (1000B <= 1500B)
        resetForTest.invoke(null, true);
        VanillaColdCache.Slot<Object> hOldest = VanillaColdCache.track(payload, 1000L, tNow - 3_000_000_000L);
        VanillaColdCache.Slot<Object> hMid = VanillaColdCache.track(payload, 1000L, tNow - 2_000_000_000L);
        VanillaColdCache.Slot<Object> hNewest = VanillaColdCache.track(payload, 1000L, tNow - 1_000_000_000L);
        long hardFreed = (long) sweepForTest.invoke(null, tNow, 500L, 1500L);
        check(hardFreed == 2000L, "standalone hard sweep must force-evict 2 oldest hot slots, freed=" + hardFreed);
        check(hOldest.isDead() && hMid.isDead(), "oldest & mid hot slots must be evicted under hard pressure");
        check(!hNewest.isDead() && hNewest.get(tNow) == payload, "newest hot slot must survive hard sweep");
        check(VanillaColdCache.standaloneEvictions() == 2L && VanillaColdCache.standaloneFreedBytes() == 2000L,
                "standalone counters mismatch after hard sweep");

        // reset() must preserve standalone mode and clear tracked slots
        VanillaColdCache.reset();
        check(VanillaColdCache.isStandaloneActive(), "reset() must preserve standalone mode");
        long postResetFreed = (long) sweepForTest.invoke(null, tNow, 0L, 0L);
        check(postResetFreed == 0L, "reset() must clear previously tracked slots");

        // 4. Reset to unmanaged and test Fangtang snapshot/evict Slot lifecycle & probe saturation purely
        resetForTest.invoke(null, false);
        Constructor<VanillaColdCache> ctor = VanillaColdCache.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Field currentField = VanillaColdCache.class.getDeclaredField("current");
        currentField.setAccessible(true);
        Method snapshotMethod = VanillaColdCache.class.getDeclaredMethod("snapshot");
        snapshotMethod.setAccessible(true);
        Method evictMethod = VanillaColdCache.class.getDeclaredMethod("evict", long.class, long.class);
        evictMethod.setAccessible(true);

        currentField.set(null, ctor.newInstance());
        try {
            check(VanillaColdCache.active(), "pool active");
            long now = System.nanoTime();
            long cold = now - 61_000_000_000L;

            check(VanillaColdCache.track(null, 64L, now) == null, "null value rejected");
            check(VanillaColdCache.track(payload, 0L, now) == null, "zero bytes rejected");
            check(VanillaColdCache.track(payload, -1L, now) == null, "negative bytes rejected");

            VanillaColdCache.Slot<Object> active = VanillaColdCache.track(payload, 100L, now);
            VanillaColdCache.Slot<Object> renewed = VanillaColdCache.track(payload, 100L, cold);
            VanillaColdCache.Slot<Object> invalidated = VanillaColdCache.track(payload, 100L, cold);
            VanillaColdCache.Slot<Object> victim = VanillaColdCache.track(payload, 100L, cold);
            VanillaColdCache.Slot<Object> deadInit = VanillaColdCache.track(payload, 100L, Long.MIN_VALUE);

            check(active != null && renewed != null && invalidated != null && victim != null && deadInit != null, "slots tracked");
            check(deadInit.get(now) == payload, "DEAD input stamp must be sanitized on track");

            long[] snap = (long[]) snapshotMethod.invoke(null);
            check(snap[0] == 500L && snap[1] == 300L && snap[2] == 5L && snap[3] == 3L,
                    "initial snapshot mismatch: " + java.util.Arrays.toString(snap));

            // Reheat renewed before evict; invalidate another cold slot
            check(renewed.get(System.nanoTime()) == payload, "renewed hit");
            invalidated.invalidate();
            check(invalidated.get(now) == null, "invalidated get returns null");

            long freed = (long) evictMethod.invoke(null, 1000L, 50_000_000L);
            check(freed == 100L, "only victim should be detached, freed=" + freed);
            check(victim.get(now) == null, "victim detached");
            check(active.get(now) == payload && renewed.get(now) == payload, "active and renewed survive");

            // Probe saturation: fill all 32768 slots strongly, next track must fail bounded probe
            VanillaColdCache.reset();
            ArrayList<VanillaColdCache.Slot<Object>> pin = new ArrayList<>(32768);
            for (int i = 0; i < 32768; i++) {
                VanillaColdCache.Slot<Object> s = VanillaColdCache.track(payload, 8L, now);
                check(s != null, "slot " + i + " should fit before saturation");
                pin.add(s);
            }
            check(VanillaColdCache.track(payload, 8L, now) == null, "32769th live slot must return null on saturation");
            // Invalidate one slot in the next probe window [32..63] and verify track reclaims it
            pin.get(32).invalidate();
            VanillaColdCache.Slot<Object> reclaimed = VanillaColdCache.track(payload, 8L, now);
            check(reclaimed != null, "invalidated slot within probe window must be reusable");
            pin.add(reclaimed);
            VanillaColdCache.reset();
        } finally {
            currentField.set(null, null);
        }
    }

    public static void main(String[] args) throws Exception {
        testQuadMath();
        testSeenPartStack();
        testTimingStack();
        testVanillaColdCache();
        System.out.println("PureHelpersCheck: QuadMath, SeenPartStack, TimingStack, VanillaColdCache passed");
    }
}
