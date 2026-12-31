package tangyuan.vanilla;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Arrays;
import java.util.List;
import java.util.WeakHashMap;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BannerRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.WallBannerBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RotationSegment;
import org.joml.Matrix4f;
import tangyuan.EntityPipeline;
import tangyuan.Settings;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.Mesh;

/**
 * Self-validating per-BannerBlockEntity render snapshot cache.
 * Records the exact EntityPipeline / RenderType / Mesh / RGBA submissions from one
 * validated vanilla BannerRenderer pass (separately for Main Pass and Shadow Pass so
 * Oculus wrapped RenderTypes remain 100% authentic), classifies each part as static
 * (pole/bar) or swaying flag, and replays all layers directly with exact dynamic wind
 * sway and per-tick cached block light — eliminating Optional/lambda/SpriteCoordinateExpander
 * churn and ModelPart traversal for every banner.
 */
public final class BannerSnapshotCache {
    private static final int MAX_PARTS = 32;
    private static final int MAX_CONSUMERS = 32;
    private static final float SCALE = 0.6666667f;
    private static final float TWO_PI = 6.2831855f;
    private static final float PI = 3.1415927f;

    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile int snapshotEpoch = 1;

    private static final WeakHashMap<BannerBlockEntity, BannerEntry> CACHE = new WeakHashMap<>(128);

    // Tracks whether enclosing BlockEntityRenderDispatcher.render() received mainBufferSource
    // BEFORE Oculus's @ModifyVariable iris$wrapBufferSource wraps it in a per-call lambda.
    private static final boolean[] DISPATCH_MAIN_STACK = new boolean[16];
    private static int dispatchDepth;

    // Reusable matrix scratch (render thread only)
    private static final Matrix4f BASE_MAT = new Matrix4f();
    private static final Matrix4f BANNER_MAT = new Matrix4f();
    private static final Matrix4f FLAG_MAT = new Matrix4f();
    private static final Matrix4f INV_BANNER_MAT = new Matrix4f();
    private static final Matrix4f INV_FLAG_MAT = new Matrix4f();
    private static final Matrix4f DELTA_MAT = new Matrix4f();

    // Active recording state (render thread only)
    private static boolean recording;
    private static boolean recAborted;
    private static BannerBlockEntity recBanner;
    private static boolean recShadowPass;
    private static int recEpoch;
    private static BlockState recState;
    private static List<?> recPatterns;
    private static int recPatternSize;
    private static final Matrix4f REC_LOCAL_BANNER = new Matrix4f();

    private static final VertexConsumer[] seenConsumers = new VertexConsumer[MAX_CONSUMERS];
    private static int seenConsumerCount;
    private static int capturedMask;

    private static final EntityPipeline[] recPipes = new EntityPipeline[MAX_PARTS];
    private static final RenderType[] recRts = new RenderType[MAX_PARTS];
    private static final Mesh[] recMeshes = new Mesh[MAX_PARTS];
    private static final boolean[] recIsFlag = new boolean[MAX_PARTS];
    private static final float[] recRgba = new float[MAX_PARTS * 4];
    private static final int[] recOverlays = new int[MAX_PARTS];
    private static int recCount;

    // Live telemetry
    private static volatile long liveHits;
    private static volatile long liveMisses;
    private static volatile long liveRecorded;
    private static volatile long liveAborts;

    // Window telemetry
    private static volatile long winHits;
    private static volatile long winMisses;
    private static volatile long winRecorded;
    private static volatile long winAborts;

    public record Stats(boolean enabled, long hits, long misses, long recorded, long aborts) {}

    private static final class BannerEntry {
        Snapshot mainSnap;
        Snapshot shadowSnap;
        long cachedLightTick = Long.MIN_VALUE;
        int cachedLight;
    }

