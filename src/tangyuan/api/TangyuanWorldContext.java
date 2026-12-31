package tangyuan.api;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.IdentityHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import tangyuan.EntityPipeline;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.IrisBridge;
import tangyuan.gl.IrisResidentBackend;
import tangyuan.gl.ShadowCuller;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.BakedModelPipeline;
import tangyuan.vanilla.BannerSnapshotCache;
import tangyuan.vanilla.VanillaColdCache;
import tangyuan.vanilla.VanillaModelPipeline;

/**
 * Shared world render context owning projection tracking, BufferSource consumer->RenderType
 * resolution (compatible with both vanilla BufferSource and Oculus FullyBufferedMultiBufferSource),
 * and layered flush orchestration.
 */
public final class TangyuanWorldContext {
    private static int worldRenderDepth;
    private static long worldFrameId;
    private static long mainFrameId;
    private static PassKind currentPassKind = PassKind.NONE;
    private static final Matrix4f worldProjection = new Matrix4f();
    private static final Matrix4f worldViewMatrix = new Matrix4f();
    private static final Matrix4f worldViewProj = new Matrix4f();
    private static final FrustumIntersection worldFrustum = new FrustumIntersection();
    private static double worldCamX;
    private static double worldCamY;
    private static double worldCamZ;
    private static float worldCamYaw;
    private static float worldCamPitch;
    private static boolean hasWorldFrustum;
    private static boolean hasWorldProjection;
    private static boolean frameShaderPackActive;
    private static boolean lastFrameShaderPackActive;
    private static boolean frameShaderInstancingActive;
    private static boolean frameSeparateEntityDraws;
    private static boolean inShadowPassScope;
    private static MultiBufferSource.BufferSource mainBufferSource;

    // Saved Main Pass state while Oculus ShadowRenderer.renderShadows is active
    private static final Matrix4f savedMainProjection = new Matrix4f();
    private static final Matrix4f savedMainViewMatrix = new Matrix4f();
    private static boolean savedMainHasFrustum;
    private static boolean savedMainHasProjection;
    private static MultiBufferSource.BufferSource savedMainBufferSource;

    private static final IdentityHashMap<VertexConsumer, RenderType> consumerTypes = new IdentityHashMap<>(64);
    private static VertexConsumer lastConsumer;
    private static RenderType lastRt;

    private TangyuanWorldContext() {
    }

    public static boolean isWorldActive() {
        return worldRenderDepth > 0 && hasWorldProjection;
    }

    public static boolean isMainBufferSource(MultiBufferSource bs) {
        return bs != null && bs == mainBufferSource;
    }

    public static long frameId() {
        return worldFrameId;
    }

    /** Monotonic Main Pass frame counter (not incremented by Shadow Pass). */
    public static long mainFrameId() {
        return mainFrameId;
    }

    public static Matrix4f projectionMatrix() {
        return worldProjection;
    }

    public static Matrix4f viewMatrix() {
        return worldViewMatrix;
    }

    public static Matrix4f viewProjMatrix() {
        return worldViewProj;
    }

    public static PassKind passKind() {
        return currentPassKind;
    }

    public static boolean isShadowPass() {
        return currentPassKind == PassKind.SHADOW || IrisBridge.isShadowPassActive();
    }

    public static boolean isInShadowPassScope() {
        return inShadowPassScope;
    }

    public static boolean isShaderPackActive() {
        return worldRenderDepth > 0 ? frameShaderPackActive : IrisBridge.isShaderPackInUse();
    }

    public static boolean isSeparateEntityDrawsActive() {
        return worldRenderDepth > 0 && !inShadowPassScope && frameSeparateEntityDraws;
    }

    public static boolean isShaderInstancingActive() {
        if (worldRenderDepth > 0) {
            if (!frameShaderInstancingActive) return false;
            if (IrisBridge.isShadowPassActive()) {
                return inShadowPassScope && IrisResidentBackend.isShadowPassEnabled();
            }
            return true;
        }
        return IrisBridge.isShaderPackInUse()
                && (!IrisBridge.isShadowPassActive() || (inShadowPassScope && IrisResidentBackend.isShadowPassEnabled()))
                && IrisResidentBackend.isEnabled()
                && !IrisResidentBackend.isPrimaryLatched();
    }

