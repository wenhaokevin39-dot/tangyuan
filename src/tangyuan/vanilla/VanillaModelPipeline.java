package tangyuan.vanilla;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.joml.Matrix4f;
import tangyuan.EntityPipeline;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanEngine;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.Mesh;
import tangyuan.core.RenderPass;
import tangyuan.gl.IrisBridge;
import tangyuan.mixin.ModelPartAccessor;
import tangyuan.mixin.RenderStateShardAccessor;
import tangyuan.mixin.RenderTypeAccessor;
import tangyuan.mixin.SpriteCoordinateExpanderAccessor;

/**
 * General vanilla ModelPart GPU adapter supporting:
 * - OFF: disabled
 * - PILOT: ArmorStand and BannerBlockEntity
 * - ALL: all minecraft: entities and block entities (excluding player, horse, warden)
 *
 * Uses pass-indexed OPAQUE layer pipelines (Layer 0..3) + MATERIAL overflow + EFFECT
 * pipeline (glint, eyes, decal) to preserve exact layer ordering while achieving
 * maximum cross-entity hardware instancing.
 */
public final class VanillaModelPipeline {
    public static final int TARGET_NONE = 0;
    public static final int TARGET_ARMOR_STAND = 1;
    public static final int TARGET_BANNER = 2;
    public static final int TARGET_VANILLA_ENTITY = 3;
    public static final int TARGET_VANILLA_BE = 4;
    public static final int TARGET_MOD_ENTITY = 5;
    public static final int TARGET_MOD_BE = 6;

    private static final int LAYER_COUNT = 4;

    private enum RtRoute { REJECT, OPAQUE, ARMOR_OPAQUE, LAYERED, GLINT, EFFECT }

    private static volatile Settings.VanillaMode mode = Settings.VanillaMode.ALL;
    private static volatile boolean overrideActive;
    private static volatile boolean latched;

    private static final EntityPipeline[] LAYER_PIPELINES = {
            new EntityPipeline("VanillaLayer0", RenderPass.Order.OPAQUE, true, false),
            new EntityPipeline("VanillaLayer1", RenderPass.Order.OPAQUE, true, false),
            new EntityPipeline("VanillaLayer2", RenderPass.Order.OPAQUE, true, false),
            new EntityPipeline("VanillaLayer3", RenderPass.Order.OPAQUE, true, false)
    };
    private static final EntityPipeline OVERFLOW_MATERIAL_PIPELINE =
            new EntityPipeline("VanillaOverflow", RenderPass.Order.MATERIAL, true, false);
    private static final EntityPipeline EFFECT_PIPELINE =
            new EntityPipeline("VanillaEffect", RenderPass.Order.OPAQUE, true, false);

    // Render-thread-only scope state
    private static boolean frameEnabled;
    private static boolean frameResident;
    private static volatile String[] extraExcludedNamespaces = new String[0];

    private static int[] targetStack = new int[16];
    private static int targetDepth;
    private static final SeenPartStack SEEN_PARTS = new SeenPartStack();

    private static final IdentityHashMap<EntityType<?>, Integer> ENTITY_TARGET_CACHE = new IdentityHashMap<>(128);
    private static final IdentityHashMap<BlockEntityType<?>, Integer> BE_TARGET_CACHE = new IdentityHashMap<>(64);
    private static VertexConsumer lastConsumer;
    private static RenderType lastRt;
    private static RtRoute lastRoute;
    private static final IdentityHashMap<RenderType, RtRoute> RT_ROUTES = new IdentityHashMap<>(64);

    private static Matrix4f[] LOCAL_POSE = new Matrix4f[16];
    static {
        for (int i = 0; i < LOCAL_POSE.length; i++) LOCAL_POSE[i] = new Matrix4f();
    }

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
    private static long windowArmorStandSubmitted;
    private static long windowBannerSubmitted;
    private static long windowOtherEntitySubmitted;
    private static long windowOtherBeSubmitted;
    private static long windowModEntitySubmitted;
    private static long windowModBeSubmitted;
    private static long windowRejected;
    private static long windowEnterCalls;
    private static long windowGetBufferCalls;
    private static long windowRejectNoConsumer;
    private static long windowRejectRenderType;
    private static long windowRejectPipe;
    private static long windowRejectMesh;
    private static long windowGpuDraws;
    private static long windowCpuDraws;
    private static long windowInstances;
    private static long windowCommands;
    private static long windowSubmitNs;
    private static long windowErrors;
    private static long windowFastBindHits;
    private static long windowFullApplyCalls;