    private static final class Snapshot {
        final int epoch;
        final BlockState state;
        final List<?> patterns;
        final int patternSize;
        final Matrix4f bannerLocalMat;
        final int count;
        final EntityPipeline[] pipes;
        final RenderType[] rts;
        final Mesh[] meshes;
        final boolean[] isFlag;
        final float[] rgba;
        final int[] overlays;

        Snapshot(int epoch, BlockState state, List<?> patterns, int patternSize,
                 Matrix4f bannerLocalMat, int count,
                 EntityPipeline[] pipes, RenderType[] rts, Mesh[] meshes,
                 boolean[] isFlag, float[] rgba, int[] overlays) {
            this.epoch = epoch;
            this.state = state;
            this.patterns = patterns;
            this.patternSize = patternSize;
            this.bannerLocalMat = bannerLocalMat;
            this.count = count;
            this.pipes = pipes;
            this.rts = rts;
            this.meshes = meshes;
            this.isFlag = isFlag;
            this.rgba = rgba;
            this.overlays = overlays;
        }

        boolean allPipesReady(Matrix4f worldProj) {
            for (int i = 0; i < count; i++) {
                EntityPipeline p = pipes[i];
                if (p == null || !p.available() || !p.canSubmitProjection(worldProj)) {
                    return false;
                }
            }
            return true;
        }
    }

    private BannerSnapshotCache() {
    }

    // ---- Pure-Java testable math helpers ----

    static float computeFlagXRot(int bx, int by, int bz, long gameTime, float partialTick) {
        long mod = Math.floorMod((long) bx * 7L + (long) by * 9L + (long) bz * 13L + gameTime, 100L);
        float phase = ((float) mod + partialTick) / 100.0f;
        return (-0.0125f + 0.01f * Mth.m_14089_(TWO_PI * phase)) * PI;
    }

    static void buildStandingBannerLocal(float rotDeg, Matrix4f dst) {
        dst.identity()
                .translate(0.5f, 0.5f, 0.5f)
                .rotateY((float) Math.toRadians(-rotDeg))
                .scale(SCALE, -SCALE, -SCALE);
    }

    static void buildWallBannerLocal(float yRotDeg, Matrix4f dst) {
        dst.identity()
                .translate(0.5f, -0.16666667f, 0.5f)
                .rotateY((float) Math.toRadians(-yRotDeg))
                .translate(0.0f, -0.3125f, -0.4375f)
                .scale(SCALE, -SCALE, -SCALE);
    }

    static void buildFlagFromBanner(Matrix4f bannerMat, float flagXRot, Matrix4f dst) {
        dst.set(bannerMat).translate(0.0f, -2.0f, 0.0f).rotateX(flagXRot);
    }

    static boolean isNearIdentity(Matrix4f m) {
        final float eps = 1.5e-3f;
        return Math.abs(m.m00() - 1.0f) <= eps && Math.abs(m.m11() - 1.0f) <= eps
                && Math.abs(m.m22() - 1.0f) <= eps && Math.abs(m.m33() - 1.0f) <= eps
                && Math.abs(m.m01()) <= eps && Math.abs(m.m02()) <= eps && Math.abs(m.m03()) <= eps
                && Math.abs(m.m10()) <= eps && Math.abs(m.m12()) <= eps && Math.abs(m.m13()) <= eps
                && Math.abs(m.m20()) <= eps && Math.abs(m.m21()) <= eps && Math.abs(m.m23()) <= eps
                && Math.abs(m.m30()) <= eps && Math.abs(m.m31()) <= eps && Math.abs(m.m32()) <= eps;
    }

