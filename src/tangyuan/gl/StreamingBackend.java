package tangyuan.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.system.MemoryUtil;
import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.List;
import tangyuan.Settings;
import tangyuan.core.*;

/**
 * NEW_ENTITY compatibility backend coordinator.
 * Delegates resident GPU instancing through the internal {@link ResidentBackend} SPI
 * (currently {@link VanillaResidentBackend}; ready for Oculus/Iris backend plug-in in 0.18.0),
 * and handles per-material CPU fallback packing cleanly via leak-free direct native memory.
 */
public final class StreamingBackend implements RenderPass.Backend<RenderType, ByteBuffer> {
    static final int NEW_ENTITY_STRIDE = 36;
    private static final int GL_ARRAY_BUFFER = 34962;
    private static final int GL_DYNAMIC_DRAW = 35048;
    private static final int GL_TRIANGLES = 4;
    private static final int GL_UNSIGNED_SHORT = 5123;
    private static final int GL_UNSIGNED_INT = 5125;

    private static final String[] SAMPLERS = {
            "Sampler0", "Sampler1", "Sampler2", "Sampler3", "Sampler4", "Sampler5",
            "Sampler6", "Sampler7", "Sampler8", "Sampler9", "Sampler10", "Sampler11"
    };
    private static final Matrix4f IDENTITY = new Matrix4f();

    public static void registerShaderPrefix(String prefix) {
        VanillaResidentBackend.registerShaderPrefix(prefix);
    }

    private final Matrix4f proj = new Matrix4f();
    private final VanillaResidentBackend vanillaBackend = new VanillaResidentBackend();
    private final IrisResidentBackend irisBackend = new IrisResidentBackend();
    private final IdentityHashMap<RenderType, Integer> groupKeyCache = new IdentityHashMap<>(128);
    private ResidentBackend activeBackend = vanillaBackend;
    private BufferBuilder irisFallbackBuilder;
    private int residentBytes;

    private static final class GpuTarget {
        final int vao = GlStateManager._glGenVertexArrays();
        final int vbo = GlStateManager._glGenBuffers();
        final int capacity;

        GpuTarget(int bytes) {
            capacity = bytes;
        }

        void delete() {
            GlStateManager._glDeleteBuffers(vbo);
            GlStateManager._glDeleteVertexArrays(vao);
        }
    }

    private final Cache<RenderType, GpuTarget> targets = new Cache<>(ResourceBudget.Domain.GPU, t -> t.capacity, GpuTarget::delete);

    private ResidentBackend selectBackend() {
        boolean shaderOn = IrisBridge.isShaderPackInUse();
        if (shaderOn) {
            if (activeBackend != irisBackend) {
                if (activeBackend != null) activeBackend.releaseResident();
                if (vanillaBackend.vramBytes() > 0L) vanillaBackend.reset();
                activeBackend = irisBackend;
            }
        } else {
            if (activeBackend != vanillaBackend) {
                if (activeBackend != null) activeBackend.releaseResident();
                if (irisBackend.vramBytes() > 0L) irisBackend.reset();
                activeBackend = vanillaBackend;
            }
        }
        return activeBackend;
    }

    public void projection(Matrix4f value) {
        proj.set(value);
        vanillaBackend.setProjection(value);
        irisBackend.setProjection(value);
    }

    @Override
    public void beginResidentFlush() {
        ResidentBackend b = activeBackend;
        if (b != null) b.beginFlush();
    }

    @Override
    public void endResidentFlush() {
        ResidentBackend b = activeBackend;
        if (b != null) b.endFlush();
    }

    @Override
    public int residentGroupKey(RenderType rt) {
        if (rt == null) return 0;
        RenderType inner = IrisBridge.unwrapRenderType(rt);
        if (inner == null) return 0;
        Integer cached = groupKeyCache.get(inner);
        if (cached != null) return cached;
        int key = IrisBridge.renderTypeGroupKey(inner);
        if (groupKeyCache.size() >= 2048) groupKeyCache.clear();
        groupKeyCache.put(inner, key);
        return key;
    }

