package tangyuan.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.ProgramManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import java.util.List;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL43C;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.RenderPass;
import tangyuan.core.ResourceBudget;
import tangyuan.mixin.ShaderInstanceAccessor;

/**
 * Oculus / Iris GL 4.3 hardware-instanced resident backend for BOTH Main G-Buffer and
 * Shadow Pass rendering (Complementary, BSL, and standard Iris shaderpacks).
 *
 * Features:
 * - ExtendedShader resident state retention (Iris Fast-Bind, 0.20.0): across consecutive
 *   MAIN_TARGET materials sharing the same ExtendedShader within one flush group, keeps the
 *   G-Buffer/Shadow FBO, ProgramSamplers (including live PBR normal/specular listeners), and
 *   blend overrides resident — bypassing redundant ExtendedShader.apply()/clear(), FBO switches,
 *   15+ sampler re-binds, and CustomUniforms re-evaluation while updating only units 0/1/2 and
 *   dynamic per-draw uniforms directly.
 * - Unregisters ProgramUniforms listeners immediately after ExtendedShader.apply() so RenderType
 *   clear/setup state changes between draws never emit glUniform calls onto the wrong program.
 * - Tracks BlendModeStorage lock/deferred state, IrisRenderingPipeline.isBeforeTranslucent,
 *   shadow pass state, and Oculus PipelineManager identity + version counter for 100% visual
 *   fidelity and crash-free shaderpack switching.
 */
public final class IrisResidentBackend implements ResidentBackend {
    private static final String[] SAMPLERS = {
            "Sampler0", "Sampler1", "Sampler2", "Sampler3", "Sampler4", "Sampler5",
            "Sampler6", "Sampler7", "Sampler8", "Sampler9", "Sampler10", "Sampler11"
    };
    private static final Matrix4f IDENTITY = new Matrix4f();

    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile boolean shadowPassEnabled = true;
    private static volatile boolean shadowOverrideActive;
    private static volatile boolean fastBindEnabled = true;
    private static volatile boolean fastBindOverrideActive;
    private static volatile IrisResidentBackend primaryInstance;