    // ---- Config / Lifecycle / Telemetry API ----

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.bannerSnapshotCacheEnabled();
        }
        return enabled;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setRuntimeEnabled(boolean on) {
        overrideActive = true;
        enabled = on;
        try {
            Settings.BANNER_CACHE.set(on);
        } catch (Throwable ignored) {
        }
        if (!on) invalidateAll();
    }

    public static void invalidateAll() {
        int next = snapshotEpoch + 1;
        snapshotEpoch = (next == 0) ? 1 : next;
        if (RenderSystem.isOnRenderThread()) {
            CACHE.clear();
            recording = false;
            recAborted = false;
            recBanner = null;
        }
    }

    public static void beginWindow() {
        winHits = 0L;
        winMisses = 0L;
        winRecorded = 0L;
        winAborts = 0L;
    }

    public static void resetLiveCounters() {
        liveHits = 0L;
        liveMisses = 0L;
        liveRecorded = 0L;
        liveAborts = 0L;
    }

    public static Stats snapshotStats() {
        return new Stats(enabled, winHits, winMisses, winRecorded, winAborts);
    }

    public static long liveHits() { return liveHits; }
    public static long liveMisses() { return liveMisses; }
    public static long liveRecorded() { return liveRecorded; }
    public static long liveAborts() { return liveAborts; }

    public static boolean isRecording() {
        return recording && !recAborted;
    }

    public static void enterDispatch(MultiBufferSource bufferSource) {
        enterDispatchFlag(TangyuanWorldContext.isMainBufferSource(bufferSource));
    }

    static void enterDispatchFlag(boolean isMain) {
        if (dispatchDepth < DISPATCH_MAIN_STACK.length) {
            DISPATCH_MAIN_STACK[dispatchDepth] = isMain;
        }
        dispatchDepth++;
    }

    public static void exitDispatch() {
        if (dispatchDepth > 0) {
            dispatchDepth--;
        }
    }

    static boolean isInMainDispatch() {
        if (dispatchDepth <= 0) return false;
        int idx = dispatchDepth - 1;
        return idx < DISPATCH_MAIN_STACK.length && DISPATCH_MAIN_STACK[idx];
    }

    public static void onEndWorldFrame() {
        dispatchDepth = 0;
        recording = false;
        recAborted = false;
        recBanner = null;
        Arrays.fill(seenConsumers, 0, seenConsumerCount, null);
        seenConsumerCount = 0;
        recCount = 0;
    }

    // ---- Recording hooks (called by TangyuanWorldContext & VanillaModelPipeline) ----

    public static void onGetBuffer(VertexConsumer consumer) {
        if (!recording || recAborted || consumer == null) return;
        for (int i = 0; i < seenConsumerCount; i++) {
            if (seenConsumers[i] == consumer) return;
        }
        if (seenConsumerCount >= MAX_CONSUMERS) {
            abortRecord();
            return;
        }
        seenConsumers[seenConsumerCount++] = consumer;
    }

    public static void markConsumerCaptured(VertexConsumer consumer) {
        if (!recording || recAborted || consumer == null) return;
        for (int i = 0; i < seenConsumerCount; i++) {
            if (seenConsumers[i] == consumer) {
                capturedMask |= (1 << i);
                return;
            }
        }
    }

    public static void recordPart(EntityPipeline pipe, RenderType rt, Mesh mesh,
                                  Matrix4f submittedPose, float r, float g, float b, float a, int overlay) {
        if (!recording || recAborted) return;
        if (recCount >= MAX_PARTS || pipe == null || rt == null || mesh == null || submittedPose == null) {
            abortRecord();
            return;
        }
        DELTA_MAT.set(INV_BANNER_MAT).mul(submittedPose);
        boolean isFlag;
        if (isNearIdentity(DELTA_MAT)) {
            isFlag = false;
        } else {
            DELTA_MAT.set(INV_FLAG_MAT).mul(submittedPose);
            if (isNearIdentity(DELTA_MAT)) {
                isFlag = true;
            } else {
                abortRecord();
                return;
            }
        }
        int idx = recCount++;
        recPipes[idx] = pipe;
        recRts[idx] = rt;
        recMeshes[idx] = mesh;
        recIsFlag[idx] = isFlag;
        int cOff = idx * 4;
        recRgba[cOff] = r;
        recRgba[cOff + 1] = g;
        recRgba[cOff + 2] = b;
        recRgba[cOff + 3] = a;
        recOverlays[idx] = overlay;
    }

    public static void abortRecord() {
        if (recording && !recAborted) {
            recAborted = true;
            liveAborts++;
            winAborts++;
        }
    }

    // ---- Replay & Record Entry Points (called from BlockEntityDispatchMixin) ----

    private static boolean computeLocalBannerMat(BlockState state, Matrix4f dst) {
        if (state == null) return false;
        var block = state.m_60734_();
        if (block instanceof BannerBlock) {
            int rot = state.m_61143_(BannerBlock.f_49007_);
            buildStandingBannerLocal(RotationSegment.m_245107_(rot), dst);
            return true;
        }
        if (block instanceof WallBannerBlock) {
            Direction dir = state.m_61143_(WallBannerBlock.f_57916_);
            buildWallBannerLocal(dir.m_122435_(), dst);
            return true;
        }
        return false;
    }

    private static boolean canUseNow(BlockEntityRenderer<?> renderer, BlockEntity be, MultiBufferSource bufferSource) {
        if (!enabled || recording) return false;
        if (!(be instanceof BannerBlockEntity) || renderer == null || renderer.getClass() != BannerRenderer.class) {
            return false;
        }
        if (!VanillaModelPipeline.isSnapshotCacheReady()
                || !(TangyuanWorldContext.isMainBufferSource(bufferSource) || isInMainDispatch())) {
            return false;
        }
        if (!TangyuanWorldContext.isWorldActive()) return false;
        if (TangyuanWorldContext.isShaderPackActive() && !TangyuanWorldContext.isShaderInstancingActive()) {
            return false;
        }
        return be.m_58904_() != null;
    }

    /**
     * Attempts to replay a cached BannerBlockEntity directly into Tangyuan's EntityPipeline.
     * Returns {@code true} iff replayed (caller should cancel vanilla BannerRenderer.render()).
     */
    public static boolean tryReplayOrBeginRecord(
            BlockEntityRenderer<?> renderer,
            BlockEntity be,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource
    ) {
        if (!canUseNow(renderer, be, bufferSource) || poseStack == null) {
            return false;
        }
        BannerBlockEntity banner = (BannerBlockEntity) be;
        Level level = banner.m_58904_();
        BlockState state = banner.m_58900_();
        List<?> patterns = banner.m_58508_();
        if (level == null || state == null || patterns == null) return false;

        boolean shadow = TangyuanWorldContext.isShadowPass();
        BannerEntry entry = CACHE.get(banner);
        Snapshot snap = (entry != null) ? (shadow ? entry.shadowSnap : entry.mainSnap) : null;
        int curEpoch = snapshotEpoch;
        Matrix4f worldProj = TangyuanWorldContext.projectionMatrix();
        long gameTime = level.m_46467_();
        BlockPos pos = banner.m_58899_();

        if (snap != null
                && snap.epoch == curEpoch
                && snap.state == state
                && snap.patterns == patterns
                && snap.patternSize == patterns.size()
                && snap.allPipesReady(worldProj)) {
            int light;
            if (entry.cachedLightTick == gameTime) {
                light = entry.cachedLight;
            } else {
                light = LevelRenderer.m_109541_(level, pos);
                entry.cachedLightTick = gameTime;
                entry.cachedLight = light;
            }

            TangyuanWorldContext.computeModelViewPose(poseStack.m_85850_(), BASE_MAT);
            BANNER_MAT.set(BASE_MAT).mul(snap.bannerLocalMat);
            float flagXRot = computeFlagXRot(pos.m_123341_(), pos.m_123342_(), pos.m_123343_(), gameTime, partialTick);
            buildFlagFromBanner(BANNER_MAT, flagXRot, FLAG_MAT);

            long frameId = TangyuanWorldContext.frameId();
            int n = snap.count;
            EntityPipeline[] pipes = snap.pipes;
            RenderType[] rts = snap.rts;
            Mesh[] meshes = snap.meshes;
            boolean[] isFlag = snap.isFlag;
            float[] rgba = snap.rgba;
            int[] overlays = snap.overlays;
            for (int i = 0; i < n; i++) {
                int cOff = i * 4;
                Matrix4f mat = isFlag[i] ? FLAG_MAT : BANNER_MAT;
                if (!pipes[i].submitPrebuiltFast(
                        rts[i], meshes[i], worldProj, mat,
                        rgba[cOff], rgba[cOff + 1], rgba[cOff + 2], rgba[cOff + 3],
                        light, overlays[i], frameId)) {
                    // Should not happen after allPipesReady, invalidate this slot safely
                    if (shadow) entry.shadowSnap = null;
                    else entry.mainSnap = null;
                    liveMisses++;
                    winMisses++;
                    return false;
                }
            }
            VanillaModelPipeline.recordBannerSnapshotReplaySubmitted(n);
            liveHits++;
            winHits++;
            return true;
        }

        // Cache miss -> begin recording this banner's vanilla render pass
        liveMisses++;
        winMisses++;
        if (!computeLocalBannerMat(state, REC_LOCAL_BANNER)) {
            return false;
        }
        TangyuanWorldContext.computeModelViewPose(poseStack.m_85850_(), BASE_MAT);
        BANNER_MAT.set(BASE_MAT).mul(REC_LOCAL_BANNER);
        float flagXRot = computeFlagXRot(pos.m_123341_(), pos.m_123342_(), pos.m_123343_(), gameTime, partialTick);
        buildFlagFromBanner(BANNER_MAT, flagXRot, FLAG_MAT);
        INV_BANNER_MAT.set(BANNER_MAT).invert();
        INV_FLAG_MAT.set(FLAG_MAT).invert();

        recording = true;
        recAborted = false;
        recBanner = banner;
        recShadowPass = shadow;
        recEpoch = curEpoch;
        recState = state;
        recPatterns = patterns;
        recPatternSize = patterns.size();
        seenConsumerCount = 0;
        capturedMask = 0;
        recCount = 0;
        return false;
    }

    public static void finishRecording() {
        if (!recording) return;
        BannerBlockEntity banner = recBanner;
        boolean ok = !recAborted && banner != null && recCount > 0 && seenConsumerCount > 0
                && recEpoch == snapshotEpoch;
        if (ok) {
            int expectedMask = (seenConsumerCount >= 32) ? -1 : ((1 << seenConsumerCount) - 1);
            if (capturedMask != expectedMask) {
                ok = false;
            }
        }
        if (ok) {
            int n = recCount;
            Snapshot snap = new Snapshot(
                    recEpoch,
                    recState,
                    recPatterns,
                    recPatternSize,
                    new Matrix4f(REC_LOCAL_BANNER),
                    n,
                    Arrays.copyOf(recPipes, n),
                    Arrays.copyOf(recRts, n),
                    Arrays.copyOf(recMeshes, n),
                    Arrays.copyOf(recIsFlag, n),
                    Arrays.copyOf(recRgba, n * 4),
                    Arrays.copyOf(recOverlays, n)
            );
            BannerEntry entry = CACHE.computeIfAbsent(banner, k -> new BannerEntry());
            if (recShadowPass) entry.shadowSnap = snap;
            else entry.mainSnap = snap;
            liveRecorded++;
            winRecorded++;
        }
        Arrays.fill(seenConsumers, 0, seenConsumerCount, null);
        Arrays.fill(recPipes, 0, recCount, null);
        Arrays.fill(recRts, 0, recCount, null);
        Arrays.fill(recMeshes, 0, recCount, null);
        recording = false;
        recAborted = false;
        recBanner = null;
        recState = null;
        recPatterns = null;
        seenConsumerCount = 0;
        capturedMask = 0;
        recCount = 0;
    }
}
