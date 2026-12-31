package tangyuan.gl;

import java.nio.ByteBuffer;

/**
 * Verifies StagingArena standalone fallback DirectByteBuffer spike-shrink safety valve
 * (active when Fangtang is absent).
 */
public final class StandaloneSafetyValveCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        check(!StagingArena.isBridgeAvailable(), "StandaloneSafetyValveCheck must run without Fangtang on classpath");

        try (StagingArena arena = new StagingArena()) {
            StagingArena.Slot slot = arena.newSlot();
            int fourMiB = 4 * 1024 * 1024;
            int fourKiB = 4 * 1024;
            int twoMiB = 2 * 1024 * 1024;

            // 1. Spike to 4 MiB fallback buffer
            ByteBuffer bb = slot.reserve(fourMiB);
            check(bb != null && bb.capacity() >= fourMiB, "expected >=4 MiB fallback buffer");
            check(arena.stagingBytes() == fourMiB, "expected stagingBytes=4MiB, got " + arena.stagingBytes());
            slot.releaseSlice();

            // 2. 599 low-usage frames (4 KiB <= 4 MiB / 4): buffer must remain allocated
            for (int f = 1; f <= 599; f++) {
                ByteBuffer low = slot.reserve(fourKiB);
                check(low.capacity() == fourMiB, "buffer shrunk early on frame " + f);
                arena.releaseFrame();
                check(arena.stagingBytes() == fourMiB,
                        "fallback buffer released early on frame " + f + ": " + arena.stagingBytes());
            }

            // 3. Frame 600 of low usage: must automatically release buf -> stagingBytes() == 0
            slot.reserve(fourKiB);
            arena.releaseFrame();
            check(arena.stagingBytes() == 0L,
                    "expected fallback buffer released on frame 600, got " + arena.stagingBytes());

            // 4. Continuous high-usage frames (>= 2 MiB on 4 MiB cap) must NEVER release prematurely
            ByteBuffer bb2 = slot.reserve(fourMiB);
            check(bb2.capacity() == fourMiB, "re-allocated 4 MiB buffer");
            arena.releaseFrame();
            for (int f = 1; f <= 700; f++) {
                ByteBuffer hi = slot.reserve(twoMiB);
                check(hi.capacity() == fourMiB, "high-usage buffer changed unexpectedly on frame " + f);
                arena.releaseFrame();
                check(arena.stagingBytes() == fourMiB,
                        "high-usage buffer must never shrink on frame " + f);
            }
        }

        System.out.println("StandaloneSafetyValveCheck PASSED: 4MiB spike retained 599 low frames, released on 600, high-usage retained 700+");
    }
}
