package tangyuan.profile;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Render-thread hotspot profiler for BlockEntities (BER) and Entities.
 * Active only during a Mooncake sampling window when at least one rendering adapter is enabled.
 * Only slow calls retain details. Entity and BER children share one timing stack.
 */
public final class RenderProfiler {
    private static volatile boolean sampling;

    private static final IdentityHashMap<Object, TimingStack.Entry> BER_ENTRIES = new IdentityHashMap<>(64);
    private static final IdentityHashMap<Object, TimingStack.Entry> ENTITY_ENTRIES = new IdentityHashMap<>(64);
    private static final IdentityHashMap<Object, String> BER_RENDERERS = new IdentityHashMap<>(64);

    private static final TimingStack STACK = new TimingStack(16);

    private static final Comparator<TimingStack.Entry> BY_TOTAL_DESC = (a, b) -> {
        int c = Long.compare(b.totalNs, a.totalNs);
        if (c != 0) return c;
        return Long.compare(b.dispatchCalls, a.dispatchCalls);
    };

    public record Snapshot(List<TimingStack.Entry> ber, List<TimingStack.Entry> entities, SlowCalls.Report slow) {}

    private RenderProfiler() {
    }

    public static boolean isSampling() {
        return sampling;
    }

    public static void beginWindow() {
        BER_ENTRIES.clear();
        ENTITY_ENTRIES.clear();
        BER_RENDERERS.clear();
        SlowCalls.reset();
        STACK.clear();
        sampling = false;
    }

    public static void onFrameOpen(int index) {
        SlowCalls.frame = index;
        STACK.clear();
        SlowCalls.clearStack();
        sampling = true;
    }

    public static void onFrameSeal() {
        sampling = false;
        STACK.clear();
        SlowCalls.clearStack();
    }

    public static void endWindow() {
        onFrameSeal();
    }

    private static TimingStack.Entry getOrCreateBer(BlockEntityType<?> type, Object renderer) {
        TimingStack.Entry e = BER_ENTRIES.get(type);
        if (e != null) {
            if (renderer != null && !BER_RENDERERS.containsKey(type)) {
                BER_RENDERERS.put(type, renderer.getClass().getName());
            }
            return e;
        }
        ResourceLocation key = BuiltInRegistries.f_257049_.m_7981_(type);
        String id = key != null ? key.toString() : "unknown_be";
        String rc = renderer != null ? renderer.getClass().getName() : "";
        if (renderer != null) BER_RENDERERS.put(type, rc);
        e = new TimingStack.Entry(id, rc);
        BER_ENTRIES.put(type, e);
        return e;
    }

    private static TimingStack.Entry getOrCreateEntity(EntityType<?> type, EntityRenderDispatcher dispatcher, Entity sample) {
        TimingStack.Entry e = ENTITY_ENTRIES.get(type);
        if (e != null) return e;
        ResourceLocation key = BuiltInRegistries.f_256780_.m_7981_(type);
        String id = key != null ? key.toString() : "unknown_entity";
        String rc = "";
        if (dispatcher != null && sample != null) {
            try {
                Object r = dispatcher.m_114382_(sample);
                if (r != null) rc = r.getClass().getName();
            } catch (Throwable ignored) {
            }
        }
        e = new TimingStack.Entry(id, rc);
        ENTITY_ENTRIES.put(type, e);
        return e;
    }

    /** Called at HEAD of BlockEntityRenderDispatcher.m_112267_. NO System.nanoTime() here! */
    public static void onBlockEntityDispatch(BlockEntity be) {
        if (!sampling || be == null || !RenderSystem.isOnRenderThread()) return;
        BlockEntityType<?> type = be.m_58903_();
        if (type == null) return;
        getOrCreateBer(type, null).dispatchCalls++;
    }

    /** Called at HEAD of BlockEntityRenderDispatcher.m_112284_ (setupAndRender). */
    public static void enterBlockEntityRender(Object renderer, BlockEntity be) {
        if (!sampling || be == null || !RenderSystem.isOnRenderThread()) return;
        BlockEntityType<?> type = be.m_58903_();
        if (type == null) return;
        enter(getOrCreateBer(type, renderer), be, renderer);
    }

    /** Called at RETURN of BlockEntityRenderDispatcher.m_112284_. */
    public static void exitBlockEntityRender() {
        if (!sampling || !RenderSystem.isOnRenderThread()) return;
        exit();
    }

    /** Called at HEAD of EntityRenderDispatcher.m_114384_ (render). */
    public static void enterEntityRender(EntityRenderDispatcher dispatcher, Entity entity) {
        if (!sampling || entity == null || !RenderSystem.isOnRenderThread()) return;
        EntityType<?> type = entity.m_6095_();
        if (type == null) return;
        enter(getOrCreateEntity(type, dispatcher, entity), entity, null);
    }

    /** Called at RETURN of EntityRenderDispatcher.m_114384_. */
    public static void exitEntityRender() {
        if (!sampling || !RenderSystem.isOnRenderThread()) return;
        exit();
    }

    private static void enter(TimingStack.Entry entry, Object target, Object renderer) {
        SlowCalls.push(entry, target, renderer);
        STACK.push(entry, System.nanoTime());
    }

    private static void exit() {
        if (STACK.depth() == 0) return;
        long elapsed = STACK.pop(System.nanoTime());
        SlowCalls.pop(elapsed, STACK.lastSelfNs());
    }

    public static Snapshot snapshot() {
        List<TimingStack.Entry> ber = new ArrayList<>(BER_ENTRIES.size());
        for (var me : BER_ENTRIES.entrySet()) {
            TimingStack.Entry src = me.getValue();
            String rc = BER_RENDERERS.getOrDefault(me.getKey(), src.rendererClass);
            TimingStack.Entry copy = new TimingStack.Entry(src.id, rc);
            copy.dispatchCalls = src.dispatchCalls;
            copy.actualDraws = src.actualDraws;
            copy.totalNs = src.totalNs;
            copy.selfNs = src.selfNs;
            copy.maxNs = src.maxNs;
            ber.add(copy);
        }
        ber.sort(BY_TOTAL_DESC);

        List<TimingStack.Entry> entities = new ArrayList<>(ENTITY_ENTRIES.size());
        for (TimingStack.Entry src : ENTITY_ENTRIES.values()) {
            entities.add(src.snapshot());
        }
        entities.sort(BY_TOTAL_DESC);
        return new Snapshot(ber, entities, SlowCalls.snapshot());
    }
}