    public record Snapshot(
            boolean enabled,
            boolean shadowEnabled,
            boolean fastBindEnabled,
            boolean shaderPackInUse,
            boolean latched,
            int variants,
            long draws,
            long shadowDraws,
            long fastUniformHits,
            long residentFastBindHits,
            long instances,
            long commands,
            long perProgramFallbacks,
            long vramBytes,
            long errors
    ) {}

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.shaderInstancingEnabled();
        }
        if (!shadowOverrideActive) {
            shadowPassEnabled = Settings.shaderShadowInstancingEnabled();
        }
        if (!fastBindOverrideActive) {
            fastBindEnabled = Settings.shaderFastBindEnabled();
        }
        return enabled;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static boolean isShadowPassConfigured() {
        return shadowPassEnabled;
    }

    public static boolean isShadowPassEnabled() {
        return enabled && shadowPassEnabled;
    }

    public static boolean isFastBindConfigured() {
        return fastBindEnabled;
    }

    public static boolean isFastBindEnabled() {
        return enabled && fastBindEnabled && IrisBridge.hasFastBindSupport();
    }

    public static boolean setRuntimeEnabled(boolean on) {
        overrideActive = true;
        enabled = on;
        try {
            Settings.SHADER_INSTANCING.set(on);
        } catch (Throwable ignored) {
        }
        IrisResidentBackend inst = primaryInstance;
        boolean cleared = false;
        if (inst != null) {
            if (on && inst.fatalDisabled) {
                inst.fatalDisabled = false;
                cleared = true;
            }
            if (!on && RenderSystem.isOnRenderThread()) {
                inst.releaseResidentShader();
                inst.gpu.close();
                inst.rejectedPrograms.clear();
            }
        }
        return cleared;
    }

    public static void setRuntimeShadowEnabled(boolean on) {
        shadowOverrideActive = true;
        shadowPassEnabled = on;
        try {
            Settings.SHADER_SHADOW_INSTANCING.set(on);
        } catch (Throwable ignored) {
        }
    }

    public static void setRuntimeFastBindEnabled(boolean on) {
        fastBindOverrideActive = true;
        fastBindEnabled = on;
        try {
            Settings.SHADER_FAST_BIND.set(on);
        } catch (Throwable ignored) {
        }
        IrisResidentBackend inst = primaryInstance;
        if (inst != null && !on && RenderSystem.isOnRenderThread()) {
            inst.releaseResidentShader();
        }
    }

    public static void resetCountersAndLatch() {
        IrisResidentBackend inst = primaryInstance;
        if (inst != null) {
            inst.fatalDisabled = false;
            inst.liveDraws = 0L;
            inst.liveShadowDraws = 0L;
            inst.liveFastUniformHits = 0L;
            inst.liveResidentFastBindHits = 0L;
            inst.liveInstances = 0L;
            inst.liveCommands = 0L;
            inst.liveErrors = 0L;
            inst.perProgramFallbackCount = 0L;
            if (RenderSystem.isOnRenderThread()) {
                inst.releaseResidentShader();
                inst.rejectedPrograms.clear();
            }
        }
    }

    public static void beginWindow() {
        IrisResidentBackend inst = primaryInstance;
        if (inst != null) {
            inst.winDraws = 0L;
            inst.winShadowDraws = 0L;
            inst.winFastUniformHits = 0L;
            inst.winResidentFastBindHits = 0L;
            inst.winInstances = 0L;
            inst.winCommands = 0L;
            inst.winPerProgramFallbacks = 0L;
            inst.winErrors = 0L;
        }
    }

    public static Snapshot snapshot() {
        IrisResidentBackend inst = primaryInstance;
        if (inst == null) {
            return new Snapshot(enabled, shadowPassEnabled, isFastBindEnabled(), IrisBridge.isShaderPackInUse(),
                    false, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
        }
        return new Snapshot(
                enabled,
                shadowPassEnabled,
                isFastBindEnabled(),
                IrisBridge.isShaderPackInUse(),
                inst.fatalDisabled,
                inst.gpu.variantCount(),
                inst.winDraws,
                inst.winShadowDraws,
                inst.winFastUniformHits,
                inst.winResidentFastBindHits,
                inst.winInstances,
                inst.winCommands,
                inst.winPerProgramFallbacks,
                inst.gpu.vramBytes(),
                inst.winErrors
        );
    }

    public static long liveDraws() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null ? inst.liveDraws : 0L;
    }

    public static long liveShadowDraws() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null ? inst.liveShadowDraws : 0L;
    }

    public static long liveFastUniformHits() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null ? inst.liveFastUniformHits : 0L;
    }

    public static long liveResidentFastBindHits() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null ? inst.liveResidentFastBindHits : 0L;
    }

    public static int liveVariantCount() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null ? inst.gpu.variantCount() : 0;
    }

    public static long liveFallbacks() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null ? inst.perProgramFallbackCount : 0L;
    }

    public static boolean isPrimaryLatched() {
        IrisResidentBackend inst = primaryInstance;
        return inst != null && inst.fatalDisabled;
    }

    private final Matrix4f proj = new Matrix4f();
    private final IrisResident gpu = new IrisResident(msg -> Tangyuan.LOG.warn(msg), msg -> Tangyuan.LOG.info(msg), StageBridge::attach);
    private final VanillaResidentBackend.RejectedProgramSet rejectedPrograms = new VanillaResidentBackend.RejectedProgramSet();
    private Object lastPipeline;
    private int lastPipelineVersion = -1;
    private int flushDepth;
    private long flushEpoch = 1L;
    private ShaderInstance lastPreparedShader;
    private long lastPreparedEpoch;

    // ExtendedShader resident state retention within an active flush group
    private ShaderInstance residentShader;
    private boolean residentShadowPass;
    private boolean residentBeforeTranslucent;
    private boolean residentBlendLocked;
    private long residentBlendKey;
    private int residentGroupKey;

    // Fog baseline captured on Draw #1 of a flush so FogMode.OFF shaders stay untouched when fog is unchanged
    private float flushFogStart;
    private float flushFogEnd;
    private int flushFogShape;
    private float flushFogR, flushFogG, flushFogB, flushFogA;
    private boolean curDrawFogChanged;

    private volatile boolean fatalDisabled;
    private boolean notified;

    private volatile long liveDraws;
    private volatile long liveShadowDraws;
    private volatile long liveFastUniformHits;
    private volatile long liveResidentFastBindHits;
    private volatile long liveInstances;
    private volatile long liveCommands;
    private volatile long liveErrors;
    private volatile long perProgramFallbackCount;

    private volatile long winDraws;
    private volatile long winShadowDraws;
    private volatile long winFastUniformHits;
    private volatile long winResidentFastBindHits;
    private volatile long winInstances;
    private volatile long winCommands;
    private volatile long winPerProgramFallbacks;
    private volatile long winErrors;

    private final IrisVariant.DynamicUniformProvider dynamicProvider = new IrisVariant.DynamicUniformProvider() {
        @Override
        public boolean fogChanged() {
            return curDrawFogChanged;
        }

        @Override
        public void uploadTextureMat(int loc, float[] mat4Tmp) {
            RenderSystem.getTextureMatrix().get(mat4Tmp);
            GL43C.glUniformMatrix4fv(loc, false, mat4Tmp);
        }

        @Override
        public void uploadColorModulator(int loc) {
            float[] c = RenderSystem.getShaderColor();
            GL43C.glUniform4f(loc, c[0], c[1], c[2], c[3]);
        }

        @Override
        public void uploadGlintAlpha(int loc) {
            GL43C.glUniform1f(loc, RenderSystem.getShaderGlintAlpha());
        }

        @Override
        public void uploadFogStart(int loc) {
            GL43C.glUniform1f(loc, RenderSystem.getShaderFogStart());
        }

        @Override
        public void uploadFogEnd(int loc) {
            GL43C.glUniform1f(loc, RenderSystem.getShaderFogEnd());
        }

        @Override
        public void uploadFogColor(int loc) {
            float[] c = RenderSystem.getShaderFogColor();
            GL43C.glUniform4f(loc, c[0], c[1], c[2], c[3]);
        }

        @Override
        public void uploadFogColor3(int loc) {
            float[] c = RenderSystem.getShaderFogColor();
            GL43C.glUniform3f(loc, c[0], c[1], c[2]);
        }

        @Override
        public void uploadFogShape(int loc) {
            var shape = RenderSystem.getShaderFogShape();
            GL43C.glUniform1i(loc, shape != null ? shape.m_202324_() : 0);
        }

        @Override
        public void uploadGtextureSize(int loc, int[] iTmp) {
            IrisBridge.readTextureSize(RenderSystem.getShaderTexture(0), iTmp);
            GL43C.glUniform2i(loc, iTmp[0], iTmp[1]);
        }

        @Override
        public void uploadAtlasSize(int loc, int[] iTmp) {
            IrisBridge.readAtlasSize(RenderSystem.getShaderTexture(0), iTmp);
            GL43C.glUniform2i(loc, iTmp[0], iTmp[1]);
        }

        @Override
        public void uploadBlendFunc(int loc, int[] iTmp) {
            IrisBridge.readCurrentBlendFunc(iTmp);
            GL43C.glUniform4i(loc, iTmp[0], iTmp[1], iTmp[2], iTmp[3]);
        }

        @Override
        public void uploadRenderStage(int loc) {
            GL43C.glUniform1i(loc, IrisBridge.currentRenderStage());
        }

        @Override
        public void uploadEntityId(int loc) {
            GL43C.glUniform1i(loc, IrisBridge.currentEntityId());
        }

        @Override
        public void uploadBlockEntityId(int loc) {
            GL43C.glUniform1i(loc, IrisBridge.currentBlockEntityId());
        }

        @Override
        public void uploadItemId(int loc) {
            GL43C.glUniform1i(loc, IrisBridge.currentRenderedItemId());
        }
    };

    IrisResidentBackend() {
        primaryInstance = this;
    }

    boolean isFatalDisabled() {
        return fatalDisabled;
    }

    private void bumpFlushEpoch() {
        flushEpoch++;
        if (flushEpoch == 0L) flushEpoch = 1L;
        lastPreparedShader = null;
    }

    private void snapshotFogBaseline() {
        flushFogStart = RenderSystem.getShaderFogStart();
        flushFogEnd = RenderSystem.getShaderFogEnd();
        var shape = RenderSystem.getShaderFogShape();
        flushFogShape = shape != null ? shape.m_202324_() : 0;
        float[] c = RenderSystem.getShaderFogColor();
        flushFogR = c[0];
        flushFogG = c[1];
        flushFogB = c[2];
        flushFogA = c[3];
        curDrawFogChanged = false;
    }

    private boolean checkFogChangedFromBaseline() {
        if (RenderSystem.getShaderFogStart() != flushFogStart
                || RenderSystem.getShaderFogEnd() != flushFogEnd) {
            return true;
        }
        var shape = RenderSystem.getShaderFogShape();
        int sh = shape != null ? shape.m_202324_() : 0;
        if (sh != flushFogShape) return true;
        float[] c = RenderSystem.getShaderFogColor();
        return c[0] != flushFogR || c[1] != flushFogG || c[2] != flushFogB || c[3] != flushFogA;
    }

    void releaseResidentShader() {
        ShaderInstance prev = residentShader;
        residentShader = null;
        residentShadowPass = false;
        residentBeforeTranslucent = false;
        residentBlendLocked = false;
        residentBlendKey = 0L;
        residentGroupKey = 0;
        if (prev != null) {
            try {
                prev.m_173362_();
            } finally {
                ProgramManager.m_85578_(0);
                ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
                ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
            }
        }
    }

    int residentGroupKey() {
        return residentShader != null ? residentGroupKey : 0;
    }

    @Override
    public void releaseResident() {
        releaseResidentShader();
    }

    private void syncPipelineGeneration() {
        Object curPipe = IrisBridge.currentPipeline();
        int curVer = IrisBridge.currentPipelineVersion();
        if (curPipe != lastPipeline || curVer != lastPipelineVersion) {
            releaseResidentShader();
            if (gpu.retainedBytes() > 0 || gpu.variantCount() > 0) {
                Tangyuan.LOG.info("[Tangyuan/Iris] Pipeline changed (ver {} -> {}), clearing {} cached variants",
                        lastPipelineVersion, curVer, gpu.variantCount());
                gpu.close();
            }
            if (rejectedPrograms.size() > 0) {
                rejectedPrograms.clear();
            }
            IrisBridge.clearTranslucentRenderTypeCache();
            lastPipeline = curPipe;
            lastPipelineVersion = curVer;
            bumpFlushEpoch();
            notified = false;
        }
    }

    private static boolean shadowAllowedNow() {
        if (!IrisBridge.isShadowPassActive()) return true;
        return shadowPassEnabled && TangyuanWorldContext.isInShadowPassScope();
    }

    @Override
    public String name() {
        return "IrisResident";
    }

    @Override
    public boolean isAvailable(int residentBytes) {
        syncFromConfigIfNotOverridden();
        syncPipelineGeneration();
        var mode = Settings.BACKEND.get();
        boolean ok = enabled
                && mode != Settings.Backend.CPU_BATCH
                && !fatalDisabled
                && residentBytes > 0
                && GlCapabilitiesGuard.isSupported()
                && IrisBridge.isShaderPackInUse()
                && shadowAllowedNow();
        if (!ok && !IrisBridge.isShaderPackInUse()) {
            releaseResidentShader();
            if (gpu.retainedBytes() > 0 || gpu.variantCount() > 0) gpu.close();
            if (rejectedPrograms.size() > 0) rejectedPrograms.clear();
            notified = false;
        }
        if (ok && !notified) {
            Tangyuan.LOG.info("[Tangyuan] backend={} active for Oculus/Iris shaderpack (shadowPass={}, fastBind={}, separateEntityDraws={}) budgetBytes={}",
                    name(), shadowPassEnabled, isFastBindEnabled(), IrisBridge.shouldSeparateEntityDraws(), residentBytes);
            notified = true;
        }
        return ok;
    }

    @Override
    public void setProjection(Matrix4f projection) {
        if (!proj.equals(projection)) {
            releaseResidentShader();
            proj.set(projection);
            bumpFlushEpoch();
        }
    }

    @Override
    public void beginFlush() {
        if (flushDepth == 0) {
            releaseResidentShader();
            bumpFlushEpoch();
        }
        flushDepth++;
    }

    @Override
    public void endFlush() {
        if (flushDepth > 0) {
            flushDepth--;
            if (flushDepth == 0) {
                releaseResidentShader();
                lastPreparedShader = null;
            }
        }
    }

    @Override
    public boolean tryDraw(
            RenderType rt,
            ShaderInstance shader,
            List<RenderPass.Part> visible,
            boolean transformNormal,
            boolean rigged,
            int residentBytes,
            RenderPass.Stats stats
    ) {
        if (fatalDisabled || !enabled || shader == null || !shadowAllowedNow()) {
            releaseResidentShader();
            return false;
        }
        syncPipelineGeneration();
        int programId = shader.m_108943_();
        if (programId == 0) {
            releaseResidentShader();
            stats.shaderRejects++;
            return false;
        }
        if (rejectedPrograms.contains(programId)) {
            releaseResidentShader();
            stats.shaderRejects++;
            perProgramFallbackCount++;
            winPerProgramFallbacks++;
            return false;
        }
        if (IrisBridge.hasExtraStages(shader)) {
            releaseResidentShader();
            if (rejectedPrograms.add(programId)) {
                Tangyuan.LOG.info("[Tangyuan/Iris] Per-shader fallback (geometry/tessellation stage): program={} name={}",
                        programId, shader.m_173365_());
            }
            stats.shaderRejects++;
            perProgramFallbackCount++;
            winPerProgramFallbacks++;
            return false;
        }

        boolean inFlush = flushDepth > 0;
        long activeEpoch = inFlush ? flushEpoch : 0L;
        boolean isExt = IrisBridge.isExtendedShader(shader);
        boolean isShadow = IrisBridge.isShadowPassActive();
        boolean curBeforeTranslucent = IrisBridge.isBeforeTranslucent();
        boolean fastEligible = inFlush && isExt && fastBindEnabled && IrisBridge.hasFastBindSupport()
                && IrisBridge.isMainOutputTarget(rt)
                && !IrisBridge.isIntensitySwizzle(shader)
                && !IrisBridge.hasActiveImages(shader);

        boolean residentHit = false;
        if (residentShader == shader && fastEligible
                && isShadow == residentShadowPass
                && curBeforeTranslucent == residentBeforeTranslucent) {
            if (!residentBlendLocked
                    || (IrisBridge.isBlendLocked() && IrisBridge.deferredBlendKey() == residentBlendKey)) {
                residentHit = true;
            }
        }

        if (residentHit) {
            // Resident Fast-Bind HIT: G-Buffer/Shadow FBO, ProgramSamplers (including live PBR
            // normal/specular listeners), and blend overrides remain resident from Draw #1!
            // Bind only units 0/1/2 and upload dynamic per-draw uniforms directly.
            boolean ok = false;
            try {
                IrisBridge.bindShaderTextures012();
                BufferUploader.m_231208_();
                curDrawFogChanged = checkFogChangedFromBaseline();

                long priorDraws = stats.draws;
                long priorFast = stats.fastBindHits;
                long priorInst = stats.instances;
                long priorCmds = stats.commands;
                long priorRejects = stats.shaderRejects;
                try {
                    if (tangyuan.profile.FrameDiag.isActive() && !isShadow) {
                        logDiagDraw(shader, programId, isExt, true, rt, visible, curBeforeTranslucent);
                    }
                    ok = rigged
                            ? gpu.drawRigged(shader, programId, visible, transformNormal, residentBytes, activeEpoch, dynamicProvider, stats)
                            : gpu.draw(shader, programId, visible, transformNormal, residentBytes, proj, isShadow, activeEpoch, dynamicProvider, stats);
                    if (ok) {
                        long dDraws = stats.draws - priorDraws;
                        long dFast = stats.fastBindHits - priorFast;
                        long dInst = stats.instances - priorInst;
                        long dCmds = stats.commands - priorCmds;
                        liveDraws += dDraws;
                        liveFastUniformHits += dFast;
                        liveResidentFastBindHits += dDraws;
                        liveInstances += dInst;
                        liveCommands += dCmds;
                        winDraws += dDraws;
                        winFastUniformHits += dFast;
                        winResidentFastBindHits += dDraws;
                        winInstances += dInst;
                        winCommands += dCmds;
                        if (isShadow) {
                            liveShadowDraws += dDraws;
                            winShadowDraws += dDraws;
                        }
                    } else if (stats.shaderRejects > priorRejects) {
                        if (rejectedPrograms.add(programId)) {
                            Tangyuan.LOG.info("[Tangyuan/Iris] Per-shader Variant rejected: program={} name={} (falling back this shader only)",
                                    programId, shader.m_173365_());
                        }
                        perProgramFallbackCount++;
                        winPerProgramFallbacks++;
                    }
                    return ok;
                } catch (RuntimeException | LinkageError ex) {
                    fatalDisabled = true;
                    liveErrors++;
                    winErrors++;
                    Tangyuan.LOG.error("[Tangyuan/Iris] IrisResidentBackend disabled until reload", ex);
                    if (stats.draws != priorDraws) throw ex;
                    stats.errors++;
                    return false;
                }
            } finally {
                GlStateManager._glBindVertexArray(0);
                BufferUploader.m_231208_();
                if (!ok) {
                    releaseResidentShader();
                }
            }
        }

        // Resident miss / shader switch / non-MAIN_TARGET / blend state change:
        // Tear down any previously resident ExtendedShader before applying the new one.
        if (residentShader != null) {
            releaseResidentShader();
        }

        boolean sameShaderInFlush = inFlush && lastPreparedShader == shader && lastPreparedEpoch == flushEpoch;
        boolean appliedShader = false;
        boolean keptResident = false;
        try {
            // ExtendedShader.apply() binds units 0/1/2 directly from RenderSystem.getShaderTexture(0..2)
            // and ignores ShaderInstance.samplerMap; only populate samplerMap for non-ExtendedShader.
            if (!isExt) {
                for (int k = 0; k < 12; ++k) {
                    shader.m_173350_(SAMPLERS[k], RenderSystem.getShaderTexture(k));
                }
            }
            if (!sameShaderInFlush) {
                if (shader.f_173309_ != null) shader.f_173309_.m_5679_(proj);
                if (shader.f_200956_ != null) shader.f_200956_.m_200759_(RenderSystem.getInverseViewRotationMatrix());
                if (shader.f_173315_ != null) shader.f_173315_.m_5985_(RenderSystem.getShaderFogStart());
                if (shader.f_173316_ != null) shader.f_173316_.m_5985_(RenderSystem.getShaderFogEnd());
                if (shader.f_173317_ != null) shader.f_173317_.m_5941_(RenderSystem.getShaderFogColor());
                if (shader.f_202432_ != null) shader.f_202432_.m_142617_(RenderSystem.getShaderFogShape().m_202324_());
                RenderSystem.setupShaderLights(shader);
                if (shader.f_173308_ != null) shader.f_173308_.m_5679_(IDENTITY);
                if (inFlush) {
                    lastPreparedShader = shader;
                    lastPreparedEpoch = flushEpoch;
                }
            }
            if (shader.f_173310_ != null) shader.f_173310_.m_5679_(RenderSystem.getTextureMatrix());
            if (shader.f_173312_ != null) shader.f_173312_.m_5941_(RenderSystem.getShaderColor());
            if (shader.f_267422_ != null) shader.f_267422_.m_5985_(RenderSystem.getShaderGlintAlpha());

            // ExtendedShader.apply() binds G-Buffer/Shadow FBO, MRT blend overrides, ProgramSamplers
            // (including PBR normals/specular), ProgramImages, ProgramUniforms, and CustomUniforms.
            shader.m_173363_();
            appliedShader = true;
            BufferUploader.m_231208_();
            stats.fullApplyCalls++;
            snapshotFogBaseline();

            long priorDraws = stats.draws;
            long priorFast = stats.fastBindHits;
            long priorInst = stats.instances;
            long priorCmds = stats.commands;
            long priorRejects = stats.shaderRejects;
            try {
                if (tangyuan.profile.FrameDiag.isActive() && !isShadow) {
                    logDiagDraw(shader, programId, isExt, false, rt, visible, curBeforeTranslucent);
                }
                boolean ok = rigged
                        ? gpu.drawRigged(shader, programId, visible, transformNormal, residentBytes, activeEpoch, dynamicProvider, stats)
                        : gpu.draw(shader, programId, visible, transformNormal, residentBytes, proj, isShadow, activeEpoch, dynamicProvider, stats);
                if (ok) {
                    long dDraws = stats.draws - priorDraws;
                    long dFast = stats.fastBindHits - priorFast;
                    long dInst = stats.instances - priorInst;
                    long dCmds = stats.commands - priorCmds;
                    liveDraws += dDraws;
                    liveFastUniformHits += dFast;
                    liveInstances += dInst;
                    liveCommands += dCmds;
                    winDraws += dDraws;
                    winFastUniformHits += dFast;
                    winInstances += dInst;
                    winCommands += dCmds;
                    if (isShadow) {
                        liveShadowDraws += dDraws;
                        winShadowDraws += dDraws;
                    }
                    if (fastEligible) {
                        // Unregister ProgramUniforms listeners while keeping ProgramSamplers, FBO,
                        // and blend overrides resident for consecutive draws of this ExtendedShader.
                        IrisBridge.clearActiveProgramUniforms();
                        residentShader = shader;
                        residentShadowPass = isShadow;
                        residentBeforeTranslucent = curBeforeTranslucent;
                        residentBlendLocked = IrisBridge.isBlendLocked();
                        residentBlendKey = residentBlendLocked ? IrisBridge.deferredBlendKey() : 0L;
                        residentGroupKey = IrisBridge.renderTypeGroupKey(rt);
                        keptResident = true;
                    }
                } else if (stats.shaderRejects > priorRejects) {
                    if (rejectedPrograms.add(programId)) {
                        Tangyuan.LOG.info("[Tangyuan/Iris] Per-shader Variant rejected: program={} name={} (falling back this shader only)",
                                programId, shader.m_173365_());
                    }
                    perProgramFallbackCount++;
                    winPerProgramFallbacks++;
                }
                return ok;
            } catch (RuntimeException | LinkageError ex) {
                fatalDisabled = true;
                liveErrors++;
                winErrors++;
                Tangyuan.LOG.error("[Tangyuan/Iris] IrisResidentBackend disabled until reload", ex);
                if (stats.draws != priorDraws) throw ex;
                stats.errors++;
                return false;
            }
        } finally {
            GlStateManager._glBindVertexArray(0);
            BufferUploader.m_231208_();
            if (!keptResident) {
                if (appliedShader) {
                    shader.m_173362_();
                }
                ProgramManager.m_85578_(0);
                ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
                ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
            }
        }
    }

    @Override
    public boolean tryDrawKinetic(
            RenderType rt,
            ShaderInstance shader,
            List<RenderPass.KineticSubmission> items,
            boolean transformNormal,
            int residentBytes,
            RenderPass.Stats stats
    ) {
        if (fatalDisabled || !enabled || shader == null || !shadowAllowedNow()) {
            releaseResidentShader();
            return false;
        }
        syncPipelineGeneration();
        int programId = shader.m_108943_();
        if (programId == 0) {
            releaseResidentShader();
            stats.shaderRejects++;
            return false;
        }
        if (rejectedPrograms.contains(programId)) {
            releaseResidentShader();
            stats.shaderRejects++;
            perProgramFallbackCount++;
            winPerProgramFallbacks++;
            return false;
        }
        if (IrisBridge.hasExtraStages(shader)) {
            releaseResidentShader();
            if (rejectedPrograms.add(programId)) {
                Tangyuan.LOG.info("[Tangyuan/Iris] Per-shader fallback (geometry/tessellation stage): program={} name={}",
                        programId, shader.m_173365_());
            }
            stats.shaderRejects++;
            perProgramFallbackCount++;
            winPerProgramFallbacks++;
            return false;
        }
        boolean inFlush = flushDepth > 0;
        long activeEpoch = inFlush ? flushEpoch : 0L;
        boolean isExt = IrisBridge.isExtendedShader(shader);
        boolean isShadow = IrisBridge.isShadowPassActive();
        boolean curBeforeTranslucent = IrisBridge.isBeforeTranslucent();
        boolean fastEligible = inFlush && isExt && fastBindEnabled && IrisBridge.hasFastBindSupport()
                && IrisBridge.isMainOutputTarget(rt)
                && !IrisBridge.isIntensitySwizzle(shader)
                && !IrisBridge.hasActiveImages(shader);
        boolean residentHit = residentShader == shader && fastEligible
                && isShadow == residentShadowPass
                && curBeforeTranslucent == residentBeforeTranslucent
                && (!residentBlendLocked || (IrisBridge.isBlendLocked() && IrisBridge.deferredBlendKey() == residentBlendKey));

        if (!residentHit && residentShader != null) {
            releaseResidentShader();
        }
        boolean appliedShader = false;
        boolean keptResident = false;
        boolean ok = false;
        try {
            if (residentHit) {
                IrisBridge.bindShaderTextures012();
                BufferUploader.m_231208_();
                curDrawFogChanged = checkFogChangedFromBaseline();
            } else {
                if (!isExt) {
                    for (int k = 0; k < 12; ++k) {
                        shader.m_173350_(SAMPLERS[k], RenderSystem.getShaderTexture(k));
                    }
                }
                boolean sameShaderInFlush = inFlush && lastPreparedShader == shader && lastPreparedEpoch == flushEpoch;
                if (!sameShaderInFlush) {
                    if (shader.f_173309_ != null) shader.f_173309_.m_5679_(proj);
                    if (shader.f_200956_ != null) shader.f_200956_.m_200759_(RenderSystem.getInverseViewRotationMatrix());
                    if (shader.f_173315_ != null) shader.f_173315_.m_5985_(RenderSystem.getShaderFogStart());
                    if (shader.f_173316_ != null) shader.f_173316_.m_5985_(RenderSystem.getShaderFogEnd());
                    if (shader.f_173317_ != null) shader.f_173317_.m_5941_(RenderSystem.getShaderFogColor());
                    if (shader.f_202432_ != null) shader.f_202432_.m_142617_(RenderSystem.getShaderFogShape().m_202324_());
                    RenderSystem.setupShaderLights(shader);
                    if (shader.f_173308_ != null) shader.f_173308_.m_5679_(IDENTITY);
                    if (inFlush) {
                        lastPreparedShader = shader;
                        lastPreparedEpoch = flushEpoch;
                    }
                }
                if (shader.f_173310_ != null) shader.f_173310_.m_5679_(RenderSystem.getTextureMatrix());
                if (shader.f_173312_ != null) shader.f_173312_.m_5941_(RenderSystem.getShaderColor());
                if (shader.f_267422_ != null) shader.f_267422_.m_5985_(RenderSystem.getShaderGlintAlpha());
                shader.m_173363_();
                appliedShader = true;
                BufferUploader.m_231208_();
                stats.fullApplyCalls++;
                snapshotFogBaseline();
            }

            long priorDraws = stats.draws;
            long priorFast = stats.fastBindHits;
            long priorInst = stats.instances;
            long priorCmds = stats.commands;
            long priorRejects = stats.shaderRejects;
            try {
                ok = gpu.drawKinetic(shader, programId, items, transformNormal, residentBytes, activeEpoch, dynamicProvider, stats);
                if (ok) {
                    long dDraws = stats.draws - priorDraws;
                    long dFast = stats.fastBindHits - priorFast;
                    long dInst = stats.instances - priorInst;
                    long dCmds = stats.commands - priorCmds;
                    liveDraws += dDraws;
                    liveFastUniformHits += dFast;
                    if (residentHit) {
                        liveResidentFastBindHits += dDraws;
                        winResidentFastBindHits += dDraws;
                    }
                    liveInstances += dInst;
                    liveCommands += dCmds;
                    winDraws += dDraws;
                    winFastUniformHits += dFast;
                    winInstances += dInst;
                    winCommands += dCmds;
                    if (isShadow) {
                        liveShadowDraws += dDraws;
                        winShadowDraws += dDraws;
                    }
                    if (fastEligible) {
                        if (!residentHit) {
                            IrisBridge.clearActiveProgramUniforms();
                            residentShader = shader;
                            residentShadowPass = isShadow;
                            residentBeforeTranslucent = curBeforeTranslucent;
                            residentBlendLocked = IrisBridge.isBlendLocked();
                            residentBlendKey = residentBlendLocked ? IrisBridge.deferredBlendKey() : 0L;
                            residentGroupKey = IrisBridge.renderTypeGroupKey(rt);
                        }
                        keptResident = true;
                    }
                } else if (stats.shaderRejects > priorRejects) {
                    if (rejectedPrograms.add(programId)) {
                        Tangyuan.LOG.info("[Tangyuan/Iris] Per-shader Variant rejected (kinetic): program={} name={} (falling back this shader only)",
                                programId, shader.m_173365_());
                    }
                    perProgramFallbackCount++;
                    winPerProgramFallbacks++;
                }
                return ok;
            } catch (RuntimeException | LinkageError ex) {
                fatalDisabled = true;
                liveErrors++;
                winErrors++;
                Tangyuan.LOG.error("[Tangyuan/Iris] IrisResidentBackend disabled until reload (kinetic)", ex);
                if (stats.draws != priorDraws) throw ex;
                stats.errors++;
                return false;
            }
        } finally {
            GlStateManager._glBindVertexArray(0);
            BufferUploader.m_231208_();
            if (!keptResident) {
                if (residentHit) {
                    releaseResidentShader();
                } else {
                    if (appliedShader) shader.m_173362_();
                    ProgramManager.m_85578_(0);
                    ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
                    ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
                }
            }
        }
    }

    private static void logDiagDraw(
            ShaderInstance shader,
            int programId,
            boolean isExt,
            boolean residentHit,
            RenderType rt,
            List<RenderPass.Part> visible,
            boolean curBeforeTranslucent
    ) {
        if (!tangyuan.profile.FrameDiag.isActive()) return;
        int fbo = GL43C.glGetInteger(GL43C.GL_DRAW_FRAMEBUFFER_BINDING);
        boolean blend = GL43C.glIsEnabled(GL43C.GL_BLEND);
        int srcRgb = GL43C.glGetInteger(GL43C.GL_BLEND_SRC_RGB);
        int dstRgb = GL43C.glGetInteger(GL43C.GL_BLEND_DST_RGB);
        int srcA = GL43C.glGetInteger(GL43C.GL_BLEND_SRC_ALPHA);
        int dstA = GL43C.glGetInteger(GL43C.GL_BLEND_DST_ALPHA);
        boolean depthMask = GL43C.glGetBoolean(GL43C.GL_DEPTH_WRITEMASK);
        int depthFunc = GL43C.glGetInteger(GL43C.GL_DEPTH_FUNC);
        boolean cull = GL43C.glIsEnabled(GL43C.GL_CULL_FACE);
        int tex0 = RenderSystem.getShaderTexture(0);
        RenderType inner = IrisBridge.unwrapRenderType(rt);
        String rtName = (inner != null) ? ((tangyuan.mixin.RenderStateShardAccessor) (Object) inner).tangyuan$name() : "null";
        RenderPass.Part p0 = visible.isEmpty() ? null : visible.get(0);
        tangyuan.profile.FrameDiag.recordIrisDraw(
                shader.m_173365_(),
                programId,
                isExt,
                residentHit,
                rt,
                rtName,
                IrisBridge.transparencyTypeName(rt),
                visible.size(),
                fbo,
                blend,
                srcRgb,
                dstRgb,
                srcA,
                dstA,
                depthMask,
                depthFunc,
                cull,
                curBeforeTranslucent,
                p0 != null ? p0.r : 0f,
                p0 != null ? p0.g : 0f,
                p0 != null ? p0.b : 0f,
                p0 != null ? p0.a : 0f,
                p0 != null ? p0.overlay : 0,
                p0 != null ? p0.light : 0,
                tex0
        );
    }

    @Override
    public Resident geometry() {
        return null;
    }

    ResourceBudget irisBudget() {
        return gpu;
    }

    long retainedBytes() {
        return gpu.retainedBytes();
    }

    long usedBytes() {
        return gpu.usedBytes();
    }

    @Override
    public long stagingBytes() {
        return gpu.stagingBytes();
    }

    @Override
    public boolean isStagingManaged() {
        return gpu.isStagingManaged();
    }

    @Override
    public void releaseFrameStaging() {
        gpu.releaseFrameStaging();
    }

    @Override
    public long vramBytes() {
        return gpu.vramBytes();
    }

    @Override
    public long perProgramFallbacks() {
        return perProgramFallbackCount;
    }

    @Override
    public void reset() {
        releaseResidentShader();
        gpu.close();
        rejectedPrograms.clear();
        lastPipeline = null;
        lastPipelineVersion = -1;
        flushDepth = 0;
        bumpFlushEpoch();
        fatalDisabled = false;
        notified = false;
    }
}
