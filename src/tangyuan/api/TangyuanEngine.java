package tangyuan.api;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.world.level.block.entity.BlockEntity;
import tangyuan.Settings;
import tangyuan.Telemetry;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.gl.StreamingBackend;
import tangyuan.vanilla.VanillaModelPipeline;

/**
 * Public entry point and adapter registry for Tangyuan 0.7.0+.
 */
public final class TangyuanEngine {
    public static final String API_VERSION = "1.3";

    private static final CopyOnWriteArrayList<TangyuanAdapter> ADAPTERS = new CopyOnWriteArrayList<>();
    private static final Object HOOK_LOCK = new Object();
    private static volatile BlockEntitySkipFilter[] BE_SKIP_FILTERS = new BlockEntitySkipFilter[0];
    private static volatile boolean anyNeedsBufferTracking;

    private TangyuanEngine() {
    }

    public static boolean isEngineEnabled() {
        return Settings.enabled() && GlCapabilitiesGuard.isSupported();
    }

    public static boolean isGpuSupported() {
        return GlCapabilitiesGuard.isSupported();
    }

    public static String unsupportedReason() {
        return GlCapabilitiesGuard.unsupportedReason();
    }

    public static TangyuanQueue createQueue(String name, DrawOrder order, boolean transformNormals, boolean frustumCull) {
        return new TangyuanQueue(Objects.requireNonNull(name), Objects.requireNonNull(order), transformNormals, frustumCull);
    }

    public static void registerAdapter(TangyuanAdapter adapter) {
        Objects.requireNonNull(adapter);
        String id = Objects.requireNonNull(adapter.id());
        ADAPTERS.removeIf(a -> a.id().equals(id));
        ADAPTERS.add(adapter);
        recomputeBufferTracking();
        adapter.onConfigSync();
    }

    public static boolean unregisterAdapter(String id) {
        if (id == null) return false;
        boolean removed = ADAPTERS.removeIf(a -> a.id().equals(id));
        if (removed) recomputeBufferTracking();
        return removed;
    }

    private static void recomputeBufferTracking() {
        boolean any = false;
        for (TangyuanAdapter a : ADAPTERS) {
            if (a.needsWorldBufferTracking()) {
                any = true;
                break;
            }
        }
        anyNeedsBufferTracking = any;
    }

    public static List<TangyuanAdapter> adapters() {
        return Collections.unmodifiableList(ADAPTERS);
    }

    public static TangyuanAdapter findAdapter(String id) {
        if (id == null) return null;
        for (TangyuanAdapter a : ADAPTERS) {
            if (a.id().equals(id)) return a;
        }
        return null;
    }

    public static void registerShaderPrefix(String prefix) {
        StreamingBackend.registerShaderPrefix(prefix);
    }

    public static void registerExcludedEntityNamespace(String namespace) {
        VanillaModelPipeline.registerExcludedEntityNamespace(namespace);
    }

    public static void recordError() {
        Telemetry.add("ty_errors", 1);
    }

    public static boolean anyAdapterNeedsBufferTracking() {
        return anyNeedsBufferTracking;
    }

    public static void registerBlockEntitySkipFilter(BlockEntitySkipFilter filter) {
        Objects.requireNonNull(filter);
        synchronized (HOOK_LOCK) {
            BlockEntitySkipFilter[] cur = BE_SKIP_FILTERS;
            for (BlockEntitySkipFilter f : cur) {
                if (f == filter) return;
            }
            BlockEntitySkipFilter[] next = Arrays.copyOf(cur, cur.length + 1);
            next[cur.length] = filter;
            BE_SKIP_FILTERS = next;
        }
    }

    public static boolean unregisterBlockEntitySkipFilter(BlockEntitySkipFilter filter) {
        if (filter == null) return false;
        synchronized (HOOK_LOCK) {
            BlockEntitySkipFilter[] cur = BE_SKIP_FILTERS;
            int idx = -1;
            for (int i = 0; i < cur.length; i++) {
                if (cur[i] == filter) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) return false;
            if (cur.length == 1) {
                BE_SKIP_FILTERS = new BlockEntitySkipFilter[0];
                return true;
            }
            BlockEntitySkipFilter[] next = new BlockEntitySkipFilter[cur.length - 1];
            System.arraycopy(cur, 0, next, 0, idx);
            System.arraycopy(cur, idx + 1, next, idx, cur.length - idx - 1);
            BE_SKIP_FILTERS = next;
            return true;
        }
    }

    public static boolean shouldSkipBlockEntity(BlockEntity be) {
        BlockEntitySkipFilter[] filters = BE_SKIP_FILTERS;
        if (filters.length == 0) {
            return false;
        }
        boolean isShadow = TangyuanWorldContext.isShadowPass();
        for (int i = 0; i < filters.length; i++) {
            try {
                if (filters[i].shouldSkip(be, isShadow)) {
                    return true;
                }
            } catch (Throwable t) {
                recordError();
            }
        }
        return false;
    }

    public static boolean anyAdapterEnabled() {
        for (TangyuanAdapter a : ADAPTERS) {
            if (a.isEnabled()) return true;
        }
        return false;
    }

    public static void dispatchConfigSync() {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onConfigSync();
        }
    }

    public static void dispatchWorldFrameBegin(long frameId) {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onWorldFrameBegin(frameId);
        }
    }

    public static void dispatchShadowPassBegin(long frameId) {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onShadowPassBegin(frameId);
        }
    }

    public static void dispatchFlushStage(FlushStage stage) {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onFlushStage(stage);
        }
    }

    public static void dispatchWorldFrameEnd() {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onWorldFrameEnd();
        }
        tangyuan.FangtangBridge.maybeReportOnFrameEnd();
    }

    public static void dispatchResourceReset() {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onResourceReset();
        }
    }

    public static void dispatchBeginWindow() {
        for (TangyuanAdapter a : ADAPTERS) {
            a.onBeginWindow();
        }
    }

    public static List<AdapterStats> snapshotAdapters() {
        if (ADAPTERS.isEmpty()) return List.of();
        List<AdapterStats> out = new ArrayList<>(ADAPTERS.size());
        for (TangyuanAdapter a : ADAPTERS) {
            AdapterStats s = a.snapshot();
            if (s != null) out.add(s);
        }
        return out;
    }
}