    @Override
    public int preferredResidentGroupKey() {
        return activeBackend == irisBackend ? irisBackend.residentGroupKey() : 0;
    }

    public ResourceBudget budget() {
        return targets;
    }

    public Resident geometry() {
        return vanillaBackend.geometry();
    }

    public ResourceBudget irisGeometryBudget() {
        return irisBackend.irisBudget();
    }

    public long retainedGeometryBytes() {
        return vanillaBackend.geometry().retainedBytes() + irisBackend.retainedBytes();
    }

    public long usedGeometryBytes() {
        return vanillaBackend.geometry().usedBytes() + irisBackend.usedBytes();
    }

    public long stagingBytes() {
        return vanillaBackend.stagingBytes() + irisBackend.stagingBytes();
    }

    public boolean isStagingManaged() {
        return activeBackend.isStagingManaged();
    }

    public void releaseFrameStaging() {
        vanillaBackend.releaseFrameStaging();
        irisBackend.releaseFrameStaging();
    }

    public long vramBytes() {
        return vanillaBackend.vramBytes() + irisBackend.vramBytes() + targets.retainedBytes();
    }

    public long perProgramFallbacks() {
        return vanillaBackend.perProgramFallbacks() + irisBackend.perProgramFallbacks();
    }

    public void endPass(RenderPass.Stats stats) {
        // Per-program fallback is now handled granularly inside ResidentBackend
        // without globally latching all materials off after 16 unsupported passes.
    }

    public boolean supportsCurrentRenderState() {
        if (!IrisBridge.isShaderPackInUse()) return true;
        IrisResidentBackend.syncFromConfigIfNotOverridden();
        if (!IrisResidentBackend.isEnabled() || irisBackend.isFatalDisabled()) return false;
        if (IrisBridge.isShadowPassActive()) {
            return IrisResidentBackend.isShadowPassEnabled()
                    && tangyuan.api.TangyuanWorldContext.isInShadowPassScope();
        }
        return true;
    }

    public boolean resident() {
        residentBytes = Settings.RESIDENT_MIB.get() * 1048576;
        return selectBackend().isAvailable(residentBytes);
    }

    public void reset() {
        targets.trimTo(0);
        groupKeyCache.clear();
        KineticGpuDispatcher.close();
        vanillaBackend.reset();
        irisBackend.reset();
        activeBackend = vanillaBackend;
    }

    @Override
    public boolean tryResident(RenderType rt, List<RenderPass.Part> visible, RenderPass.Stats stats) {
        return tryResident(rt, visible, false, stats);
    }

    @Override
    public boolean tryResident(RenderType rt, List<RenderPass.Part> visible, boolean transformNormal, RenderPass.Stats stats) {
        return submitResident(rt, visible, transformNormal, false, stats);
    }

    @Override
    public boolean tryResidentRigged(RenderType rt, List<RenderPass.Part> visible, boolean transformNormal, RenderPass.Stats stats) {
        return submitResident(rt, visible, transformNormal, true, stats);
    }

    @Override
    public boolean tryResidentKinetic(RenderType rt, List<RenderPass.KineticSubmission> items, boolean transformNormal, RenderPass.Stats stats) {
        RenderSystem.assertOnRenderThread();
        if (items == null || items.isEmpty()) return false;
        rt.m_110185_();
        try {
            ShaderInstance shader = RenderSystem.getShader();
            if (shader == null) {
                activeBackend.releaseResident();
                stats.shaderRejects++;
                return false;
            }
            return activeBackend.tryDrawKinetic(rt, shader, items, transformNormal, residentBytes, stats);
        } finally {
            rt.m_110188_();
        }
    }

