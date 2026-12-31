package fangtang.core;

import fangtang.api.FangtangApi;
import fangtang.api.ManagedResource;
import fangtang.api.OffHeapArena;
import fangtang.core.Model.ArenaInfo;
import fangtang.core.Model.PressureLevel;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import tangyuan.gl.StagingArena;

/**
 * Integration test exercising Tangyuan's zero-compile-dependency StagingArena
 * against Fangtang's real OffHeapArenaManager and ProgressiveEviction without
 * starting Minecraft or touching OpenGL.
 */
public final class TangyuanArenaIntegration {
    private static final long MIB = 1024L * 1024L;
    private static final ByteOrder NATIVE = ByteOrder.nativeOrder();

    private static void verifyNativeOrderAndFloatBytes(ByteBuffer bb) {
        assert bb != null : "buffer must not be null";
        assert bb.order() == NATIVE : "ByteBuffer order must be nativeOrder " + NATIVE + ", got " + bb.order();
        FloatBuffer fb = bb.asFloatBuffer();
        assert fb.order() == NATIVE : "FloatBuffer view order must be nativeOrder " + NATIVE + ", got " + fb.order();

        float sample = 123.456f;
        int expectedBits = Float.floatToRawIntBits(sample);
        bb.clear();
        bb.putFloat(0, sample);
        if (NATIVE == ByteOrder.LITTLE_ENDIAN) {
            assert (bb.get(0) & 0xFF) == (expectedBits & 0xFF);
            assert (bb.get(1) & 0xFF) == ((expectedBits >>> 8) & 0xFF);
            assert (bb.get(2) & 0xFF) == ((expectedBits >>> 16) & 0xFF);
            assert (bb.get(3) & 0xFF) == ((expectedBits >>> 24) & 0xFF);
        } else {
            assert (bb.get(0) & 0xFF) == ((expectedBits >>> 24) & 0xFF);
            assert (bb.get(1) & 0xFF) == ((expectedBits >>> 16) & 0xFF);
            assert (bb.get(2) & 0xFF) == ((expectedBits >>> 8) & 0xFF);
            assert (bb.get(3) & 0xFF) == (expectedBits & 0xFF);
        }
        assert Float.floatToRawIntBits(fb.get(0)) == expectedBits : "FloatBuffer readback mismatch";
    }

    private static ArenaInfo arenaInfo(OffHeapArenaManager manager, String id) {
        for (ArenaInfo info : manager.snapshot().arenas()) {
            if (id.equals(info.id())) return info;
        }
        return null;
    }