    public static double cameraX() { return worldCamX; }
    public static double cameraY() { return worldCamY; }
    public static double cameraZ() { return worldCamZ; }
    public static float cameraYaw() { return worldCamYaw; }
    public static float cameraPitch() { return worldCamPitch; }

    public static boolean hasWorldFrustum() {
        return worldRenderDepth > 0 && hasWorldFrustum;
    }

    public static boolean isWorldBoxVisible(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (worldRenderDepth <= 0 || !hasWorldFrustum) return true;
        if (!worldFrustum.testAab(
                (float) (minX - worldCamX), (float) (minY - worldCamY), (float) (minZ - worldCamZ),
                (float) (maxX - worldCamX), (float) (maxY - worldCamY), (float) (maxZ - worldCamZ)
        )) {
            return false;
        }
        return HiZVisibility.checkAndQueueWorldBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    public static RenderType resolveRenderType(VertexConsumer consumer) {
        if (consumer == null) return null;
        if (consumer == lastConsumer) return lastRt;
        return consumerTypes.get(consumer);
    }

    /** Unwraps Oculus/Iris wrapper RenderTypes for classification while keeping the original as batch key. */
    public static RenderType unwrapRenderType(RenderType rt) {
        return IrisBridge.unwrapRenderType(rt);
    }

    public static void computeModelViewPose(PoseStack.Pose pose, Matrix4f dst) {
        Matrix4f mv = RenderSystem.getModelViewMatrix();
        Matrix4f poseMat = pose.m_252922_();
        if ((mv.properties() & Matrix4fc.PROPERTY_IDENTITY) != 0) dst.set(poseMat);
        else dst.set(mv).mul(poseMat);
    }

    public static void clearConsumerCache() {
        consumerTypes.clear();
        lastConsumer = null;
        lastRt = null;
        VanillaModelPipeline.onConsumerCacheCleared();
    }

    public static void clearConsumerCacheIfIdle() {
        if (!VanillaModelPipeline.wantsBufferTracking()
                && !BakedModelPipeline.isFrameEnabled()
                && !TangyuanEngine.anyAdapterNeedsBufferTracking()) {
            clearConsumerCache();
        }
    }

    public static void beginWorldRender(Matrix4f projectionMatrix) {
        beginWorldRender(projectionMatrix, null, 0.0, 0.0, 0.0, 0.0f, 0.0f);
    }

    public static void beginWorldRender(Matrix4f projectionMatrix, Matrix4f viewMatrix, double camX, double camY, double camZ) {
        beginWorldRender(projectionMatrix, viewMatrix, camX, camY, camZ, 0.0f, 0.0f);
    }

    public static void beginWorldRender(Matrix4f projectionMatrix, Matrix4f viewMatrix,
                                        double camX, double camY, double camZ,
                                        float camYaw, float camPitch) {
        if (!RenderSystem.isOnRenderThread()) return;
        worldRenderDepth++;
        if (worldRenderDepth == 1) {
            GlCapabilitiesGuard.probeOnRenderThread();
            frameShaderPackActive = IrisBridge.isShaderPackInUse();
            if (frameShaderPackActive != lastFrameShaderPackActive) {
                lastFrameShaderPackActive = frameShaderPackActive;
                ArmorStandSnapshotCache.invalidateAll();
                BannerSnapshotCache.invalidateAll();
                HiZVisibility.onHiZDisabledOrReset();
            }
            boolean shadow = IrisBridge.isShadowPassActive();
            currentPassKind = shadow ? PassKind.SHADOW : PassKind.MAIN;
            IrisResidentBackend.syncFromConfigIfNotOverridden();
            frameShaderInstancingActive = frameShaderPackActive && !shadow
                    && GlCapabilitiesGuard.isSupported()
                    && IrisResidentBackend.isEnabled() && !IrisResidentBackend.isPrimaryLatched();
            frameSeparateEntityDraws = frameShaderInstancingActive && IrisBridge.shouldSeparateEntityDraws();
            if (!shadow) {
                worldFrameId++;
                mainFrameId++;
                VanillaColdCache.beginFrame(System.nanoTime());
            }
            if (projectionMatrix != null) {
                worldProjection.set(projectionMatrix);
                hasWorldProjection = true;
                if (viewMatrix != null) {
                    worldViewMatrix.set(viewMatrix);
                    worldViewProj.set(projectionMatrix).mul(viewMatrix);
                    worldFrustum.set(worldViewProj);
                    worldCamX = camX;
                    worldCamY = camY;
                    worldCamZ = camZ;
                    worldCamYaw = camYaw;
                    worldCamPitch = camPitch;
                    hasWorldFrustum = true;
                } else {
                    worldViewMatrix.identity();
                    hasWorldFrustum = false;
                }
            } else {
                worldViewMatrix.identity();
                hasWorldProjection = false;
                hasWorldFrustum = false;
            }
            Minecraft mc = Minecraft.m_91087_();
            mainBufferSource = (mc != null && mc.m_91269_() != null) ? mc.m_91269_().m_110104_() : null;
            clearConsumerCache();
            ShadowCuller.syncFromConfigIfNotOverridden();
            HiZPyramid.syncFromConfigIfNotOverridden();
            boolean allowHiZ = !shadow && (!frameShaderPackActive || HiZPyramid.isShaderHiZAllowed());
            if (!allowHiZ) {
                HiZVisibility.onShaderPackYield();
            } else {
                HiZPyramid.onWorldFrameBegin();
                HiZVisibility.onWorldFrameBegin(mainFrameId, worldCamX, worldCamY, worldCamZ, worldCamYaw, worldCamPitch);
            }
            VanillaModelPipeline.beginWorldFrame();
            BakedModelPipeline.beginWorldFrame();
            if (!shadow) {
                tangyuan.profile.FrameDiag.onMainFrameBegin(
                        frameShaderPackActive,
                        frameSeparateEntityDraws,
                        IrisResidentBackend.isFastBindEnabled(),
                        HiZPyramid.isEnabled(),
                        ArmorStandSnapshotCache.isEnabled(),
                        VanillaModelPipeline.syncFromConfigIfNotOverridden().name()
                );
            }
            TangyuanEngine.dispatchWorldFrameBegin(worldFrameId);
        }
    }

    public static void beginShadowPass(Matrix4f shadowProj, Matrix4f shadowView, MultiBufferSource.BufferSource shadowBs) {
        if (!RenderSystem.isOnRenderThread() || worldRenderDepth <= 0 || inShadowPassScope) return;
        if (!frameShaderPackActive || !frameShaderInstancingActive) return;
        if (!IrisResidentBackend.isShadowPassEnabled() || shadowProj == null || shadowBs == null) return;
        flushPending();
        savedMainProjection.set(worldProjection);
        savedMainViewMatrix.set(worldViewMatrix);
        savedMainHasProjection = hasWorldProjection;
        savedMainHasFrustum = hasWorldFrustum;
        savedMainBufferSource = mainBufferSource;

        inShadowPassScope = true;
        currentPassKind = PassKind.SHADOW;
        worldFrameId++;
        worldProjection.set(shadowProj);
        if (shadowView != null) {
            worldViewMatrix.set(shadowView);
        } else {
            worldViewMatrix.identity();
        }
        hasWorldProjection = true;
        hasWorldFrustum = false;
        mainBufferSource = shadowBs;
        clearConsumerCache();
        VanillaModelPipeline.beginWorldFrame();
        BakedModelPipeline.beginWorldFrame();
        TangyuanEngine.dispatchShadowPassBegin(worldFrameId);
    }

    public static void endShadowPass() {
        if (!RenderSystem.isOnRenderThread() || !inShadowPassScope) return;
        try {
            flushPending();
        } finally {
            inShadowPassScope = false;
            currentPassKind = PassKind.MAIN;
            worldFrameId++;
            worldProjection.set(savedMainProjection);
            worldViewMatrix.set(savedMainViewMatrix);
            hasWorldProjection = savedMainHasProjection;
            hasWorldFrustum = savedMainHasFrustum;
            mainBufferSource = savedMainBufferSource;
            savedMainBufferSource = null;
            clearConsumerCache();
            VanillaModelPipeline.beginWorldFrame();
            BakedModelPipeline.beginWorldFrame();
        }
    }

    public static void onOpaqueTerrainRendered() {
        if (worldRenderDepth == 1 && currentPassKind == PassKind.MAIN
                && (!frameShaderPackActive || HiZPyramid.isShaderHiZAllowed())
                && hasWorldProjection && RenderSystem.isOnRenderThread()) {
            HiZPyramid.buildFromMainDepth();
        }
    }

    public static void endWorldRender() {
        if (!RenderSystem.isOnRenderThread()) return;
        if (worldRenderDepth <= 0) return;
        worldRenderDepth--;
        if (worldRenderDepth == 0) {
            if (inShadowPassScope) {
                endShadowPass();
            }
            boolean wasMain = (currentPassKind == PassKind.MAIN)
                    && (!frameShaderPackActive || HiZPyramid.isShaderHiZAllowed());
            try {
                flushPending();
            } finally {
                tangyuan.profile.FrameDiag.onMainFrameEnd();
                EntityPipeline.releaseFrameStaging();
                if (wasMain) {
                    HiZPyramid.onWorldFrameEnd();
                }
                TangyuanEngine.dispatchWorldFrameEnd();
                BakedModelPipeline.endWorldRender();
                VanillaModelPipeline.endWorldFrame();
                clearConsumerCache();
                currentPassKind = PassKind.NONE;
                frameShaderPackActive = false;
                frameShaderInstancingActive = false;
                frameSeparateEntityDraws = false;
                inShadowPassScope = false;
                savedMainBufferSource = null;
                hasWorldProjection = false;
                hasWorldFrustum = false;
                mainBufferSource = null;
            }
        }
    }

    public static void onGetBuffer(MultiBufferSource.BufferSource bs, RenderType rt, VertexConsumer consumer) {
        if (worldRenderDepth <= 0 || bs != mainBufferSource || rt == null || consumer == null) return;
        if (frameShaderPackActive && !frameShaderInstancingActive) return;
        if (IrisBridge.isShadowPassActive() && !inShadowPassScope) return;
        boolean entityWant = VanillaModelPipeline.wantsBufferTracking();
        if (!entityWant && !BakedModelPipeline.isFrameEnabled() && !TangyuanEngine.anyAdapterNeedsBufferTracking()) return;
        if (!RenderSystem.isOnRenderThread()) return;
        consumerTypes.put(consumer, rt);
        lastConsumer = consumer;
        lastRt = rt;
        if (entityWant) VanillaModelPipeline.recordConsumerGetBuffer(consumer, rt);
        if (ArmorStandSnapshotCache.isRecording()) ArmorStandSnapshotCache.onGetBuffer(consumer);
        if (BannerSnapshotCache.isRecording()) BannerSnapshotCache.onGetBuffer(consumer);
    }

    public static void flushForBufferSource(MultiBufferSource.BufferSource bs) {
        if (worldRenderDepth <= 0 || bs != mainBufferSource || !RenderSystem.isOnRenderThread()) return;
        boolean beforeTrans = IrisBridge.isBeforeTranslucent();
        if (frameSeparateEntityDraws && !inShadowPassScope && beforeTrans) {
            // Guard against mods calling mainBufferSource.endBatch() during AFTER_ENTITIES /
            // AFTER_BLOCK_ENTITIES before HandRenderer.renderSolid() and pipeline.beginTranslucents().
            // Flush opaque queues immediately, but keep translucent/decal deferredPass until after
            // beginTranslucents() flips isBeforeTranslucent to false.
            if (tangyuan.profile.FrameDiag.isActive()) {
                tangyuan.profile.FrameDiag.recordFlush("endBatch", "ALL", EntityPipeline.FLUSH_OPAQUE_ONLY, beforeTrans);
            }
            flushPendingPhase(EntityPipeline.FLUSH_OPAQUE_ONLY);
            return;
        }
        if (tangyuan.profile.FrameDiag.isActive()) {
            tangyuan.profile.FrameDiag.recordFlush("endBatch", "ALL", EntityPipeline.FLUSH_ALL, beforeTrans);
        }
        flushPending();
    }

    /**
     * Phase-aware flush for Oculus {@code FullyBufferedMultiBufferSource.endBatchWithType(TransparencyType)}
     * so shaderpacks with {@code separateEntityDraws = true} flush ONLY opaque entity queues before
     * {@code HandRenderer.renderSolid()} and defer translucent/decal entity queues until after
     * {@code beginTranslucents()}.
     */
    public static void flushForBufferSourceWithType(MultiBufferSource.BufferSource bs, Object transparencyType) {
        if (worldRenderDepth <= 0 || bs != mainBufferSource || !RenderSystem.isOnRenderThread()) return;
        if (!frameSeparateEntityDraws || inShadowPassScope || transparencyType == null) {
            if (tangyuan.profile.FrameDiag.isActive()) {
                tangyuan.profile.FrameDiag.recordFlush(
                        "endBatchWithType",
                        IrisBridge.transparencyTypeObjName(transparencyType),
                        EntityPipeline.FLUSH_ALL,
                        IrisBridge.isBeforeTranslucent()
                );
            }
            flushPending();
            return;
        }
        int resolvedMode = IrisBridge.isOpaqueTransparencyTypeObj(transparencyType)
                ? EntityPipeline.FLUSH_OPAQUE_ONLY
                : EntityPipeline.FLUSH_TRANSLUCENT_ONLY;
        if (tangyuan.profile.FrameDiag.isActive()) {
            tangyuan.profile.FrameDiag.recordFlush(
                    "endBatchWithType",
                    IrisBridge.transparencyTypeObjName(transparencyType),
                    resolvedMode,
                    IrisBridge.isBeforeTranslucent()
            );
        }
        flushPendingPhase(resolvedMode);
    }

    private static void flushPending() {
        flushPendingPhase(EntityPipeline.FLUSH_ALL);
    }

    private static void flushPendingPhase(int flushMode) {
        // Strict layered flush order inside a shared flush group so consecutive
        // materials sharing the same ExtendedShader coalesce per-flush uniforms:
        // 1. Vanilla ModelPart Layer 0..3 + Overflow
        // 2. Vanilla BakedModel / Item opaque batch
        // 3. External adapter OPAQUE stage
        // 4. Vanilla ModelPart Effect layer (glint, eyes, decal)
        // 5. External adapter POST_OPAQUE_EFFECT stage
        EntityPipeline.beginFlushGroup(flushMode);
        try {
            VanillaModelPipeline.flushOpaqueAndOverflow();
            BakedModelPipeline.flushPending();
            TangyuanEngine.dispatchFlushStage(FlushStage.OPAQUE);
            VanillaModelPipeline.flushEffects();
            TangyuanEngine.dispatchFlushStage(FlushStage.POST_OPAQUE_EFFECT);
        } finally {
            EntityPipeline.endFlushGroup();
        }
    }

    public static void onReset() {
        if (!RenderSystem.isOnRenderThread()) {
            Minecraft mc = Minecraft.m_91087_();
            if (mc != null) {
                RenderSystem.recordRenderCall(TangyuanWorldContext::onReset);
            }
            return;
        }
        clearConsumerCache();
        IrisBridge.clearTranslucentRenderTypeCache();
        HiZVisibility.close();
        HiZPyramid.close();
        worldRenderDepth = 0;
        currentPassKind = PassKind.NONE;
        frameShaderPackActive = false;
        frameShaderInstancingActive = false;
        frameSeparateEntityDraws = false;
        inShadowPassScope = false;
        savedMainBufferSource = null;
        hasWorldProjection = false;
        hasWorldFrustum = false;
        mainBufferSource = null;
    }
}