    private boolean submitResident(RenderType rt, List<RenderPass.Part> visible, boolean transformNormal, boolean rigged, RenderPass.Stats stats) {
        RenderSystem.assertOnRenderThread();
        if (visible == null || visible.isEmpty()) return false;
        rt.m_110185_();
        try {
            ShaderInstance shader = RenderSystem.getShader();
            if (shader == null) {
                activeBackend.releaseResident();
                stats.shaderRejects++;
                return false;
            }
            return activeBackend.tryDraw(rt, shader, visible, transformNormal, rigged, residentBytes, stats);
        } finally {
            rt.m_110188_();
        }
    }

    private static byte packNormalByte(float v) {
        float clamped = v < -1.0f ? -1.0f : (v > 1.0f ? 1.0f : v);
        return (byte) ((int) (clamped * 127.0f) & 0xFF);
    }

    static ByteBuffer packNewEntity(List<RenderPass.Part> parts, int verts) {
        int byteCapacity = Math.multiplyExact(verts, NEW_ENTITY_STRIDE);
        ByteBuffer buf = MemoryUtil.memAlloc(byteCapacity);
        try {
            long base = MemoryUtil.memAddress(buf);
            long cursor = base;
            long end = base + byteCapacity;
            for (RenderPass.Part pj : parts) {
                float[] pos = pj.positions();
                if (pos == null) continue;
                float[] norms = pj.normals();
                Mesh mesh = pj.mesh;
                boolean isRigged = mesh.isRigged();
                boolean hasVertColors = mesh.hasVertexColors();
                boolean hasVertLights = mesh.hasVertexLights();
                float uOff = pj.uOffset;
                float vOff = pj.vOffset;
                float[] boneStorage = pj.boneStorage;
                int boneOff = pj.boneFloatOffset;
                float pr = pj.r, pg = pj.g, pb = pj.b, pa = pj.a;
                byte cr = (byte) (int) (pr * 255.0f);
                byte cg = (byte) (int) (pg * 255.0f);
                byte cb = (byte) (int) (pb * 255.0f);
                byte ca = (byte) (int) (pa * 255.0f);
                short ovU = (short) (pj.overlay & 0xFFFF);
                short ovV = (short) ((pj.overlay >>> 16) & 0xFFFF);
                int baseLight = pj.light;
                short baseLU = (short) (baseLight & 0xFFFF);
                short baseLV = (short) ((baseLight >>> 16) & 0xFFFF);
                int vc = pos.length / 3;
                for (int i = 0; i < vc; i++) {
                    if (cursor + NEW_ENTITY_STRIDE > end) {
                        throw new IllegalStateException("Packed vertex overflow: verts=" + verts);
                    }
                    int o = i * 8;
                    int d = i * 3;
                    float nx = norms != null ? norms[d] : mesh.attribute(o);
                    float ny = norms != null ? norms[d + 1] : mesh.attribute(o + 1);
                    float nz = norms != null ? norms[d + 2] : mesh.attribute(o + 2);
                    boolean fullbright = isRigged && mesh.isBoneIlluminated(i, boneStorage, boneOff);
                    MemoryUtil.memPutFloat(cursor, pos[d]);
                    MemoryUtil.memPutFloat(cursor + 4L, pos[d + 1]);
                    MemoryUtil.memPutFloat(cursor + 8L, pos[d + 2]);
                    if (hasVertColors) {
                        int vcRgba = mesh.vertexColor(i);
                        int vr = (int) (pr * (vcRgba & 0xFF) + 0.5f);
                        int vg = (int) (pg * ((vcRgba >>> 8) & 0xFF) + 0.5f);
                        int vb = (int) (pb * ((vcRgba >>> 16) & 0xFF) + 0.5f);
                        int va = (int) (pa * ((vcRgba >>> 24) & 0xFF) + 0.5f);
                        MemoryUtil.memPutByte(cursor + 12L, (byte) Math.max(0, Math.min(255, vr)));
                        MemoryUtil.memPutByte(cursor + 13L, (byte) Math.max(0, Math.min(255, vg)));
                        MemoryUtil.memPutByte(cursor + 14L, (byte) Math.max(0, Math.min(255, vb)));
                        MemoryUtil.memPutByte(cursor + 15L, (byte) Math.max(0, Math.min(255, va)));
                    } else {
                        MemoryUtil.memPutByte(cursor + 12L, cr);
                        MemoryUtil.memPutByte(cursor + 13L, cg);
                        MemoryUtil.memPutByte(cursor + 14L, cb);
                        MemoryUtil.memPutByte(cursor + 15L, ca);
                    }
                    MemoryUtil.memPutFloat(cursor + 16L, mesh.attribute(o + 3) + uOff);
                    MemoryUtil.memPutFloat(cursor + 20L, mesh.attribute(o + 4) + vOff);
                    MemoryUtil.memPutShort(cursor + 24L, ovU);
                    MemoryUtil.memPutShort(cursor + 26L, ovV);
                    if (fullbright) {
                        MemoryUtil.memPutShort(cursor + 28L, (short) 0x00F0);
                        MemoryUtil.memPutShort(cursor + 30L, (short) 0x00F0);
                    } else if (hasVertLights) {
                        byte vl = mesh.vertexLightByte(i);
                        MemoryUtil.memPutShort(cursor + 28L, (short) Math.max(baseLU & 0xFFFF, Mesh.unpackBlockLight(vl)));
                        MemoryUtil.memPutShort(cursor + 30L, (short) Math.max(baseLV & 0xFFFF, Mesh.unpackSkyLight(vl)));
                    } else {
                        MemoryUtil.memPutShort(cursor + 28L, baseLU);
                        MemoryUtil.memPutShort(cursor + 30L, baseLV);
                    }
                    MemoryUtil.memPutByte(cursor + 32L, packNormalByte(nx));
                    MemoryUtil.memPutByte(cursor + 33L, packNormalByte(ny));
                    MemoryUtil.memPutByte(cursor + 34L, packNormalByte(nz));
                    MemoryUtil.memPutByte(cursor + 35L, (byte) 0);
                    cursor += NEW_ENTITY_STRIDE;
                }
            }
            buf.position(0).limit((int) (cursor - base));
            return buf;
        } catch (Throwable t) {
            MemoryUtil.memFree(buf);
            throw t;
        }
    }

