package tangyuan.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.ProgramManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL43C;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.core.RenderPass;
import tangyuan.mixin.ShaderInstanceAccessor;

/**
 * Default OpenGL 4.3 resident GPU backend for vanilla (non-shaderpack) rendering.
 * Features fast-bind shader bypassing, flush-scoped uniform/light coalescing, and
 * per-program granular fallback (rejecting an incompatible shader program only falls
 * back that specific program without disabling GPU instancing for other materials).
 */
final class VanillaResidentBackend implements ResidentBackend {
    private static final int GL_TEXTURE0 = 33984;
    private static final String[] SAMPLERS = {
            "Sampler0", "Sampler1", "Sampler2", "Sampler3", "Sampler4", "Sampler5",
            "Sampler6", "Sampler7", "Sampler8", "Sampler9", "Sampler10", "Sampler11"
    };
    private static final Matrix4f IDENTITY = new Matrix4f();

    private static volatile String[] registeredShaderPrefixes = new String[0];

    static synchronized void registerShaderPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) return;
        String[] cur = registeredShaderPrefixes;
        for (String p : cur) {
            if (p.equals(prefix)) return;
        }
        String[] next = Arrays.copyOf(cur, cur.length + 1);
        next[cur.length] = prefix;
        registeredShaderPrefixes = next;
    }

    private static boolean matchesRegisteredPrefix(String name) {
        String[] prefixes = registeredShaderPrefixes;
        for (int i = 0; i < prefixes.length; i++) {
            if (name.startsWith(prefixes[i])) return true;
        }
        return false;
    }

    static boolean isSupportedShaderName(String name) {
        if (name == null) return false;
        return name.startsWith("rendertype_entity_")
                || name.startsWith("minecraft:rendertype_entity_")
                || name.equals("rendertype_armor_cutout_no_cull")
                || name.equals("minecraft:rendertype_armor_cutout_no_cull")
                || name.equals("rendertype_armor_entity_glint")
                || name.equals("minecraft:rendertype_armor_entity_glint")
                || name.equals("rendertype_armor_glint")
                || name.equals("minecraft:rendertype_armor_glint")
                || name.equals("rendertype_eyes")
                || name.equals("minecraft:rendertype_eyes")
                || name.equals("rendertype_item_entity_translucent_cull")
                || name.equals("minecraft:rendertype_item_entity_translucent_cull")
                || matchesRegisteredPrefix(name);
    }

    /** Zero-boxing per-program rejection set (render-thread owned, cleared on reload). */
    static final class RejectedProgramSet {
        private int[] keys = new int[16];
        private int count;

        boolean contains(int programId) {
            for (int i = 0; i < count; i++) {
                if (keys[i] == programId) return true;
            }
            return false;
        }

        boolean add(int programId) {
            if (contains(programId)) return false;
            if (count == keys.length) {
                keys = Arrays.copyOf(keys, keys.length << 1);
            }
            keys[count++] = programId;
            return true;
        }

        int size() {
            return count;
        }

        void clear() {
            count = 0;
        }
    }

    private final Matrix4f proj = new Matrix4f();
    private final Resident gpu = new Resident(msg -> Tangyuan.LOG.warn(msg), msg -> Tangyuan.LOG.info(msg), StageBridge::attach);
    private final RejectedProgramSet rejectedPrograms = new RejectedProgramSet();
    private long flushEpoch = 1L;
    private int flushDepth;
    private ShaderInstance lastLightShader;
    private long lastLightEpoch;
    private ShaderInstance activeShader;
    private boolean fatalDisabled;
    private boolean notified;
    private volatile long perProgramFallbackCount;

    private final Variant.UniformSource uniformSource = new Variant.UniformSource() {
        @Override
        public float[] colorModulator() {
            return RenderSystem.getShaderColor();
        }

        @Override
        public boolean upload(Variant.Kind kind, int dstLoc, float[] mat4Tmp, float[] mat3Tmp) {
            return uploadUniform(kind, dstLoc, mat4Tmp, mat3Tmp);
        }
    };

    private boolean uploadUniform(Variant.Kind kind, int dstLoc, float[] mat4Tmp, float[] mat3Tmp) {
        switch (kind) {
            case MODEL_VIEW_MAT -> {
                IDENTITY.get(mat4Tmp);
                GL43C.glUniformMatrix4fv(dstLoc, false, mat4Tmp);
                return true;
            }
            case PROJ_MAT -> {
                proj.get(mat4Tmp);
                GL43C.glUniformMatrix4fv(dstLoc, false, mat4Tmp);
                return true;
            }
            case IVIEW_ROT_MAT -> {
                RenderSystem.getInverseViewRotationMatrix().get(mat3Tmp);
                GL43C.glUniformMatrix3fv(dstLoc, false, mat3Tmp);
                return true;
            }
            case TEXTURE_MAT -> {
                RenderSystem.getTextureMatrix().get(mat4Tmp);
                GL43C.glUniformMatrix4fv(dstLoc, false, mat4Tmp);
                return true;
            }
            case COLOR_MODULATOR -> {
                float[] c = RenderSystem.getShaderColor();
                GL43C.glUniform4f(dstLoc, c[0], c[1], c[2], c[3]);
                return true;
            }
            case FOG_START -> {
                GL43C.glUniform1f(dstLoc, RenderSystem.getShaderFogStart());
                return true;
            }
            case FOG_END -> {
                GL43C.glUniform1f(dstLoc, RenderSystem.getShaderFogEnd());
                return true;
            }
            case FOG_COLOR -> {
                float[] c = RenderSystem.getShaderFogColor();
                GL43C.glUniform4f(dstLoc, c[0], c[1], c[2], c[3]);
                return true;
            }
            case FOG_SHAPE -> {
                var shape = RenderSystem.getShaderFogShape();
                GL43C.glUniform1i(dstLoc, shape != null ? shape.m_202324_() : 0);
                return true;
            }
            case GLINT_ALPHA -> {
                GL43C.glUniform1f(dstLoc, RenderSystem.getShaderGlintAlpha());
                return true;
            }
            case LIGHT0 -> {
                ShaderInstance s = activeShader;
                Uniform u = s != null ? s.f_173313_ : null;
                FloatBuffer fb = u != null ? u.m_166761_() : null;
                if (fb == null || fb.capacity() < 3) return false;
                GL43C.glUniform3f(dstLoc, fb.get(0), fb.get(1), fb.get(2));
                return true;
            }
            case LIGHT1 -> {
                ShaderInstance s = activeShader;
                Uniform u = s != null ? s.f_173314_ : null;
                FloatBuffer fb = u != null ? u.m_166761_() : null;
                if (fb == null || fb.capacity() < 3) return false;
                GL43C.glUniform3f(dstLoc, fb.get(0), fb.get(1), fb.get(2));
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    @Override
    public String name() {
        return "VanillaResident";
    }

    @Override
    public boolean isAvailable(int residentBytes) {
        var mode = Settings.BACKEND.get();
        boolean ok = mode != Settings.Backend.CPU_BATCH
                && !fatalDisabled
                && residentBytes > 0
                && GlCapabilitiesGuard.isSupported()
                && !IrisBridge.isShaderPackInUse();
        if (!ok) {
            if (gpu.retainedBytes() > 0) gpu.close();
            if (rejectedPrograms.size() > 0) rejectedPrograms.clear();
        }
        if (!notified) {
            Tangyuan.LOG.info("[Tangyuan] backend={} requested={} resident={} budgetBytes={}", name(), mode, ok, residentBytes);
            notified = true;
        }
        return ok;
    }

    @Override
    public void setProjection(Matrix4f projection) {
        if (!proj.equals(projection)) {
            proj.set(projection);
            flushEpoch++;
            if (flushEpoch == 0L) flushEpoch = 1L;
        }
    }

    @Override
    public void beginFlush() {
        if (flushDepth == 0) {
            flushEpoch++;
            if (flushEpoch == 0L) flushEpoch = 1L;
        }
        flushDepth++;
    }

    @Override
    public void endFlush() {
        if (flushDepth > 0) {
            flushDepth--;
            if (flushDepth == 0) {
                lastLightShader = null;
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
        if (fatalDisabled || shader == null) return false;
        int programId = shader.m_108943_();
        if (programId == 0) {
            stats.shaderRejects++;
            return false;
        }
        if (rejectedPrograms.contains(programId)) {
            stats.shaderRejects++;
            perProgramFallbackCount++;
            return false;
        }
        String name = shader.m_173365_();
        if (!isSupportedShaderName(name)) {
            if (rejectedPrograms.add(programId)) {
                Tangyuan.LOG.info("[Tangyuan] Per-shader fallback: program={} name={} (other materials stay GPU-instanced)",
                        programId, name);
            }
            stats.shaderRejects++;
            perProgramFallbackCount++;
            return false;
        }

        activeShader = shader;
        Variant fastUsed = null;
        int prevActiveTex = 0;
        boolean appliedFullShader = false;
        try {
            // Fast-bind path: bypasses ShaderInstance.apply()/clear() completely once samplers are initialized
            // and the variant has no CUSTOM uniforms.
            Variant fast = gpu.fastVariant(programId, transformNormal, rigged);
            if (fast != null) {
                fastUsed = fast;
                ((ShaderInstanceAccessor) shader).tangyuan$blend().m_85526_();
                if (fast.usesLights && (flushDepth <= 0 || lastLightShader != shader || lastLightEpoch != flushEpoch)) {
                    RenderSystem.setupShaderLights(shader);
                    lastLightShader = shader;
                    lastLightEpoch = flushEpoch;
                }
                prevActiveTex = GlStateManager._getActiveTexture();
                int sc = fast.samplerCount();
                for (int i = 0; i < sc; i++) {
                    GlStateManager._activeTexture(GL_TEXTURE0 + fast.samplerUnit(i));
                    GlStateManager._bindTexture(RenderSystem.getShaderTexture(fast.samplerIndex(i)));
                }
                GlStateManager._activeTexture(prevActiveTex);
                BufferUploader.m_231208_();
                stats.fastBindHits++;
                long activeEpoch = flushDepth > 0 ? flushEpoch : 0L;
                long prior = stats.draws;
                try {
                    return rigged
                            ? gpu.drawRigged(programId, visible, transformNormal, residentBytes, uniformSource, true, activeEpoch, stats)
                            : gpu.draw(programId, visible, transformNormal, residentBytes, uniformSource, true, proj, activeEpoch, stats);
                } catch (RuntimeException | LinkageError ex) {
                    fatalDisabled = true;
                    Tangyuan.LOG.error("Resident backend disabled until reload", ex);
                    if (stats.draws != prior) throw ex;
                    stats.errors++;
                    return false;
                }
            }

            // Full ShaderInstance.apply() first-use path (populates sampler units & verifies Variant)
            for (int k = 0; k < 12; ++k) {
                shader.m_173350_(SAMPLERS[k], RenderSystem.getShaderTexture(k));
            }
            if (shader.f_173309_ != null) shader.f_173309_.m_5679_(proj);
            if (shader.f_173310_ != null) shader.f_173310_.m_5679_(RenderSystem.getTextureMatrix());
            if (shader.f_200956_ != null) shader.f_200956_.m_200759_(RenderSystem.getInverseViewRotationMatrix());
            if (shader.f_173312_ != null) shader.f_173312_.m_5941_(RenderSystem.getShaderColor());
            if (shader.f_173315_ != null) shader.f_173315_.m_5985_(RenderSystem.getShaderFogStart());
            if (shader.f_173316_ != null) shader.f_173316_.m_5985_(RenderSystem.getShaderFogEnd());
            if (shader.f_173317_ != null) shader.f_173317_.m_5941_(RenderSystem.getShaderFogColor());
            if (shader.f_202432_ != null) shader.f_202432_.m_142617_(RenderSystem.getShaderFogShape().m_202324_());
            if (shader.f_267422_ != null) shader.f_267422_.m_5985_(RenderSystem.getShaderGlintAlpha());
            RenderSystem.setupShaderLights(shader);
            if (shader.f_173308_ != null) shader.f_173308_.m_5679_(IDENTITY);

            shader.m_173363_();
            appliedFullShader = true;
            BufferUploader.m_231208_();
            stats.fullApplyCalls++;
            long prior = stats.draws;
            long priorRejects = stats.shaderRejects;
            try {
                boolean ok = rigged
                        ? gpu.drawRigged(programId, visible, transformNormal, residentBytes, uniformSource, true, 0L, stats)
                        : gpu.draw(programId, visible, transformNormal, residentBytes, uniformSource, true, proj, 0L, stats);
                if (!ok && stats.shaderRejects > priorRejects) {
                    if (rejectedPrograms.add(programId)) {
                        Tangyuan.LOG.info("[Tangyuan] Per-shader Variant rejected: program={} name={} (falling back this shader only)",
                                programId, name);
                    }
                    perProgramFallbackCount++;
                }
                return ok;
            } catch (RuntimeException | LinkageError ex) {
                fatalDisabled = true;
                Tangyuan.LOG.error("Resident backend disabled until reload", ex);
                if (stats.draws != prior) throw ex;
                stats.errors++;
                return false;
            }
        } finally {
            activeShader = null;
            GlStateManager._glBindVertexArray(0);
            BufferUploader.m_231208_();
            if (fastUsed != null) {
                int sc = fastUsed.samplerCount();
                for (int i = 0; i < sc; i++) {
                    GlStateManager._activeTexture(GL_TEXTURE0 + fastUsed.samplerUnit(i));
                    GlStateManager._bindTexture(0);
                }
                GlStateManager._activeTexture(prevActiveTex);
                ProgramManager.m_85578_(0);
                ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
                ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
            } else if (appliedFullShader) {
                shader.m_173362_();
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
        if (fatalDisabled || shader == null) return false;
        int programId = shader.m_108943_();
        if (programId == 0 || rejectedPrograms.contains(programId)) {
            stats.shaderRejects++;
            return false;
        }
        String name = shader.m_173365_();
        if (!isSupportedShaderName(name)) {
            rejectedPrograms.add(programId);
            stats.shaderRejects++;
            perProgramFallbackCount++;
            return false;
        }

        activeShader = shader;
        Variant fastUsed = null;
        int prevActiveTex = 0;
        boolean appliedFullShader = false;
        try {
            Variant fast = gpu.fastVariant(programId, transformNormal, false);
            if (fast != null) {
                fastUsed = fast;
                ((ShaderInstanceAccessor) shader).tangyuan$blend().m_85526_();
                if (fast.usesLights && (flushDepth <= 0 || lastLightShader != shader || lastLightEpoch != flushEpoch)) {
                    RenderSystem.setupShaderLights(shader);
                    lastLightShader = shader;
                    lastLightEpoch = flushEpoch;
                }
                prevActiveTex = GlStateManager._getActiveTexture();
                int sc = fast.samplerCount();
                for (int i = 0; i < sc; i++) {
                    GlStateManager._activeTexture(GL_TEXTURE0 + fast.samplerUnit(i));
                    GlStateManager._bindTexture(RenderSystem.getShaderTexture(fast.samplerIndex(i)));
                }
                GlStateManager._activeTexture(prevActiveTex);
                BufferUploader.m_231208_();
                stats.fastBindHits++;
                long activeEpoch = flushDepth > 0 ? flushEpoch : 0L;
                long prior = stats.draws;
                try {
                    return gpu.drawKinetic(programId, items, transformNormal, residentBytes, uniformSource, true, activeEpoch, stats);
                } catch (RuntimeException | LinkageError ex) {
                    fatalDisabled = true;
                    Tangyuan.LOG.error("Resident backend disabled until reload (kinetic)", ex);
                    if (stats.draws != prior) throw ex;
                    stats.errors++;
                    return false;
                }
            }

            for (int k = 0; k < 12; ++k) {
                shader.m_173350_(SAMPLERS[k], RenderSystem.getShaderTexture(k));
            }
            if (shader.f_173309_ != null) shader.f_173309_.m_5679_(proj);
            if (shader.f_173310_ != null) shader.f_173310_.m_5679_(RenderSystem.getTextureMatrix());
            if (shader.f_200956_ != null) shader.f_200956_.m_200759_(RenderSystem.getInverseViewRotationMatrix());
            if (shader.f_173312_ != null) shader.f_173312_.m_5941_(RenderSystem.getShaderColor());
            if (shader.f_173315_ != null) shader.f_173315_.m_5985_(RenderSystem.getShaderFogStart());
            if (shader.f_173316_ != null) shader.f_173316_.m_5985_(RenderSystem.getShaderFogEnd());
            if (shader.f_173317_ != null) shader.f_173317_.m_5941_(RenderSystem.getShaderFogColor());
            if (shader.f_202432_ != null) shader.f_202432_.m_142617_(RenderSystem.getShaderFogShape().m_202324_());
            if (shader.f_267422_ != null) shader.f_267422_.m_5985_(RenderSystem.getShaderGlintAlpha());
            RenderSystem.setupShaderLights(shader);
            if (shader.f_173308_ != null) shader.f_173308_.m_5679_(IDENTITY);
            shader.m_173363_();
            appliedFullShader = true;
            BufferUploader.m_231208_();
            stats.fullApplyCalls++;
            long prior = stats.draws;
            try {
                return gpu.drawKinetic(programId, items, transformNormal, residentBytes, uniformSource, true, 0L, stats);
            } catch (RuntimeException | LinkageError ex) {
                fatalDisabled = true;
                Tangyuan.LOG.error("Resident backend disabled until reload (kinetic)", ex);
                if (stats.draws != prior) throw ex;
                stats.errors++;
                return false;
            }
        } finally {
            activeShader = null;
            GlStateManager._glBindVertexArray(0);
            BufferUploader.m_231208_();
            if (fastUsed != null) {
                int sc = fastUsed.samplerCount();
                for (int i = 0; i < sc; i++) {
                    GlStateManager._activeTexture(GL_TEXTURE0 + fastUsed.samplerUnit(i));
                    GlStateManager._bindTexture(0);
                }
                GlStateManager._activeTexture(prevActiveTex);
                ProgramManager.m_85578_(0);
                ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
                ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
            } else if (appliedFullShader) {
                shader.m_173362_();
            }
        }
    }

    @Override
    public Resident geometry() {
        return gpu;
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
        gpu.close();
        rejectedPrograms.clear();
        fatalDisabled = false;
        notified = false;
        flushEpoch++;
        if (flushEpoch == 0L) flushEpoch = 1L;
        lastLightShader = null;
        flushDepth = 0;
    }
}