    public static void main(String[] args) {
        assert StagingArena.isBridgeAvailable() : "Fangtang MethodHandle bridge must be available";

        AtomicInteger worldGen = new AtomicInteger(0);
        ResourceRegistry registry = new ResourceRegistry(null);
        OffHeapArenaManager manager = new OffHeapArenaManager(
                64L * MIB,
                1536L * MIB,
                registry,
                worldGen::get,
                msg -> { throw new AssertionError("Unexpected arena warning: " + msg); }
        );
        manager.updateSystemAvailable(8192L * MIB);

        FangtangApi.Backend backend = (FangtangApi.Backend) Proxy.newProxyInstance(
                FangtangApi.class.getClassLoader(),
                new Class<?>[]{FangtangApi.Backend.class},
                (proxy, method, values) -> switch (method.getName()) {
                    case "currentWorldGen" -> worldGen.get();
                    case "register" -> registry.register((ManagedResource) values[0]);
                    case "openArena" -> manager.openArena(
                            (String) values[0],
                            (String) values[1],
                            (Long) values[2],
                            (Boolean) values[3]
                    );
                    default -> throw new AssertionError("Unexpected backend call: " + method);
                }
        );

        // Sanity: unbound Fangtang falls back cleanly to BufferUtils native-order direct buffer
        try (StagingArena unbound = new StagingArena()) {
            StagingArena.Slot slot = unbound.newSlot();
            ByteBuffer bb = slot.reserve(5000);
            assert !unbound.isManaged() : "unbound StagingArena must not be managed";
            verifyNativeOrderAndFloatBytes(bb);
            assert unbound.stagingBytes() == 8192L : "expected 8192 fallback bytes, got " + unbound.stagingBytes();
        }

        FangtangApi.bind(backend);
        try (StagingArena staging = new StagingArena()) {
            StagingArena.Slot slotA = staging.newSlot();
            StagingArena.Slot slotB = staging.newSlot();

            // 1. First reserve opens "tangyuan:streaming_staging" and guarantees nativeOrder
            ByteBuffer b1 = slotA.reserve(10000); // rounds up to 16 KiB
            assert staging.isManaged() : "StagingArena must be managed when Fangtang is bound";
            verifyNativeOrderAndFloatBytes(b1);
            ArenaInfo info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info != null : "arena tangyuan:streaming_staging must exist";
            assert info.boundWorldGen() == 0 : "expected boundWorldGen=0 initially";
            assert info.activeBytes() == 16384L : "expected 16 KiB active, got " + info.activeBytes();
            assert info.pooledIdleBytes() == 0L;

            // 2. Same-frame reuse (activeBytes unchanged) & resize/grow (returns old block first)
            ByteBuffer b1Reuse = slotA.reserve(12000);
            assert b1Reuse == b1 : "same-frame reuse must return same ByteBuffer instance";
            assert b1Reuse.position() == 0 && b1Reuse.limit() == b1Reuse.capacity();
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.activeBytes() == 16384L : "same-frame reuse must not change activeBytes";

            ByteBuffer b1Grown = slotA.reserve(60000); // releases 16 KiB -> pool, acquires 64 KiB
            verifyNativeOrderAndFloatBytes(b1Grown);
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.activeBytes() == 65536L : "expected 64 KiB active after grow, got " + info.activeBytes();
            assert info.pooledIdleBytes() == 16384L : "expected 16 KiB returned to idle pool, got " + info.pooledIdleBytes();
            assert info.cleanerReclaimedLeaks() == 0L;

            ByteBuffer b2 = slotB.reserve(30000); // acquires 32 KiB
            verifyNativeOrderAndFloatBytes(b2);
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.activeBytes() == 65536L + 32768L;

            staging.releaseFrame();
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.activeBytes() == 0L : "releaseFrame must return all active slices";
            assert info.pooledIdleBytes() == 16384L + 65536L + 32768L : "unexpected pooledIdleBytes=" + info.pooledIdleBytes();
            assert info.cleanerReclaimedLeaks() == 0L;

            // 3. Next frame reuse of same size hits idle pool (peakBytes does not grow)
            long peakBefore = info.peakBytes();
            ByteBuffer b1Next = slotA.reserve(65536);
            ByteBuffer b2Next = slotB.reserve(32768);
            verifyNativeOrderAndFloatBytes(b1Next);
            verifyNativeOrderAndFloatBytes(b2Next);
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.peakBytes() == peakBefore : "pool hit must not raise peakBytes: " + info.peakBytes() + " vs " + peakBefore;
            assert info.activeBytes() == 65536L + 32768L;
            staging.releaseFrame();

            // 4. World generation 0 -> 1 auto-rebinds arena to boundWorldGen == 1
            worldGen.set(1);
            ByteBuffer bw1 = slotA.reserve(65536);
            verifyNativeOrderAndFloatBytes(bw1);
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info != null && info.boundWorldGen() == 1 && !info.stale() : "expected rebound arena worldGen=1, got " + info;
            staging.releaseFrame();
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.activeBytes() == 0L && info.pooledIdleBytes() == 65536L;

            // 5. ProgressiveEviction: manual drain and HIGH pressure
            ProgressiveEviction worker = new ProgressiveEviction(registry, () -> 0L);
            worker.enable(true);
            worker.requestManualDrain(1024L * 1024L);
            worker.sample(worker.epoch(), PressureLevel.NORMAL, registry.captureLedger(1, 1), 1);
            worker.frame(1, Runnable::run);
            assert worker.status().contains("detachedBytes=65536") : "manual drain status: " + worker.status();
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.pooledIdleBytes() == 0L : "manual drain must clear pooledIdleBytes";

            // Reallocate after manual drain and verify nativeOrder
            ByteBuffer bAfterManual = slotA.reserve(65536);
            verifyNativeOrderAndFloatBytes(bAfterManual);
            staging.releaseFrame();

            // HIGH pressure eviction
            worker.sample(worker.epoch(), PressureLevel.HIGH, registry.captureLedger(1, 1), 1);
            worker.frame(1, Runnable::run);
            assert worker.status().contains("detachedBytes=131072") : "HIGH drain status: " + worker.status();
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info.pooledIdleBytes() == 0L : "HIGH pressure eviction must clear pooledIdleBytes";

            // Reallocate after HIGH eviction and verify nativeOrder
            ByteBuffer bAfterHigh = slotA.reserve(65536);
            verifyNativeOrderAndFloatBytes(bAfterHigh);
            staging.releaseFrame();

            // 6. World generation 1 -> 2: old arena becomes stale & idle pool cleared immediately;
            //    next frame reserve opens new arena bound to worldGen == 2
            OffHeapArena oldRef = manager.openArena(StagingArena.ARENA_ID, "tangyuan", StagingArena.MAX_BYTES, true);
            assert oldRef.boundWorldGen() == 1 && oldRef.pooledIdleBytes() == 65536L;
            worldGen.set(2);
            manager.onWorldGenChanged(2);
            assert oldRef.isStale() : "old arena must be marked stale on worldGen 1 -> 2";
            assert oldRef.pooledIdleBytes() == 0L : "stale arena must clear pooledIdleBytes immediately";

            ByteBuffer bw2 = slotA.reserve(32768);
            verifyNativeOrderAndFloatBytes(bw2);
            info = arenaInfo(manager, StagingArena.ARENA_ID);
            assert info != null && info.boundWorldGen() == 2 && !info.stale() : "expected new arena worldGen=2, got " + info;
            assert oldRef.isClosed() : "old stale arena should be closed on replacement";
            staging.releaseFrame();

            // 7. sysAvail safety floor denial -> seamless fallback to BufferUtils
            long deniedBefore = manager.snapshot().deniedSysAvailCount();
            manager.updateSystemAvailable(512L * MIB); // below 1536 MiB safety floor
            ByteBuffer fallback = slotA.reserve(10000); // needs 16 KiB
            verifyNativeOrderAndFloatBytes(fallback);
            assert fallback.capacity() >= 10000;
            long deniedAfter = manager.snapshot().deniedSysAvailCount();
            assert deniedAfter >= deniedBefore + 1 : "expected deniedSysAvailCount to increment";
            assert staging.stagingBytes() >= 16384L : "fallback bytes must be reflected in stagingBytes()";

            // Also verify staging.close() cleans up arena and leaves zero leaks
            staging.close();
            assert !staging.isManaged() : "closed StagingArena must not be managed";
            assert staging.stagingBytes() == 0L : "closed StagingArena must have 0 stagingBytes";
            var snap = manager.snapshot();
            assert snap.activeBytes() == 0L : "expected activeBytes=0 after close, got " + snap.activeBytes();
            assert snap.pooledIdleBytes() == 0L : "expected pooledIdleBytes=0 after close, got " + snap.pooledIdleBytes();
            assert snap.cleanerReclaimedLeaks() == 0L : "expected 0 cleaner leaks, got " + snap.cleanerReclaimedLeaks();
            assert arenaInfo(manager, StagingArena.ARENA_ID) == null : "closed arena should be removed from manager";

            System.out.println("[PASS] Tangyuan arena integration: nativeOrder, reuse/grow, pool hit, manual+HIGH eviction, worldGen 0->1->2, sysAvail fallback, close");
        } finally {
            manager.close();
            FangtangApi.unbind(backend);
        }
    }
}
