package tangyuan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.ParticleGpuPipeline;
import tangyuan.hud.HotbarItemFboCache;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.vanilla.BakedModelMesher;
import tangyuan.vanilla.ModelPartMesher;
import tangyuan.vanilla.VanillaColdCache;

/**
 * Zero-compile-dependency soft ledger bridge to Fangtang 0.2.0.
 * Binds {@code fangtang.api.FangtangApi#reportGauge} once via MethodHandle
 * and reports Tangyuan's HEAP / NATIVE / VRAM gauges at 1 Hz on the render thread.
 */
public final class FangtangBridge {
    private static final long REPORT_INTERVAL_NS = 1_000_000_000L;
    private static final MethodHandle REPORT_GAUGE = resolveHandle();
    private static long lastReportNs;

    private FangtangBridge() {
    }

    private static MethodHandle resolveHandle() {
        try {
            Class<?> api = Class.forName("fangtang.api.FangtangApi");
            MethodType type = MethodType.methodType(
                    boolean.class,
                    String.class, String.class, String.class, String.class,
                    boolean.class, long.class, long.class,
                    int.class, int.class, double.class, double.class
            );
            return MethodHandles.publicLookup().findStatic(api, "reportGauge", type);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void maybeReportOnFrameEnd() {
        MethodHandle h = REPORT_GAUGE;
        if (h == null) return;
        long now = System.nanoTime();
        if (lastReportNs != 0L && (now - lastReportNs) < REPORT_INTERVAL_NS) return;
        lastReportNs = now;

        long meshBytes = EntityPipeline.meshStoreBytes();
        int meshEntries = EntityPipeline.meshStoreEntries();
        long hotbarVram = HotbarItemFboCache.vramBytes();
        long vram = EntityPipeline.vramBytes() + HudBatchPipeline.vramBytes() + ParticleGpuPipeline.vramBytes();

        report(h, "tangyuan:mesh_store", "HEAP", "COLD_CACHE", false,
                meshBytes, meshBytes, meshEntries, -1, -1.0, 2.0);
        if (!VanillaColdCache.connect()) {
            long bakedBytes = ModelPartMesher.estimatedBytes() + BakedModelMesher.estimatedBytes();
            int bakedEntries = ModelPartMesher.entryCount() + BakedModelMesher.entryCount();
            report(h, "tangyuan:baked_model_cache", "HEAP", "COLD_CACHE", false,
                    bakedBytes, bakedBytes, bakedEntries, -1, -1.0, 1.5);
        }
        report(h, "tangyuan:hotbar_fbo", "VRAM", "WARM_CACHE", false,
                hotbarVram, hotbarVram, HotbarItemFboCache.validSlotCount(), 0,
                HotbarItemFboCache.hitRate(), 0.5);
        if (!EntityPipeline.isStagingArenaManaged()) {
            long staging = EntityPipeline.stagingBytes() + HudBatchPipeline.stagingBytes();
            report(h, "tangyuan:streaming_staging", "NATIVE", "COLD_CACHE", true,
                    staging, staging, -1, -1, -1.0, 0.2);
        }
        report(h, "tangyuan:gpu_resident", "VRAM", "WARM_CACHE", false,
                vram, vram, -1, -1, -1.0, 1.0);
        long hizVram = HiZPyramid.vramBytes();
        report(h, "tangyuan:hiz_pyramid", "VRAM", "WARM_CACHE", false,
                hizVram, hizVram, HiZPyramid.mipLevels(), 0, HiZPyramid.liveCullRate(), 0.5);
    }

    private static void report(
            MethodHandle h,
            String id, String domainName, String priorityName,
            boolean worldScoped, long usedBytes, long reclaimableBytes,
            int entryCount, int coldEntryCount, double hitRate, double rebuildCostMsPerMb
    ) {
        try {
            boolean ignored = (boolean) h.invokeExact(
                    id, "tangyuan", domainName, priorityName,
                    worldScoped, usedBytes, reclaimableBytes,
                    entryCount, coldEntryCount, hitRate, rebuildCostMsPerMb
            );
        } catch (Throwable ignored) {
        }
    }
}
