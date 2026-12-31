package tangyuan.vanilla;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.color.item.ItemColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.block.model.ItemTransforms;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import tangyuan.EntityPipeline;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanEngine;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.RenderPass;
import tangyuan.gl.IrisBridge;
import tangyuan.mixin.RenderStateShardAccessor;
import tangyuan.mixin.RenderTypeAccessor;

/**
 * Shared-world GPU instanced pipeline for static SimpleBakedModel items and block models
 * (ItemEntity, ItemFrame, held items, shelves, FallingBlock, Minecart blocks, etc.).
 */
public final class BakedModelPipeline {
    private enum BakedRtRoute { REJECT, OPAQUE, ITEM_TRANSLUCENT_CULL }

    /**
     * Sentinel swapped into ItemRenderer.renderModelLists args[0] when Tangyuan handles the draw.
     * Deliberately does NOT extend SimpleBakedModel so lower-priority interceptors (e.g. Flerovium 100)
     * skip it cleanly while Tangyuan's HEAD inject (priority 50) cancels renderModelLists immediately.
     */
    public static final BakedModel CONSUMED_SENTINEL = new BakedModel() {
        @Override public List<BakedQuad> m_213637_(BlockState state, Direction dir, RandomSource rng) { return List.of(); }
        @Override public boolean m_7541_() { return false; }
        @Override public boolean m_7539_() { return false; }
        @Override public boolean m_7547_() { return false; }
        @Override public boolean m_7521_() { return false; }
        @Override public TextureAtlasSprite m_6160_() { return null; }
        @Override public ItemTransforms m_7442_() { return ItemTransforms.f_111786_; }
        @Override public ItemOverrides m_7343_() { return ItemOverrides.f_111734_; }
    };

    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile boolean latched;

    private static final EntityPipeline BAKED_OPAQUE_PIPELINE =
            new EntityPipeline("VanillaBakedOpaque", RenderPass.Order.OPAQUE, true, false);

    // Render-thread-only scope state
    private static boolean frameEnabled = true;
    private static boolean skipNextModelLists;
    private static boolean[] itemActiveStack = new boolean[16];
    private static int itemScopeDepth;
    private static final IdentityHashMap<RenderType, BakedRtRoute> RT_ROUTES = new IdentityHashMap<>(32);
    private static final Matrix4f scratchPose = new Matrix4f();

    // Live totals (survive sampling windows; cleared only on explicit reset)
    private static long liveEnterCalls;
    private static long liveSubmitted;
    private static long liveRejected;
    private static long liveGpuDraws;
    private static long liveCpuDraws;
    private static long liveInstances;
    private static long liveCommands;
    private static long liveErrors;

    // Window sampling totals (cleared on beginWindow)
    private static long windowSubmitted;
    private static long windowItemSubmitted;
    private static long windowBlockModelSubmitted;
    private static long windowRejected;
    private static long windowEnterCalls;
    private static long windowRejectNoConsumer;
    private static long windowRejectRenderType;
    private static long windowRejectModel;
    private static long windowRejectPipe;
    private static long windowGpuDraws;
    private static long windowCpuDraws;
    private static long windowInstances;
    private static long windowCommands;
    private static long windowSubmitNs;
    private static long windowErrors;
    private static long windowFastBindHits;
    private static long windowFullApplyCalls;

    public record Snapshot(
            boolean enabled,
            boolean latched,
            long submitted,
            long itemSubmitted,
            long blockModelSubmitted,
            long rejected,
            long enterCalls,
            long rejectNoConsumer,
            long rejectRenderType,
            long rejectModel,
            long rejectPipe,
            long gpuDraws,
            long cpuDraws,
            long instances,
            long commands,
            long submitNs,
            long errors,
            long fastBindHits,
            long fullApplyCalls
    ) {}