    public record Snapshot(
            String mode,
            boolean latched,
            long submitted,
            long armorStandSubmitted,
            long bannerSubmitted,
            long otherEntitySubmitted,
            long otherBeSubmitted,
            long modEntitySubmitted,
            long modBeSubmitted,
            long rejected,
            long enterCalls,
            long getBufferCalls,
            long rejectNoConsumer,
            long rejectRenderType,
            long rejectPipe,
            long rejectMesh,
            long gpuDraws,
            long cpuDraws,
            long instances,
            long commands,
            long submitNs,
            long errors,
            long fastBindHits,
            long fullApplyCalls
    ) {}

    private VanillaModelPipeline() {
    }

    public static Settings.VanillaMode syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            mode = Settings.vanillaMode();
        }
        return mode;
    }

    /** Explicit runtime switch from /tangyuan entity off|pilot|all. Returns true if safety latch was cleared. */
    public static boolean setRuntimeMode(Settings.VanillaMode next) {
        if (next == null) next = Settings.VanillaMode.OFF;
        overrideActive = true;
        boolean changed = mode != next;
        boolean clearedLatch = false;
        if (changed && latched) {
            latched = false;
            clearedLatch = true;
        }
        mode = next;
        try {
            Settings.VANILLA_MODE.set(next);
        } catch (Throwable ignored) {
        }
        if (next == Settings.VanillaMode.OFF && RenderSystem.isOnRenderThread()) {
            flushPending();
            clearConsumerCache();
            SEEN_PARTS.clear();
        }
        ArmorStandSnapshotCache.invalidateAll();
        BannerSnapshotCache.invalidateAll();
        return clearedLatch;
    }

    public static synchronized void registerExcludedEntityNamespace(String namespace) {
        if (namespace == null || namespace.isEmpty()) return;
        String[] cur = extraExcludedNamespaces;
        for (String ns : cur) {
            if (ns.equals(namespace)) return;
        }
        String[] next = Arrays.copyOf(cur, cur.length + 1);
        next[cur.length] = namespace;
        extraExcludedNamespaces = next;
        // Invalidate cached classifications if registered after world start
        if (RenderSystem.isOnRenderThread()) {
            ENTITY_TARGET_CACHE.clear();
            BE_TARGET_CACHE.clear();
        }
    }

    public static void onConsumerCacheCleared() {
        lastConsumer = null;
        lastRt = null;
        lastRoute = null;
    }

    private static void clearConsumerCache() {
        lastConsumer = null;
        lastRt = null;
        lastRoute = null;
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
    public static boolean isSnapshotCacheReady() { return mode != Settings.VanillaMode.OFF && !latched && frameEnabled; }
    public static long liveEnterCalls() { return liveEnterCalls; }
    public static long liveSubmitted() { return liveSubmitted; }
    public static long liveRejected() { return liveRejected; }
    public static long liveGpuDraws() { return liveGpuDraws; }

    public static void beginWindow() {
        windowSubmitted = 0L;
        windowArmorStandSubmitted = 0L;
        windowBannerSubmitted = 0L;
        windowOtherEntitySubmitted = 0L;
        windowOtherBeSubmitted = 0L;
        windowModEntitySubmitted = 0L;
        windowModBeSubmitted = 0L;
        windowRejected = 0L;
        windowEnterCalls = 0L;
        windowGetBufferCalls = 0L;
        windowRejectNoConsumer = 0L;
        windowRejectRenderType = 0L;
        windowRejectPipe = 0L;
        windowRejectMesh = 0L;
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
                mode.name(),
                latched,
                windowSubmitted,
                windowArmorStandSubmitted,
                windowBannerSubmitted,
                windowOtherEntitySubmitted,
                windowOtherBeSubmitted,
                windowModEntitySubmitted,
                windowModBeSubmitted,
                windowRejected,
                windowEnterCalls,
                windowGetBufferCalls,
                windowRejectNoConsumer,
                windowRejectRenderType,
                windowRejectPipe,
                windowRejectMesh,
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

    private static boolean isExcludedModNamespace(String id) {
        int colon = id.indexOf(':');
        if (colon <= 0) return true;
        String ns = id.substring(0, colon);
        String[] extra = extraExcludedNamespaces;
        for (int i = 0; i < extra.length; i++) {
            if (ns.equals(extra[i])) return true;
        }
        return switch (ns) {
            case "create",
                 "copycats",
                 "tacz",
                 "yes_steve_model",
                 "ysm",
                 "geckolib",
                 "azurelib" -> true;
            default -> false;
        };
    }

    private static int classifyEntity(Entity entity) {
        if (entity == null) return TARGET_NONE;
        if (entity instanceof ArmorStand) return TARGET_ARMOR_STAND;
        EntityType<?> type = entity.m_6095_();
        if (type == null) return TARGET_NONE;
        Integer cached = ENTITY_TARGET_CACHE.get(type);
        if (cached != null) return cached;
        int result = TARGET_NONE;
        ResourceLocation key = BuiltInRegistries.f_256780_.m_7981_(type);
        if (key != null) {
            String id = key.toString();
            if ("minecraft:armor_stand".equals(id)) {
                result = TARGET_ARMOR_STAND;
            } else if ("minecraft:player".equals(id)
                    || "minecraft:horse".equals(id)
                    || "minecraft:warden".equals(id)) {
                result = TARGET_NONE;
            } else if (id.startsWith("minecraft:")) {
                result = TARGET_VANILLA_ENTITY;
            } else if (!isExcludedModNamespace(id)) {
                result = TARGET_MOD_ENTITY;
            }
        }
        ENTITY_TARGET_CACHE.put(type, result);
        return result;
    }

    private static int classifyBlockEntity(BlockEntity be) {
        if (be == null) return TARGET_NONE;
        if (be instanceof BannerBlockEntity) return TARGET_BANNER;
        BlockEntityType<?> type = be.m_58903_();
        if (type == null) return TARGET_NONE;
        Integer cached = BE_TARGET_CACHE.get(type);
        if (cached != null) return cached;
        int result = TARGET_NONE;
        ResourceLocation key = BuiltInRegistries.f_257049_.m_7981_(type);
        if (key != null) {
            String id = key.toString();
            if ("minecraft:banner".equals(id)) {
                result = TARGET_BANNER;
            } else if (id.startsWith("minecraft:")) {
                result = TARGET_VANILLA_BE;
            } else if (!isExcludedModNamespace(id)) {
                result = TARGET_MOD_BE;
            }
        }
        BE_TARGET_CACHE.put(type, result);
        return result;
    }

    private static RtRoute classifyRenderType(RenderType rt) {
        // Key by unwrapped RenderType so Oculus per-call OuterWrappedRenderType wrappers
        // never leak unbounded entries in RT_ROUTES (prevents heap OOM on long shader sessions).
        RenderType inner = IrisBridge.unwrapRenderType(rt);
        if (inner == null) return RtRoute.REJECT;
        RtRoute cached = RT_ROUTES.get(inner);
        if (cached != null) return cached;
        RtRoute route = computeRoute(inner);
        if (RT_ROUTES.size() >= 2048) RT_ROUTES.clear();
        RT_ROUTES.put(inner, route);
        return route;
    }

    private static RtRoute computeRoute(RenderType inner) {
        if (inner.m_173186_() != VertexFormat.Mode.QUADS) {
            return RtRoute.REJECT;
        }
        String name = ((RenderStateShardAccessor) (Object) inner).tangyuan$name();
        if (name == null) return RtRoute.REJECT;
        VertexFormat fmt = inner.m_110508_();
        // RenderType.eyes uses additive blending (commutative) with no depth write; although MC marks
        // sortOnUpload=true, executing in EFFECT_PIPELINE after all opaque geometry guarantees
        // bit-identical gl_Position.z and prevents depth clipping on spiders/endermen/phantoms.
        if ("eyes".equals(name) && fmt == DefaultVertexFormat.f_85812_) {
            return RtRoute.EFFECT;
        }
        // RenderType.entityNoOutline (banner & shield pattern layers) also sets sortOnUpload=true with
        // COLOR_WRITE (no depth write) + GL_LEQUAL. Routing it through Tangyuan keeps gl_Position.z
        // bit-identical with the underlying entity_solid base, while SeenPartStack + Layer 0..3 / Overflow
        // preserves exact pattern stacking order.
        if ("entity_no_outline".equals(name) && fmt == DefaultVertexFormat.f_85812_) {
            return RtRoute.OPAQUE;
        }
        if (((RenderTypeAccessor) (Object) inner).tangyuan$sortOnUpload()) {
            return RtRoute.REJECT;
        }
        if (fmt == DefaultVertexFormat.f_85817_) {
            return switch (name) {
                case "armor_entity_glint",
                     "armor_glint",
                     "entity_glint",
                     "entity_glint_direct" -> RtRoute.GLINT;
                default -> RtRoute.REJECT;
            };
        }
        if (fmt != DefaultVertexFormat.f_85812_) {
            return RtRoute.REJECT;
        }
        return switch (name) {
            case "entity_decal" -> RtRoute.EFFECT;
            case "entity_cutout_no_cull",
                 "entity_cutout",
                 "entity_solid",
                 "entity_smooth_cutout",
                 "entity_cutout_no_cull_z_offset" -> RtRoute.OPAQUE;
            case "armor_cutout_no_cull" -> inner.toString().contains("_overlay") ? RtRoute.LAYERED : RtRoute.ARMOR_OPAQUE;
            default -> RtRoute.REJECT;
        };
    }

    private static Matrix4f localPoseAt(int depth) {
        if (depth >= LOCAL_POSE.length) {
            int oldLen = LOCAL_POSE.length;
            LOCAL_POSE = Arrays.copyOf(LOCAL_POSE, oldLen << 1);
            for (int i = oldLen; i < LOCAL_POSE.length; i++) LOCAL_POSE[i] = new Matrix4f();
        }
        return LOCAL_POSE[depth];
    }

    private static void applyLocalTransform(Matrix4f dst, Matrix4f parent, ModelPart part) {
        dst.set(parent);
        if (part.f_104200_ != 0.0F || part.f_104201_ != 0.0F || part.f_104202_ != 0.0F) {
            dst.translate(part.f_104200_ / 16.0F, part.f_104201_ / 16.0F, part.f_104202_ / 16.0F);
        }
        if (part.f_104203_ != 0.0F || part.f_104204_ != 0.0F || part.f_104205_ != 0.0F) {
            dst.rotateZYX(part.f_104205_, part.f_104204_, part.f_104203_);
        }
        if (part.f_233553_ != 1.0F || part.f_233554_ != 1.0F || part.f_233555_ != 1.0F) {
            dst.scale(part.f_233553_, part.f_233554_, part.f_233555_);
        }
    }

    public static boolean wantsBufferTracking() {
        return frameEnabled && mode != Settings.VanillaMode.OFF && !latched && targetDepth > 0 && targetStack[targetDepth - 1] != TARGET_NONE;
    }

    public static void recordConsumerGetBuffer(VertexConsumer consumer, RenderType rt) {
        lastConsumer = consumer;
        lastRt = rt;
        lastRoute = classifyRenderType(rt);
        windowGetBufferCalls++;
    }

    public static void beginWorldFrame() {
        frameResident = LAYER_PIPELINES[0].isResident();
        frameEnabled = TangyuanEngine.isEngineEnabled()
                && (!TangyuanWorldContext.isShaderPackActive() || TangyuanWorldContext.isShaderInstancingActive());
        ArmorStandSnapshotCache.syncFromConfigIfNotOverridden();
        BannerSnapshotCache.syncFromConfigIfNotOverridden();
        targetDepth = 0;
        SEEN_PARTS.clear();
        clearConsumerCache();
    }

    public static void endWorldFrame() {
        ArmorStandSnapshotCache.onEndWorldFrame();
        BannerSnapshotCache.onEndWorldFrame();
        clearConsumerCache();
        SEEN_PARTS.clear();
        targetDepth = 0;
    }

    private static void pushTarget(int target) {
        if (targetDepth == targetStack.length) {
            targetStack = Arrays.copyOf(targetStack, targetStack.length << 1);
        }
        targetStack[targetDepth++] = target;
        SEEN_PARTS.pushScope();
    }

    private static void popTarget() {
        if (targetDepth <= 0) return;
        targetDepth--;
        SEEN_PARTS.popScope();
        if (targetDepth == 0) TangyuanWorldContext.clearConsumerCacheIfIdle();
    }

    public static void enterEntityRender(Entity entity) {
        if (!RenderSystem.isOnRenderThread() || !TangyuanWorldContext.isWorldActive()) return;
        Settings.VanillaMode m = mode;
        if (!frameEnabled || m == Settings.VanillaMode.OFF || latched) {
            pushTarget(TARGET_NONE);
            return;
        }
        int t = classifyEntity(entity);
        if (m == Settings.VanillaMode.PILOT && t != TARGET_ARMOR_STAND) {
            t = TARGET_NONE;
        } else if (m == Settings.VanillaMode.VANILLA && t == TARGET_MOD_ENTITY) {
            t = TARGET_NONE;
        }
        pushTarget(t);
    }

    public static void exitEntityRender() {
        if (!RenderSystem.isOnRenderThread() || targetDepth <= 0) return;
        popTarget();
    }

    public static void enterBlockEntityRender(BlockEntity be) {
        if (!RenderSystem.isOnRenderThread() || !TangyuanWorldContext.isWorldActive()) return;
        Settings.VanillaMode m = mode;
        if (!frameEnabled || m == Settings.VanillaMode.OFF || latched) {
            pushTarget(TARGET_NONE);
            return;
        }
        int t = classifyBlockEntity(be);
        if (m == Settings.VanillaMode.PILOT && t != TARGET_BANNER) {
            t = TARGET_NONE;
        } else if (m == Settings.VanillaMode.VANILLA && t == TARGET_MOD_BE) {
            t = TARGET_NONE;
        }
        pushTarget(t);
    }

    public static void exitBlockEntityRender() {
        if (!RenderSystem.isOnRenderThread() || targetDepth <= 0) return;
        popTarget();
    }

    public static void flushOpaqueAndOverflow() {
        for (int i = 0; i < LAYER_COUNT; i++) {
            aggregate(LAYER_PIPELINES[i].finishAndReturn());
        }
        aggregate(OVERFLOW_MATERIAL_PIPELINE.finishAndReturn());
    }

    public static void flushEffects() {
        aggregate(EFFECT_PIPELINE.finishAndReturn());
    }

    private static void flushPending() {
        flushOpaqueAndOverflow();
        flushEffects();
    }

    private static void aggregate(RenderPass.Stats s) {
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
        if (!RenderSystem.isOnRenderThread()) {
            Minecraft mc = Minecraft.m_91087_();
            if (mc != null) {
                RenderSystem.recordRenderCall(VanillaModelPipeline::onReset);
            }
            return;
        }
        ModelPartMesher.clear();
        ArmorStandSnapshotCache.invalidateAll();
        BannerSnapshotCache.invalidateAll();
        clearConsumerCache();
        SEEN_PARTS.clear();
        ENTITY_TARGET_CACHE.clear();
        BE_TARGET_CACHE.clear();
        RT_ROUTES.clear();
        targetDepth = 0;
    }

    private static EntityPipeline selectPipeline(RtRoute route, int target, TextureAtlasSprite sprite, ModelPart root) {
        if (route == RtRoute.GLINT || route == RtRoute.EFFECT) {
            return EFFECT_PIPELINE;
        }
        int layer = SEEN_PARTS.nextLayer(root);
        // Ensure leather _overlay and armor trims always render strictly after Layer 0 base armor,
        // even when an armor layer holds its own separate ModelPart instance.
        if (layer == 0 && (route == RtRoute.LAYERED || (route == RtRoute.ARMOR_OPAQUE && sprite != null))) {
            layer = 1;
        }
        return (layer < LAYER_COUNT) ? LAYER_PIPELINES[layer] : OVERFLOW_MATERIAL_PIPELINE;
    }

    static void recordSnapshotReplaySubmitted(int count) {
        liveSubmitted += count;
        windowSubmitted += count;
        windowArmorStandSubmitted += count;
    }

    static void recordBannerSnapshotReplaySubmitted(int count) {
        liveSubmitted += count;
        windowSubmitted += count;
        windowBannerSubmitted += count;
    }

    static String unwrappedName(RenderType rt) {
        RenderType inner = IrisBridge.unwrapRenderType(rt);
        if (inner == null) return "null";
        String n = ((RenderStateShardAccessor) (Object) inner).tangyuan$name();
        return n != null ? n : "unnamed";
    }

    private static void recordSubmitted(int target) {
        liveSubmitted++;
        windowSubmitted++;
        switch (target) {
            case TARGET_ARMOR_STAND -> windowArmorStandSubmitted++;
            case TARGET_BANNER -> windowBannerSubmitted++;
            case TARGET_VANILLA_ENTITY -> windowOtherEntitySubmitted++;
            case TARGET_VANILLA_BE -> windowOtherBeSubmitted++;
            case TARGET_MOD_ENTITY -> windowModEntitySubmitted++;
            case TARGET_MOD_BE -> windowModBeSubmitted++;
        }
    }

    /**
     * Attempts to route a vanilla ModelPart render subtree through Tangyuan's layered EntityPipelines.
     * Returns true iff the entire visible subtree was atomically accepted and the vanilla call should be cancelled.
     */
    public static boolean tryRenderModelPart(
            ModelPart root,
            PoseStack poseStack,
            VertexConsumer consumer,
            int light,
            int overlay,
            float r,
            float g,
            float b,
            float a
    ) {
        if (mode == Settings.VanillaMode.OFF || latched || targetDepth <= 0 || !TangyuanWorldContext.isWorldActive()) {
            return false;
        }
        int target = targetStack[targetDepth - 1];
        if (target == TARGET_NONE) return false;
        if (root == null || poseStack == null || consumer == null || !RenderSystem.isOnRenderThread()) {
            return false;
        }
        liveEnterCalls++;
        windowEnterCalls++;
        try {
            VertexConsumer inner = consumer;
            TextureAtlasSprite sprite = null;
            if (consumer instanceof SpriteCoordinateExpander sce) {
                SpriteCoordinateExpanderAccessor acc = (SpriteCoordinateExpanderAccessor) (Object) sce;
                inner = acc.tangyuan$delegate();
                sprite = acc.tangyuan$sprite();
            }
            RenderType rt;
            RtRoute route;
            if (inner == lastConsumer) {
                rt = lastRt;
                route = lastRoute;
            } else {
                rt = TangyuanWorldContext.resolveRenderType(inner);
                if (rt == null) {
                    rejectNoConsumer();
                    return false;
                }
                route = classifyRenderType(rt);
                lastConsumer = inner;
                lastRt = rt;
                lastRoute = route;
            }
            if (rt == null) {
                rejectNoConsumer();
                return false;
            }
            if (route == RtRoute.REJECT) {
                rejectRenderType();
                return false;
            }
            if (!frameEnabled || (route == RtRoute.GLINT && !frameResident)) {
                rejectPipe();
                return false;
            }

            // Consumer was matched & accepted by Tangyuan (even if root is hidden/empty)
            ArmorStandSnapshotCache.markConsumerCaptured(inner);
            BannerSnapshotCache.markConsumerCaptured(inner);

            // Hidden root short-circuit
            if (!root.f_104207_) return true;
            ModelPartAccessor rootAcc = (ModelPartAccessor) (Object) root;
            List<ModelPart.Cube> rootCubes = rootAcc.tangyuan$cubes();
            Map<String, ModelPart> rootChildren = rootAcc.tangyuan$children();
            if (rootCubes.isEmpty() && rootChildren.isEmpty()) return true;

            Matrix4f basePose = localPoseAt(0);
            TangyuanWorldContext.computeModelViewPose(poseStack.m_85850_(), basePose);
            Matrix4f worldProj = TangyuanWorldContext.projectionMatrix();
            long frameId = TangyuanWorldContext.frameId();

            // Fast single-pass path for leaf ModelParts
            if (rootChildren.isEmpty()) {
                if (root.f_233556_ || rootCubes.isEmpty()) return true;
                Mesh mesh = ModelPartMesher.getOrBuildMesh(root, sprite);
                if (mesh == null) {
                    rejectMesh();
                    return false;
                }
                EntityPipeline pipe = selectPipeline(route, target, sprite, root);
                Matrix4f leafPose = localPoseAt(1);
                applyLocalTransform(leafPose, basePose, root);
                if (pipe.submitPrebuiltFast(rt, mesh, worldProj, leafPose, r, g, b, a, light, overlay, frameId)) {
                    recordSubmitted(target);
                    if (tangyuan.profile.FrameDiag.isActive()) {
                        tangyuan.profile.FrameDiag.recordVanillaSubmit(
                                target, rt, unwrappedName(rt), IrisBridge.transparencyTypeName(rt),
                                EntityPipeline.willRouteToDeferred(rt), pipe.name(), sprite != null, r, g, b, a
                        );
                    }
                    ArmorStandSnapshotCache.recordPart(pipe, rt, mesh, leafPose, r, g, b, a, overlay);
                    BannerSnapshotCache.recordPart(pipe, rt, mesh, leafPose, r, g, b, a, overlay);
                    return true;
                }
                rejectPipe();
                return false;
            }

            // Non-leaf subtree: atomic all-or-nothing validation before allocating a layer or submitting
            if (!canMeshSubtree(root, sprite)) {
                rejectMesh();
                return false;
            }
            EntityPipeline pipe = selectPipeline(route, target, sprite, root);
            if (!pipe.available() || !pipe.canSubmitProjection(worldProj)) {
                rejectPipe();
                return false;
            }
            submitSubtree(root, basePose, 1, pipe, rt, sprite, target, worldProj, frameId, light, overlay, r, g, b, a);
            return true;
        } catch (Throwable t) {
            ArmorStandSnapshotCache.abortRecord();
            BannerSnapshotCache.abortRecord();
            latched = true;
            liveErrors++;
            windowErrors++;
            Tangyuan.LOG.error("[VanillaModelPipeline] Unexpected error; latching vanilla adapter OFF", t);
            return false;
        }
    }

    private static void rejectNoConsumer() {
        ArmorStandSnapshotCache.abortRecord();
        BannerSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectNoConsumer++;
    }

    private static void rejectRenderType() {
        ArmorStandSnapshotCache.abortRecord();
        BannerSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectRenderType++;
    }

    private static void rejectPipe() {
        ArmorStandSnapshotCache.abortRecord();
        BannerSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectPipe++;
    }

    private static void rejectMesh() {
        ArmorStandSnapshotCache.abortRecord();
        BannerSnapshotCache.abortRecord();
        liveRejected++;
        windowRejected++;
        windowRejectMesh++;
    }

    private static boolean canMeshSubtree(ModelPart part, TextureAtlasSprite sprite) {
        if (!part.f_104207_) return true;
        ModelPartAccessor acc = (ModelPartAccessor) (Object) part;
        List<ModelPart.Cube> cubes = acc.tangyuan$cubes();
        Map<String, ModelPart> children = acc.tangyuan$children();
        if (cubes.isEmpty() && children.isEmpty()) return true;
        if (!part.f_233556_ && !cubes.isEmpty()) {
            if (ModelPartMesher.getOrBuildMesh(part, sprite) == null) return false;
        }
        if (!children.isEmpty()) {
            for (ModelPart child : children.values()) {
                if (!canMeshSubtree(child, sprite)) return false;
            }
        }
        return true;
    }

    private static void submitSubtree(
            ModelPart part,
            Matrix4f parentPose,
            int depth,
            EntityPipeline pipe,
            RenderType rt,
            TextureAtlasSprite sprite,
            int target,
            Matrix4f worldProj,
            long frameId,
            int light,
            int overlay,
            float r,
            float g,
            float b,
            float a
    ) {
        if (!part.f_104207_) return;
        ModelPartAccessor acc = (ModelPartAccessor) (Object) part;
        List<ModelPart.Cube> cubes = acc.tangyuan$cubes();
        Map<String, ModelPart> children = acc.tangyuan$children();
        if (cubes.isEmpty() && children.isEmpty()) return;

        Matrix4f myPose = localPoseAt(depth);
        applyLocalTransform(myPose, parentPose, part);
        if (!part.f_233556_ && !cubes.isEmpty()) {
            Mesh mesh = ModelPartMesher.getOrBuildMesh(part, sprite);
            if (mesh != null) {
                if (pipe.submitPrebuiltFast(rt, mesh, worldProj, myPose, r, g, b, a, light, overlay, frameId)) {
                    recordSubmitted(target);
                    if (tangyuan.profile.FrameDiag.isActive()) {
                        tangyuan.profile.FrameDiag.recordVanillaSubmit(
                                target, rt, unwrappedName(rt), IrisBridge.transparencyTypeName(rt),
                                EntityPipeline.willRouteToDeferred(rt), pipe.name(), sprite != null, r, g, b, a
                        );
                    }
                    ArmorStandSnapshotCache.recordPart(pipe, rt, mesh, myPose, r, g, b, a, overlay);
                    BannerSnapshotCache.recordPart(pipe, rt, mesh, myPose, r, g, b, a, overlay);
                }
            }
        }
        if (!children.isEmpty()) {
            for (ModelPart child : children.values()) {
                submitSubtree(child, myPose, depth + 1, pipe, rt, sprite, target, worldProj, frameId, light, overlay, r, g, b, a);
            }
        }
    }
}
