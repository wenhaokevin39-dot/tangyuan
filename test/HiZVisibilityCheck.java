package tangyuan.gl;

/**
 * Pure-Java unit tests for HiZVisibility helpers:
 * LongStreakMap, distSqToAabb, absAngleDeltaDeg, and quantizeBoxKey.
 */
public final class HiZVisibilityCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static boolean approx(double a, double b) {
        return Math.abs(a - b) < 1e-5;
    }

    public static void main(String[] args) throws Exception {
        // 1. LongStreakMap: insert, increment, cap, reset on visible, rehash, prune, clear
        HiZVisibility.LongStreakMap map = new HiZVisibility.LongStreakMap(16);
        check(map.size() == 0 && map.getStreak(42L) == 0, "empty map");

        map.update(42L, true, 10L);
        check(map.getStreak(42L) == 1 && map.size() == 1, "first occluded -> streak 1");
        map.update(42L, true, 11L);
        check(map.getStreak(42L) == 2, "second occluded -> streak 2");
        for (int i = 0; i < 200; i++) map.update(42L, true, 12L + i);
        check(map.getStreak(42L) == 127, "streak must saturate at 127");
        map.update(42L, false, 300L);
        check(map.getStreak(42L) == 0, "visible must reset streak to 0");

        // Trigger multiple rehashes + verify negative & 64-bit BlockPos-like keys
        for (long i = 0; i < 500; i++) {
            long k = (i % 2 == 0) ? (i * 0x10000001L) : (-i * 0x20000003L - 1L);
            map.update(k, (i % 3) == 0, i);
        }
        for (long i = 0; i < 500; i++) {
            long k = (i % 2 == 0) ? (i * 0x10000001L) : (-i * 0x20000003L - 1L);
            int expected = (i % 3) == 0 ? 1 : 0;
            check(map.getStreak(k) == expected, "rehash mismatch at i=" + i + " got=" + map.getStreak(k));
        }

        // Prune older entries while preserving recent entries and open-addressing chains
        map.pruneOlderThan(400L);
        check(map.size() == 100, "expected 100 recent entries after prune, got " + map.size());
        check(map.getStreak(42L) == 0, "pruned key 42 must return 0");
        for (long i = 400; i < 500; i++) {
            long k = (i % 2 == 0) ? (i * 0x10000001L) : (-i * 0x20000003L - 1L);
            int expected = (i % 3) == 0 ? 1 : 0;
            check(map.getStreak(k) == expected, "post-prune mismatch at i=" + i);
        }
        map.clear();
        check(map.size() == 0 && map.getStreak(400L * 0x10000001L) == 0, "clear must empty map");

        // 2. distSqToAabb
        check(approx(HiZVisibility.distSqToAabb(0, 0, 0, -1, -1, -1, 1, 1, 1), 0.0), "inside AABB -> 0");
        check(approx(HiZVisibility.distSqToAabb(1, 0, 0, -1, -1, -1, 1, 1, 1), 0.0), "on face -> 0");
        check(approx(HiZVisibility.distSqToAabb(4, 0, 0, -1, -1, -1, 1, 1, 1), 9.0), "axis offset 3 -> 9");
        check(approx(HiZVisibility.distSqToAabb(4, 5, -3, -1, -1, -1, 1, 1, 1), 9.0 + 16.0 + 4.0), "corner offset");

        // 3. absAngleDeltaDeg (wrap-around accuracy)
        check(approx(HiZVisibility.absAngleDeltaDeg(359f, 1f), 2f), "359 -> 1 = 2");
        check(approx(HiZVisibility.absAngleDeltaDeg(1f, 359f), 2f), "1 -> 359 = 2");
        check(approx(HiZVisibility.absAngleDeltaDeg(-179f, 179f), 2f), "-179 -> 179 = 2");
        check(approx(HiZVisibility.absAngleDeltaDeg(179f, -179f), 2f), "179 -> -179 = 2");
        check(approx(HiZVisibility.absAngleDeltaDeg(720f, 0f), 0f), "720 -> 0 = 0");
        check(approx(HiZVisibility.absAngleDeltaDeg(180f, 0f), 180f), "180 -> 0 = 180");
        check(approx(HiZVisibility.absAngleDeltaDeg(-180f, 0f), 180f), "-180 -> 0 = 180");
        check(approx(HiZVisibility.absAngleDeltaDeg(12.5f, 10.0f), 2.5f), "12.5 -> 10 = 2.5");

        // 4. quantizeBoxKey stability & separation
        long k1 = HiZVisibility.quantizeBoxKey(10.0, 64.0, -20.0, 12.0, 66.0, -18.0);
        long k2 = HiZVisibility.quantizeBoxKey(10.05, 64.02, -20.03, 12.05, 66.02, -18.03);
        long kShift = HiZVisibility.quantizeBoxKey(11.0, 64.0, -20.0, 13.0, 66.0, -18.0);
        long kSize = HiZVisibility.quantizeBoxKey(10.0, 64.0, -20.0, 14.0, 66.0, -18.0);
        check(k1 == k2, "sub-0.5-block jitter must produce identical box key");
        check(k1 != kShift, "1-block shift must produce different box key");
        check(k1 != kSize, "different box size must produce different box key");

        // 5. Pending-queue frame handoff lifecycle (Frame N queue -> Frame N+1 consume; skipped Hi-Z clears)
        testPendingQueueHandoff();

        System.out.println("HiZVisibilityCheck: LongStreakMap, distSqToAabb, absAngleDeltaDeg, quantizeBoxKey, and frame handoff passed");
    }

    private static void testPendingQueueHandoff() throws Exception {
        java.lang.reflect.Field fPending = HiZVisibility.class.getDeclaredField("pendingCount");
        java.lang.reflect.Field fDispatched = HiZVisibility.class.getDeclaredField("dispatchedThisFrame");
        java.lang.reflect.Method mQueue = HiZVisibility.class.getDeclaredMethod(
                "queueQuery", byte.class, long.class,
                double.class, double.class, double.class,
                double.class, double.class, double.class);
        fPending.setAccessible(true);
        fDispatched.setAccessible(true);
        mQueue.setAccessible(true);

        // Start clean
        fPending.setInt(null, 0);
        fDispatched.setBoolean(null, false);

        // Case A: Normal frame N (Hi-Z ran -> dispatchedThisFrame = true before entities queue)
        HiZVisibility.onWorldFrameBegin(1L, 0.0, 64.0, 0.0, 0.0f, 0.0f);
        check(!fDispatched.getBoolean(null), "frame begin must clear dispatchedThisFrame");
        HiZVisibility.dispatchInsideHiZBuild(null, 1L, 0.0, 64.0, 0.0, 0.0f, 0.0f, 16, 16, 5, 0, 0);
        check(fDispatched.getBoolean(null), "dispatchInsideHiZBuild must mark dispatchedThisFrame even when empty");

        // Entities/BEs/Boxes queued during Frame N (after buildFromMainDepth)
        mQueue.invoke(null, (byte) 0, 101L, 10.0, 64.0, 10.0, 11.0, 66.0, 11.0);
        mQueue.invoke(null, (byte) 1, 202L, 12.0, 64.0, 12.0, 13.0, 65.0, 13.0);
        mQueue.invoke(null, (byte) 0, 101L, 10.0, 64.0, 10.0, 11.0, 66.0, 11.0); // duplicate must dedup
        check(fPending.getInt(null) == 2, "expected 2 queued items after dedup, got " + fPending.getInt(null));

        // Frame N ends: must preserve pendingCount for Frame N+1
        HiZVisibility.onWorldFrameEnd();
        check(fPending.getInt(null) == 2, "normal frame end must preserve pendingCount for Frame N+1");
        check(!fDispatched.getBoolean(null), "frame end must reset dispatchedThisFrame");

        // Frame N+1 begins: MUST preserve pendingCount until dispatchInsideHiZBuild consumes it!
        HiZVisibility.onWorldFrameBegin(2L, 0.0, 64.0, 0.0, 0.0f, 0.0f);
        check(fPending.getInt(null) == 2, "Frame N+1 begin must preserve pendingCount from Frame N");

        // Case B: Skipped Hi-Z frame (dispatchedThisFrame stays false) -> onWorldFrameEnd must clear stale queue
        HiZVisibility.onWorldFrameEnd();
        check(fPending.getInt(null) == 0, "skipped-HiZ frame end must clear pendingCount to 0");
        check(!fDispatched.getBoolean(null), "dispatchedThisFrame must remain false");
    }
}