    private BakedModelPipeline() {
    }

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.bakedModelEnabled();
        }
        return enabled;
    }

    /** Explicit runtime toggle from /tangyuan item on|off. Returns true if safety latch was cleared. */
    public static boolean setRuntimeEnabled(boolean on) {
        overrideActive = true;
        boolean changed = enabled != on;
        boolean clearedLatch = false;
        if (changed && latched) {
            latched = false;
            clearedLatch = true;
        }
        enabled = on;
        try {
            Settings.BAKED_MODEL_ENABLED.set(on);
        } catch (Throwable ignored) {
        }
        if (RenderSystem.isOnRenderThread()) {
            frameEnabled = on && !latched && TangyuanEngine.isEngineEnabled();
            if (!on) {
                flushPending();
                itemScopeDepth = 0;
            }
        }
        ArmorStandSnapshotCache.invalidateAll();
        return clearedLatch;
    }

    public static void recordSnapshotReplaySubmitted(int items, int blocks) {
        int total = items + blocks;
        if (total <= 0) return;
        liveSubmitted += total;
        windowSubmitted += total;
        windowItemSubmitted += items;
        windowBlockModelSubmitted += blocks;
    }

    public static void resetCountersAndLatch() {
        latched = false;
        liveEnterCalls = 0L;
        liveSubmitted = 0L;
        liveRejected = 0L;
        liveGpuDraws = 0L;
        liveCpuDraws = 0L;
        liveInstances = 0L;
        liveCommands = 0L;
        liveErrors = 0L;
    }

    public static boolean isLatched() { return latched; }
    public static boolean isEnabled() { return enabled; }
    public static long liveEnterCalls() { return liveEnterCalls; }
    public static long liveSubmitted() { return liveSubmitted; }
    public static long liveRejected() { return liveRejected; }
    public static long liveGpuDraws() { return liveGpuDraws; }

    public static boolean isCapturing() {
        return itemScopeDepth > 0 && itemActiveStack[itemScopeDepth - 1];
    }

    public static boolean isFrameEnabled() {
        return frameEnabled;
    }

    public static void beginWorldFrame() {
        frameEnabled = enabled && !latched && TangyuanEngine.isEngineEnabled()
                && (!TangyuanWorldContext.isShaderPackActive() || TangyuanWorldContext.isShaderInstancingActive());
        skipNextModelLists = false;
        itemScopeDepth = 0;
    }

    public static void endWorldRender() {
        skipNextModelLists = false;
        itemScopeDepth = 0;
    }

    public static boolean interceptRenderModelLists(
            BakedModel model,
            ItemStack stack,
            int light,
            int overlay,
            PoseStack poseStack,
            VertexConsumer consumer,
            ItemColors itemColors
    ) {
        if (tryRenderItemModel(model, stack, light, overlay, poseStack, consumer, itemColors)) {
            skipNextModelLists = false;
            return true;
        }
        skipNextModelLists = true;
        return false;
    }

    public static boolean consumeSkipNextModelLists() {
        if (!skipNextModelLists) return false;
        skipNextModelLists = false;
        return true;
    }

    public static void beginWindow() {
        windowSubmitted = 0L;
        windowItemSubmitted = 0L;
        windowBlockModelSubmitted = 0L;
        windowRejected = 0L;
        windowEnterCalls = 0L;
        windowRejectNoConsumer = 0L;
        windowRejectRenderType = 0L;
        windowRejectModel = 0L;
        windowRejectPipe = 0L;
        windowGpuDraws = 0L;
        windowCpuDraws = 0L;
        windowInstances = 0L;
        windowCommands = 0L;
        windowSubmitNs = 0L;
        windowErrors = 0L;
        windowFastBindHits = 0L;
        windowFullApplyCalls = 0L;
    }

    public static Snapshot snapshot() {
        return new Snapshot(
                enabled,
                latched,
                windowSubmitted,
                windowItemSubmitted,
                windowBlockModelSubmitted,
                windowRejected,
                windowEnterCalls,
                windowRejectNoConsumer,
                windowRejectRenderType,
                windowRejectModel,
                windowRejectPipe,
                windowGpuDraws,
                windowCpuDraws,
                windowInstances,
                windowCommands,
                windowSubmitNs,
                windowErrors,
                windowFastBindHits,
                windowFullApplyCalls
        );
    }

    public static void enterItemRender(ItemDisplayContext ctx) {
        if (!RenderSystem.isOnRenderThread()) return;
        if (itemScopeDepth == itemActiveStack.length) {
            itemActiveStack = Arrays.copyOf(itemActiveStack, itemActiveStack.length << 1);
        }
        boolean active = frameEnabled
                && TangyuanWorldContext.isWorldActive()
                && ctx != null
                && ctx != ItemDisplayContext.GUI
                && ctx != ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                && ctx != ItemDisplayContext.FIRST_PERSON_RIGHT_HAND;
        itemActiveStack[itemScopeDepth++] = active;
    }

    public static void exitItemRender() {
        if (!RenderSystem.isOnRenderThread()) return;
        skipNextModelLists = false;
        if (itemScopeDepth <= 0) return;
        itemScopeDepth--;
    }

    public static void flushPending() {
        RenderPass.Stats s = BAKED_OPAQUE_PIPELINE.finishAndReturn();
        if (s == null) return;
        liveGpuDraws += s.gpuDraws;
        liveCpuDraws += s.cpuDraws;
        liveInstances += s.instances;
        liveCommands += s.commands;
        liveErrors += s.errors;
        windowGpuDraws += s.gpuDraws;
        windowCpuDraws += s.cpuDraws;
        windowInstances += s.instances;
        windowCommands += s.commands;
        windowSubmitNs += s.submitNs;
        windowErrors += s.errors;
        windowFastBindHits += s.fastBindHits;
        windowFullApplyCalls += s.fullApplyCalls;
    }

    public static void onReset() {
        syncFromConfigIfNotOverridden();
        ArmorStandSnapshotCache.invalidateAll();
        if (!RenderSystem.isOnRenderThread()) return;
        BakedModelMesher.clear();
        RT_ROUTES.clear();
        skipNextModelLists = false;
        itemScopeDepth = 0;
    }

    private static BakedRtRoute classifyRenderType(RenderType rt) {
        // Key by unwrapped RenderType so ephemeral Oculus OuterWrappedRenderType wrappers never leak.
        RenderType inner = IrisBridge.unwrapRenderType(rt);
        if (inner == null) return BakedRtRoute.REJECT;
        BakedRtRoute cached = RT_ROUTES.get(inner);
        if (cached != null) return cached;
        BakedRtRoute route = computeRoute(inner);
        if (RT_ROUTES.size() >= 2048) RT_ROUTES.clear();
        RT_ROUTES.put(inner, route);
        return route;
    }

    private static BakedRtRoute computeRoute(RenderType inner) {
        if (inner.m_110508_() != DefaultVertexFormat.f_85812_
                || inner.m_173186_() != VertexFormat.Mode.QUADS) {
            return BakedRtRoute.REJECT;
        }
        String name = ((RenderStateShardAccessor) (Object) inner).tangyuan$name();
        if (name == null) return BakedRtRoute.REJECT;
        if ("item_entity_translucent_cull".equals(name) || "entity_translucent_cull".equals(name)) {
            return BakedRtRoute.ITEM_TRANSLUCENT_CULL;
        }
        if (((RenderTypeAccessor) (Object) inner).tangyuan$sortOnUpload()) {
            return BakedRtRoute.REJECT;
        }
        return switch (name) {
            case "entity_solid",
                 "entity_cutout",
                 "entity_cutout_no_cull" -> BakedRtRoute.OPAQUE;
            default -> BakedRtRoute.REJECT;
        };
    }

    public static boolean tryRenderItemModel(
            BakedModel model,
            ItemStack stack,
            int light,
            int overlay,
            PoseStack poseStack,
            VertexConsumer consumer,
            ItemColors itemColors
    ) {
        if (!frameEnabled || itemScopeDepth <= 0 || !itemActiveStack[itemScopeDepth - 1]) {
            if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.abortRecord();
            return false;
        }
        if (!TangyuanWorldContext.isWorldActive() || model == null || stack == null || poseStack == null || consumer == null) {
            if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.abortRecord();
            return false;
        }
        if (!RenderSystem.isOnRenderThread()) return false;
        liveEnterCalls++;
        windowEnterCalls++;
        try {
            RenderType rt = TangyuanWorldContext.resolveRenderType(consumer);
            if (rt == null) {
                rejectNoConsumer();
                return false;
            }
            BakedRtRoute route = classifyRenderType(rt);
            if (route == BakedRtRoute.REJECT) {
                rejectRenderType();
                return false;
            }
            if (route == BakedRtRoute.ITEM_TRANSLUCENT_CULL && (stack.m_41720_() instanceof BlockItem)) {
                rejectRenderType();
                return false;
            }
            BakedModelMesher.TintGroup[] groups = BakedModelMesher.getOrBuildGroups(model);
            if (groups == null) {
                rejectModel();
                return false;
            }
            ArmorStandSnapshotCache.markConsumerCaptured(consumer);
            if (groups.length == 0) return true;

            TangyuanWorldContext.computeModelViewPose(poseStack.m_85850_(), scratchPose);

            Matrix4f proj = TangyuanWorldContext.projectionMatrix();
            long frameId = TangyuanWorldContext.frameId();
            if (groups.length > 1 && (!BAKED_OPAQUE_PIPELINE.available() || !BAKED_OPAQUE_PIPELINE.canSubmitProjection(proj))) {
                rejectPipe();
                return false;
            }
            for (int i = 0; i < groups.length; i++) {
                BakedModelMesher.TintGroup g = groups[i];
                float cr = 1.0f, cg = 1.0f, cb = 1.0f;
                if (g.tintIndex >= 0 && itemColors != null) {
                    int color = itemColors.m_92676_(stack, g.tintIndex);
                    if (color != -1) {
                        cr = ((color >> 16) & 0xFF) / 255.0f;
                        cg = ((color >> 8) & 0xFF) / 255.0f;
                        cb = (color & 0xFF) / 255.0f;
                    }
                }
                if (!BAKED_OPAQUE_PIPELINE.submitPrebuiltFast(rt, g.mesh, proj, scratchPose, cr, cg, cb, 1.0f, light, overlay, frameId)) {
                    ArmorStandSnapshotCache.abortRecord();
                    if (i == 0) {
                        rejectPipe();
                        return false;
                    }
                    return true;
                }
                ArmorStandSnapshotCache.recordBakedPart(BAKED_OPAQUE_PIPELINE, rt, g.mesh, scratchPose, cr, cg, cb, 1.0f, overlay, true);
                liveSubmitted++;
                windowSubmitted++;
                windowItemSubmitted++;
            }
            return true;
        } catch (Throwable t) {
            ArmorStandSnapshotCache.abortRecord();
            latched = true;
            frameEnabled = false;
            liveErrors++;
            windowErrors++;
            Tangyuan.LOG.error("[BakedModelPipeline] Unexpected error in tryRenderItemModel; latching OFF", t);
            return false;
        }
    }

    public static boolean tryRenderBlockModel(
            PoseStack.Pose pose,
            VertexConsumer consumer,
            BakedModel model,
            float r,
            float g,
            float b,
            int light,
            int overlay
    ) {
        if (!frameEnabled || !TangyuanWorldContext.isWorldActive()) {
            if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.abortRecord();
            return false;
        }
        if (pose == null || consumer == null || model == null || !RenderSystem.isOnRenderThread()) {
            if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.abortRecord();
            return false;
        }
        RenderType rt = TangyuanWorldContext.resolveRenderType(consumer);
        if (rt == null) {
            if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.abortRecord();
            return false;
        }
        BakedRtRoute route = classifyRenderType(rt);
        if (route != BakedRtRoute.OPAQUE) {
            if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.abortRecord();
            return false;
        }
        liveEnterCalls++;
        windowEnterCalls++;
        try {
            BakedModelMesher.TintGroup[] groups = BakedModelMesher.getOrBuildGroups(model);
            if (groups == null) {
                rejectModel();
                return false;
            }
            ArmorStandSnapshotCache.markConsumerCaptured(consumer);
            if (groups.length == 0) return true;

            TangyuanWorldContext.computeModelViewPose(pose, scratchPose);

            Matrix4f proj = TangyuanWorldContext.projectionMatrix();
            long frameId = TangyuanWorldContext.frameId();
            if (groups.length > 1 && (!BAKED_OPAQUE_PIPELINE.available() || !BAKED_OPAQUE_PIPELINE.canSubmitProjection(proj))) {
                rejectPipe();
                return false;
            }
            float crClamped = Math.max(0.0f, Math.min(1.0f, r));
            float cgClamped = Math.max(0.0f, Math.min(1.0f, g));
            float cbClamped = Math.max(0.0f, Math.min(1.0f, b));
            for (int i = 0; i < groups.length; i++) {
                BakedModelMesher.TintGroup gr = groups[i];
                float cr = (gr.tintIndex >= 0) ? crClamped : 1.0f;
                float cg = (gr.tintIndex >= 0) ? cgClamped : 1.0f;
                float cb = (gr.tintIndex >= 0) ? cbClamped : 1.0f;
                if (!BAKED_OPAQUE_PIPELINE.submitPrebuiltFast(rt, gr.mesh, proj, scratchPose, cr, cg, cb, 1.0f, light, overlay, frameId)) {
                    ArmorStandSnapshotCache.abortRecord();
                    if (i == 0) {
                        rejectPipe();
                        return false;
                    }
                    return true;
                }
                ArmorStandSnapshotCache.recordBakedPart(BAKED_OPAQUE_PIPELINE, rt, gr.mesh, scratchPose, cr, cg, cb, 1.0f, overlay, false);
                liveSubmitted++;
                windowSubmitted++;
                windowBlockModelSubmitted++;
            }
            return true;
        } catch (Throwable t) {
            ArmorStandSnapshotCache.abortRecord();
            latched = true;
            frameEnabled = false;
            liveErrors++;
            windowErrors++;
            Tangyuan.LOG.error("[BakedModelPipeline] Unexpected error in tryRenderBlockModel; latching OFF", t);
            return false;
        }
    }

    private static void rejectNoConsumer() {
        ArmorStandSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectNoConsumer++;
    }

    private static void rejectRenderType() {
        ArmorStandSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectRenderType++;
    }

    private static void rejectModel() {
        ArmorStandSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectModel++;
    }

    private static void rejectPipe() {
        ArmorStandSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectPipe++;
    }
}