    static void freePacked(ByteBuffer buffer) {
        if (buffer != null) {
            MemoryUtil.memFree(buffer);
        }
    }

    @Override
    public ByteBuffer pack(List<RenderPass.Part> parts, int verts) {
        return packNewEntity(parts, verts);
    }

    @Override
    public void release(ByteBuffer buffer) {
        freePacked(buffer);
    }

    @Override
    public void draw(RenderType rt, ByteBuffer buffer, int indexCount, RenderPass.Stats stats) {
        if (activeBackend != null) activeBackend.releaseResident();
        if (IrisBridge.isShaderPackInUse()) {
            submitIrisCpuFallback(rt, buffer, indexCount, stats);
        } else {
            submitCpuFallback(rt, buffer, indexCount, stats);
        }
        stats.cpuDraws++;
    }

    /**
     * Leak-free per-program CPU fallback under Oculus/Iris shaders using a single reusable
     * BufferBuilder so Oculus's BufferBuilder mixin emits IrisVertexFormats.ENTITY cleanly.
     */
    private void submitIrisCpuFallback(RenderType rt, ByteBuffer vdata, int indexCount, RenderPass.Stats stats) {
        RenderSystem.assertOnRenderThread();
        vdata.position(0);
        int bytes = vdata.remaining();
        int verts = bytes / NEW_ENTITY_STRIDE;
        if (verts <= 0) return;

        BufferBuilder bb = irisFallbackBuilder;
        if (bb == null) {
            bb = new BufferBuilder(Math.max(4096, verts * 6));
            irisFallbackBuilder = bb;
        }
        long base = MemoryUtil.memAddress(vdata);
        BufferBuilder.RenderedBuffer rendered;
        try {
            bb.m_166779_(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.f_85812_);
            for (int i = 0; i < verts; i++) {
                long off = base + (long) i * NEW_ENTITY_STRIDE;
                float x = MemoryUtil.memGetFloat(off);
                float y = MemoryUtil.memGetFloat(off + 4L);
                float z = MemoryUtil.memGetFloat(off + 8L);
                float r = (MemoryUtil.memGetByte(off + 12L) & 0xFF) / 255.0f;
                float g = (MemoryUtil.memGetByte(off + 13L) & 0xFF) / 255.0f;
                float b = (MemoryUtil.memGetByte(off + 14L) & 0xFF) / 255.0f;
                float a = (MemoryUtil.memGetByte(off + 15L) & 0xFF) / 255.0f;
                float u = MemoryUtil.memGetFloat(off + 16L);
                float v = MemoryUtil.memGetFloat(off + 20L);
                int ov = (MemoryUtil.memGetShort(off + 24L) & 0xFFFF)
                        | ((MemoryUtil.memGetShort(off + 26L) & 0xFFFF) << 16);
                int lv = (MemoryUtil.memGetShort(off + 28L) & 0xFFFF)
                        | ((MemoryUtil.memGetShort(off + 30L) & 0xFFFF) << 16);
                float nx = MemoryUtil.memGetByte(off + 32L) / 127.0f;
                float ny = MemoryUtil.memGetByte(off + 33L) / 127.0f;
                float nz = MemoryUtil.memGetByte(off + 34L) / 127.0f;
                bb.m_5954_(x, y, z, r, g, b, a, u, v, ov, lv, nx, ny, nz);
            }
            rendered = bb.m_231175_();
        } catch (Throwable t) {
            if (bb.m_85732_()) bb.m_85729_();
            throw t;
        }

        PoseStack mvStack = RenderSystem.getModelViewStack();
        mvStack.m_85836_();
        mvStack.m_166856_();
        RenderSystem.applyModelViewMatrix();
        rt.m_110185_();
        try {
            stats.uploaded += bytes;
            BufferUploader.m_231202_(rendered);
            stats.draws++;
        } finally {
            try {
                rt.m_110188_();
            } finally {
                mvStack.m_85849_();
                RenderSystem.applyModelViewMatrix();
            }
        }
    }

    private void submitCpuFallback(RenderType rt, ByteBuffer vdata, int indexCount, RenderPass.Stats stats) {
        RenderSystem.assertOnRenderThread();
        rt.m_110185_();
        ShaderInstance shader = null;
        try {
            shader = RenderSystem.getShader();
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
            BufferUploader.m_231208_();

            vdata.position(0);
            int bytes = vdata.remaining();

            GpuTarget t = targets.get(rt);
            if (t == null || bytes > t.capacity) {
                t = new GpuTarget(Math.max(4096, bytes));
                targets.put(rt, t);
                GlStateManager._glBindVertexArray(t.vao);
                GlStateManager._glBindBuffer(GL_ARRAY_BUFFER, t.vbo);
                DefaultVertexFormat.f_85812_.m_166912_();
            }
            GlStateManager._glBindBuffer(GL_ARRAY_BUFFER, t.vbo);
            GlStateManager._glBufferData(GL_ARRAY_BUFFER, (long) t.capacity, GL_DYNAMIC_DRAW);
            GL15C.glBufferSubData(GL_ARRAY_BUFFER, 0L, vdata);

            GlStateManager._glBindVertexArray(t.vao);
            RenderSystem.AutoStorageIndexBuffer seq = RenderSystem.getSequentialBuffer(VertexFormat.Mode.TRIANGLES);
            seq.m_221946_(indexCount);
            int glType = seq.m_157483_() == VertexFormat.IndexType.SHORT ? GL_UNSIGNED_SHORT : GL_UNSIGNED_INT;
            stats.uploaded += bytes;
            RenderSystem.drawElements(GL_TRIANGLES, indexCount, glType);
            stats.draws++;
        } finally {
            try {
                GlStateManager._glBindVertexArray(0);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
                BufferUploader.m_231208_();
                if (shader != null) shader.m_173362_();
            } finally {
                rt.m_110188_();
            }
        }
    }
}
