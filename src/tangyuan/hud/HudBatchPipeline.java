package tangyuan.hud;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.ProgramManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.PoseStack;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL32C;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanEngine;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.mixin.ShaderInstanceAccessor;

/**
 * Universal 2D HUD GPU batch pipeline active strictly during ForgeGui.render().
 * Uses a single OpenGL 3.3+ uber-shader with exact vanilla alpha-discard parity,
 * strict painter's-algorithm flush barriers, and coalesced drawString flushes.
 */
public final class HudBatchPipeline {
    private static final int BATCH_NONE = 0;
    private static final int BATCH_TEX = 1;
    private static final int BATCH_COLOR_TEX = 2;
    private static final int BATCH_GUI_FILL = 3;
    private static final int BATCH_GUI_OVERLAY_FILL = 4;
    private static final int BATCH_TEX_PREMUL = 5;

    private static final int MAX_QUADS = 2048;
    private static final int VERTEX_STRIDE = 28; // 3f pos (12) + 4ub color (4) + 2f uv (8) + 1f mode (4)
    private static final int VBO_CAPACITY = MAX_QUADS * 4 * VERTEX_STRIDE;

    private static final String VERT_SRC =
            "#version 330 core\n"
            + "uniform mat4 uProjMat;\n"
            + "layout(location = 0) in vec3 inPos;\n"
            + "layout(location = 1) in vec4 inColor;\n"
            + "layout(location = 2) in vec2 inUv;\n"
            + "layout(location = 3) in float inMode;\n"
            + "out vec4 vColor;\n"
            + "out vec2 vUv;\n"
            + "flat out int vMode;\n"
            + "void main() {\n"
            + "    gl_Position = uProjMat * vec4(inPos, 1.0);\n"
            + "    vColor = inColor;\n"
            + "    vUv = inUv;\n"
            + "    vMode = int(inMode + 0.5);\n"
            + "}\n";

    private static final String FRAG_SRC =
            "#version 330 core\n"
            + "uniform sampler2D uTex;\n"
            + "in vec4 vColor;\n"
            + "in vec2 vUv;\n"
            + "flat in int vMode;\n"
            + "out vec4 fragColor;\n"
            + "void main() {\n"
            + "    if (vMode == 0) {\n"
            + "        if (vColor.a == 0.0) discard;\n"
            + "        fragColor = vColor;\n"
            + "    } else {\n"
            + "        vec4 tex = texture(uTex, vUv);\n"
            + "        if (vMode == 1) {\n"
            + "            if (tex.a == 0.0) discard;\n"
            + "            fragColor = tex * vColor;\n"
            + "        } else {\n"
            + "            vec4 c = tex * vColor;\n"
            + "            if (c.a < 0.1) discard;\n"
            + "            fragColor = c;\n"
            + "        }\n"
            + "    }\n"
            + "}\n";

    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile boolean latched;

    private static boolean hudActive;
    private static boolean flushing;

    // GL handles (lazy-initialized on render thread)
    private static boolean glReady;
    private static boolean glFailed;
    private static int program;
    private static int locProjMat = -1;
    private static int vao;
    private static int vbo;
    private static int vboQuadOffset;
    private static int ebo;
    private static ByteBuffer staging;

    // Batch state
    private static int batchMode = BATCH_NONE;
    private static int batchTexId;
    private static int quadCount;
    private static final float[] BATCH_PROJ = new float[16];
    private static final float[] PROJ_TMP = new float[16];
    private static final Matrix4f TMP_MAT = new Matrix4f();

    // 1-slot per-frame texture cache
    private static ResourceLocation lastTexLoc;
    private static int lastTexId;

    // Deferred font flush state
    private static GuiGraphics pendingFontGui;
    private static int drawStringDepth;

    // Live counters (cleared by resetCountersAndLatch)
    private static volatile long liveQuads;
    private static volatile long liveFlushes;

    // Window telemetry counters
    private static volatile long winHudFrames;
    private static volatile long winBlitCalls;
    private static volatile long winBlitColorCalls;
    private static volatile long winFillCalls;
    private static volatile long winFillGradCalls;
    private static volatile long winTextCalls;
    private static volatile long winItemCalls;
    private static volatile long winBatchedQuads;
    private static volatile long winBatchFlushes;
    private static volatile long winDeferredFontFlushes;
    private static volatile long winDeferredFontSaves;
    private static volatile long winFlushNs;
    private static volatile long winRejected;
    private static volatile long winErrors;

    public record Snapshot(
            boolean enabled,
            boolean latched,
            long hudFrames,
            long blitCalls,
            long blitColorCalls,
            long fillCalls,
            long fillGradCalls,
            long textCalls,
            long itemCalls,
            long batchedQuads,
            long batchFlushes,
            long deferredFontFlushes,
            long deferredFontSaves,
            long flushNs,
            long rejected,
            long errors
    ) {
        public long totalLogicalDraws() {
            return batchedQuads + deferredFontFlushes + deferredFontSaves;
        }

        public long totalActualDraws() {
            return batchFlushes + deferredFontFlushes;
        }

        public double drawReductionPct() {
            long logical = totalLogicalDraws();
            if (logical <= 0L) return 0.0;
            return 100.0 * (1.0 - (double) totalActualDraws() / (double) logical);
        }
    }

    private HudBatchPipeline() {
    }

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.hudEnabled();
        }
        return enabled;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static boolean isLatched() {
        return latched;
    }

    public static boolean isActive() {
        return hudActive && enabled && !latched && !flushing;
    }

    public static long liveQuads() {
        return liveQuads;
    }

    public static long liveFlushes() {
        return liveFlushes;
    }

    public static long stagingBytes() {
        return staging != null ? staging.capacity() : 0L;
    }

    public static long vramBytes() {
        return (vbo != 0 ? (long) VBO_CAPACITY : 0L) + (ebo != 0 ? (long) MAX_QUADS * 6L * 2L : 0L);
    }

    public static boolean setRuntimeEnabled(boolean on) {
        overrideActive = true;
        enabled = on;
        try {
            Settings.HUD_ENABLED.set(on);
        } catch (Throwable ignored) {
        }
        boolean cleared = false;
        if (latched) {
            latched = false;
            glFailed = false;
            cleared = true;
        }
        if (!on && RenderSystem.isOnRenderThread()) {
            flushBarrier();
        }
        return cleared;
    }

    public static void resetCountersAndLatch() {
        latched = false;
        glFailed = false;
        liveQuads = 0L;
        liveFlushes = 0L;
        beginWindow();
    }

    public static void beginWindow() {
        winHudFrames = 0L;
        winBlitCalls = 0L;
        winBlitColorCalls = 0L;
        winFillCalls = 0L;
        winFillGradCalls = 0L;
        winTextCalls = 0L;
        winItemCalls = 0L;
        winBatchedQuads = 0L;
        winBatchFlushes = 0L;
        winDeferredFontFlushes = 0L;
        winDeferredFontSaves = 0L;
        winFlushNs = 0L;
        winRejected = 0L;
        winErrors = 0L;
    }

    public static Snapshot snapshot() {
        return new Snapshot(
                enabled, latched,
                winHudFrames, winBlitCalls, winBlitColorCalls,
                winFillCalls, winFillGradCalls, winTextCalls, winItemCalls,
                winBatchedQuads, winBatchFlushes,
                winDeferredFontFlushes, winDeferredFontSaves,
                winFlushNs, winRejected, winErrors
        );
    }

    public static void beginHudFrame() {
        lastTexLoc = null;
        lastTexId = 0;
        pendingFontGui = null;
        drawStringDepth = 0;
        quadCount = 0;
        batchMode = BATCH_NONE;
        batchTexId = 0;
        if (enabled && !latched && TangyuanEngine.isEngineEnabled()) {
            hudActive = true;
            winHudFrames++;
        } else {
            hudActive = false;
        }
    }

    public static void endHudFrame() {
        drawStringDepth = 0;
        if (hudActive) {
            flushBarrier();
            hudActive = false;
        }
        lastTexLoc = null;
        lastTexId = 0;
    }

    public static void onReset() {
        hudActive = false;
        flushing = false;
        pendingFontGui = null;
        drawStringDepth = 0;
        quadCount = 0;
        batchMode = BATCH_NONE;
        batchTexId = 0;
        lastTexLoc = null;
        lastTexId = 0;
        OverlayEventFastDispatcher.invalidate();
        HotbarItemFboCache.destroyGl();
        if (RenderSystem.isOnRenderThread()) {
            destroyGl();
        }
    }

    public static void onExternalDraw() {
        if (hudActive && !flushing && (quadCount > 0 || pendingFontGui != null)) {
            flushBarrier();
        }
    }

    public static void onBufferSourceEndBatch() {
        if (hudActive && !flushing && quadCount > 0) {
            flushQuads();
        }
    }

    public static void onGlStateChange() {
        if (!hudActive || flushing) return;
        if (quadCount > 0) {
            flushQuads();
        }
        if (pendingFontGui != null) {
            flushPendingFontPreserveGl();
        }
    }

    public static void onGuiGraphicsBarrier() {
        if (hudActive && !flushing && (quadCount > 0 || pendingFontGui != null)) {
            flushBarrier();
        }
    }

    public static void onSetColor(float r, float g, float b, float a) {
        if (!hudActive || flushing || pendingFontGui == null) return;
        float[] sc = RenderSystem.getShaderColor();
        if (r == sc[0] && g == sc[1] && b == sc[2] && a == sc[3]) {
            return;
        }
        flushPendingFont();
    }

    public static void onRenderItem() {
        if (!hudActive || flushing) return;
        winItemCalls++;
        if (quadCount > 0 || pendingFontGui != null) {
            flushBarrier();
        }
    }

    public static void enterDrawString() {
        if (!hudActive || flushing) return;
        winTextCalls++;
        if (quadCount > 0) {
            flushQuads();
        }
        drawStringDepth++;
    }

    public static void exitDrawString() {
        if (drawStringDepth > 0) {
            drawStringDepth--;
        }
    }

    public static boolean shouldDeferFlushIfUnmanaged(GuiGraphics gui, boolean managed) {
        if (drawStringDepth <= 0) {
            return false;
        }
        return deferFontFlush(gui, managed);
    }

    public static boolean deferFontFlush(GuiGraphics gui, boolean managed) {
        if (!hudActive || !enabled || latched || flushing || managed || gui == null) {
            return false;
        }
        if (pendingFontGui == null) {
            pendingFontGui = gui;
            winDeferredFontFlushes++;
        } else if (pendingFontGui == gui) {
            winDeferredFontSaves++;
        } else {
            flushPendingFont();
            pendingFontGui = gui;
            winDeferredFontFlushes++;
        }
        return true;
    }

    public static void flushBarrier() {
        if (flushing) return;
        if (quadCount > 0) {
            flushQuads();
        }
        if (pendingFontGui != null) {
            flushPendingFont();
        }
    }

    private static void flushPendingFont() {
        GuiGraphics g = pendingFontGui;
        if (g == null || flushing) return;
        pendingFontGui = null;
        flushing = true;
        try {
            g.m_280262_();
        } catch (Throwable t) {
            winErrors++;
            latch(t);
        } finally {
            flushing = false;
        }
    }

    /**
     * Flushes a deferred font strictly from onGlStateChange(), preserving GL enable/mask
     * states so RenderType.text().clearRenderState() cannot clobber state a caller already
     * set right before a subsequent blendFunc/depthFunc/colorMask transition.
     */
    private static void flushPendingFontPreserveGl() {
        GuiGraphics g = pendingFontGui;
        if (g == null || flushing) return;
        pendingFontGui = null;
        flushing = true;
        boolean blendOn = GL11C.glIsEnabled(GL11C.GL_BLEND);
        boolean depthOn = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        boolean depthWrite = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        boolean cullOn = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        try {
            g.m_280262_();
        } catch (Throwable t) {
            winErrors++;
            latch(t);
        } finally {
            try {
                if (blendOn) {
                    RenderSystem.enableBlend();
                } else {
                    RenderSystem.disableBlend();
                }
                if (depthOn) {
                    RenderSystem.enableDepthTest();
                } else {
                    RenderSystem.disableDepthTest();
                }
                RenderSystem.depthMask(depthWrite);
                if (cullOn) {
                    RenderSystem.enableCull();
                } else {
                    RenderSystem.disableCull();
                }
            } finally {
                flushing = false;
            }
        }
    }

    public static boolean submitBlit(
            PoseStack poseStack,
            ResourceLocation loc,
            int x1, int x2, int y1, int y2, int z,
            float u0, float u1, float v0, float v1
    ) {
        if (!isActive() || poseStack == null || loc == null) return false;
        try {
            if (!ensureGl()) {
                winRejected++;
                return false;
            }
            if (pendingFontGui != null) {
                flushPendingFont();
            }
            int texId = resolveTexId(loc);
            if (texId <= 0) {
                winRejected++;
                return false;
            }
            RenderSystem.setShaderTexture(0, texId);
            prepareBatch(BATCH_TEX, texId);
            float[] sc = RenderSystem.getShaderColor();
            int rgba = packRgba(sc[0], sc[1], sc[2], sc[3]);
            emitQuad(poseStack.m_85850_().m_252922_(), x1, x2, y1, y2, z, u0, u1, v0, v1, rgba, rgba, 1.0f);
            winBlitCalls++;
            return true;
        } catch (Throwable t) {
            winErrors++;
            latch(t);
            return false;
        }
    }

    public static boolean submitBlitColor(
            PoseStack poseStack,
            ResourceLocation loc,
            int x1, int x2, int y1, int y2, int z,
            float u0, float u1, float v0, float v1,
            float r, float g, float b, float a
    ) {
        if (!isActive() || poseStack == null || loc == null) return false;
        try {
            if (!ensureGl()) {
                winRejected++;
                return false;
            }
            if (pendingFontGui != null) {
                flushPendingFont();
            }
            int texId = resolveTexId(loc);
            if (texId <= 0) {
                winRejected++;
                return false;
            }
            RenderSystem.setShaderTexture(0, texId);
            prepareBatch(BATCH_COLOR_TEX, texId);
            float[] sc = RenderSystem.getShaderColor();
            int rgba = packRgba(sc[0] * r, sc[1] * g, sc[2] * b, sc[3] * a);
            emitQuad(poseStack.m_85850_().m_252922_(), x1, x2, y1, y2, z, u0, u1, v0, v1, rgba, rgba, 2.0f);
            winBlitColorCalls++;
            return true;
        } catch (Throwable t) {
            winErrors++;
            latch(t);
            return false;
        }
    }

    public static boolean submitFill(
            PoseStack poseStack,
            RenderType rt,
            int x1, int y1, int x2, int y2, int z,
            int argb
    ) {
        if (!isActive() || poseStack == null) return false;
        int mode = fillModeFor(rt);
        if (mode == BATCH_NONE) return false;
        try {
            if (!ensureGl()) {
                winRejected++;
                return false;
            }
            if (pendingFontGui != null) {
                flushPendingFont();
            }
            prepareBatch(mode, 0);
            if (x1 < x2) {
                int t = x1;
                x1 = x2;
                x2 = t;
            }
            if (y1 < y2) {
                int t = y1;
                y1 = y2;
                y2 = t;
            }
            float[] sc = RenderSystem.getShaderColor();
            int rgba = packArgbMul(argb, sc);
            emitQuad(poseStack.m_85850_().m_252922_(), x1, x2, y1, y2, z, 0f, 0f, 0f, 0f, rgba, rgba, 0.0f);
            winFillCalls++;
            return true;
        } catch (Throwable t) {
            winErrors++;
            latch(t);
            return false;
        }
    }

    public static boolean submitFillFloat(
            PoseStack poseStack,
            RenderType rt,
            float x1, float y1, float x2, float y2, float z,
            int argb
    ) {
        if (!isActive() || poseStack == null) return false;
        int mode = fillModeFor(rt);
        if (mode == BATCH_NONE) return false;
        try {
            if (!ensureGl()) {
                winRejected++;
                return false;
            }
            if (pendingFontGui != null) {
                flushPendingFont();
            }
            prepareBatch(mode, 0);
            if (x1 < x2) {
                float t = x1;
                x1 = x2;
                x2 = t;
            }
            if (y1 < y2) {
                float t = y1;
                y1 = y2;
                y2 = t;
            }
            float[] sc = RenderSystem.getShaderColor();
            int rgba = packArgbMul(argb, sc);
            emitQuad(poseStack.m_85850_().m_252922_(), x1, x2, y1, y2, z, 0f, 0f, 0f, 0f, rgba, rgba, 0.0f);
            winFillCalls++;
            return true;
        } catch (Throwable t) {
            winErrors++;
            latch(t);
            return false;
        }
    }

    public static boolean submitPremulTexQuad(
            PoseStack poseStack,
            int texId,
            float x1, float x2, float y1, float y2, float z,
            float u0, float u1, float v0, float v1
    ) {
        if (!isActive() || poseStack == null || texId <= 0) return false;
        try {
            if (!ensureGl()) {
                winRejected++;
                return false;
            }
            if (pendingFontGui != null) {
                flushPendingFont();
            }
            prepareBatch(BATCH_TEX_PREMUL, texId);
            float[] sc = RenderSystem.getShaderColor();
            int rgba = packRgba(sc[0], sc[1], sc[2], sc[3]);
            emitQuad(poseStack.m_85850_().m_252922_(), x1, x2, y1, y2, z, u0, u1, v0, v1, rgba, rgba, 1.0f);
            winBlitCalls++;
            return true;
        } catch (Throwable t) {
            winErrors++;
            latch(t);
            return false;
        }
    }

    public static boolean submitFillGradient(
            PoseStack poseStack,
            RenderType rt,
            int x1, int y1, int x2, int y2, int z,
            int colorFrom, int colorTo
    ) {
        if (!isActive() || poseStack == null) return false;
        int mode = fillModeFor(rt);
        if (mode == BATCH_NONE) return false;
        try {
            if (!ensureGl()) {
                winRejected++;
                return false;
            }
            if (pendingFontGui != null) {
                flushPendingFont();
            }
            prepareBatch(mode, 0);
            float[] sc = RenderSystem.getShaderColor();
            int topRgba = packArgbMul(colorFrom, sc);
            int botRgba = packArgbMul(colorTo, sc);
            emitQuad(poseStack.m_85850_().m_252922_(), x1, x2, y1, y2, z, 0f, 0f, 0f, 0f, topRgba, botRgba, 0.0f);
            winFillGradCalls++;
            return true;
        } catch (Throwable t) {
            winErrors++;
            latch(t);
            return false;
        }
    }

    private static int fillModeFor(RenderType rt) {
        if (rt == RenderType.m_285907_()) return BATCH_GUI_FILL;
        if (rt == RenderType.m_286086_()) return BATCH_GUI_OVERLAY_FILL;
        return BATCH_NONE;
    }

    private static void prepareBatch(int mode, int texId) {
        RenderSystem.getProjectionMatrix().get(PROJ_TMP);
        if (quadCount > 0) {
            boolean projDiff = false;
            for (int i = 0; i < 16; i++) {
                if (PROJ_TMP[i] != BATCH_PROJ[i]) {
                    projDiff = true;
                    break;
                }
            }
            if (projDiff || batchMode != mode || batchTexId != texId || quadCount >= MAX_QUADS) {
                flushQuads();
            }
        }
        if (quadCount == 0) {
            System.arraycopy(PROJ_TMP, 0, BATCH_PROJ, 0, 16);
            batchMode = mode;
            batchTexId = texId;
        }
    }

    private static void emitQuad(
            Matrix4f pose,
            float x1, float x2, float y1, float y2, float z,
            float u0, float u1, float v0, float v1,
            int topRgba, int botRgba,
            float mode
    ) {
        Matrix4f m = RenderSystem.getModelViewMatrix().mul(pose, TMP_MAT);
        int base = quadCount * 4 * VERTEX_STRIDE;
        // (x1, y1) -> (x1, y2) -> (x2, y2) -> (x2, y1) matching vanilla GuiGraphics
        putVertex(base, m, x1, y1, z, topRgba, u0, v0, mode);
        putVertex(base + VERTEX_STRIDE, m, x1, y2, z, botRgba, u0, v1, mode);
        putVertex(base + VERTEX_STRIDE * 2, m, x2, y2, z, botRgba, u1, v1, mode);
        putVertex(base + VERTEX_STRIDE * 3, m, x2, y1, z, topRgba, u1, v0, mode);
        quadCount++;
    }

    private static void putVertex(
            int off,
            Matrix4f m,
            float x, float y, float z,
            int rgba,
            float u, float v,
            float mode
    ) {
        float px = m.m00() * x + m.m10() * y + m.m20() * z + m.m30();
        float py = m.m01() * x + m.m11() * y + m.m21() * z + m.m31();
        float pz = m.m02() * x + m.m12() * y + m.m22() * z + m.m32();
        staging.putFloat(off, px);
        staging.putFloat(off + 4, py);
        staging.putFloat(off + 8, pz);
        staging.putInt(off + 12, rgba);
        staging.putFloat(off + 16, u);
        staging.putFloat(off + 20, v);
        staging.putFloat(off + 24, mode);
    }

    private static int packRgba(float r, float g, float b, float a) {
        int ri = clampByte(r * 255.0f);
        int gi = clampByte(g * 255.0f);
        int bi = clampByte(b * 255.0f);
        int ai = clampByte(a * 255.0f);
        // Little-endian memory layout for GL_UNSIGNED_BYTE[4] -> R, G, B, A
        return ri | (gi << 8) | (bi << 16) | (ai << 24);
    }

    private static int packArgbMul(int argb, float[] sc) {
        float a = ((argb >>> 24) & 0xFF) * sc[3];
        float r = ((argb >>> 16) & 0xFF) * sc[0];
        float g = ((argb >>> 8) & 0xFF) * sc[1];
        float b = (argb & 0xFF) * sc[2];
        return clampByte(r) | (clampByte(g) << 8) | (clampByte(b) << 16) | (clampByte(a) << 24);
    }

    private static int clampByte(float v) {
        int i = (int) (v + 0.5f);
        if (i <= 0) return 0;
        if (i >= 255) return 255;
        return i;
    }

    private static int resolveTexId(ResourceLocation loc) {
        if (loc == lastTexLoc && lastTexId > 0) {
            return lastTexId;
        }
        Minecraft mc = Minecraft.m_91087_();
        if (mc == null) return 0;
        TextureManager tm = mc.m_91097_();
        if (tm == null) return 0;
        AbstractTexture tex = tm.m_118506_(loc);
        if (tex == null) return 0;
        int id = tex.m_117963_();
        lastTexLoc = loc;
        lastTexId = id;
        return id;
    }

    public static void flushQuads() {
        int quads = quadCount;
        if (quads <= 0 || flushing) return;
        int mode = batchMode;
        int texId = batchTexId;
        quadCount = 0;
        batchMode = BATCH_NONE;
        batchTexId = 0;
        if (!glReady) return;

        long startNs = System.nanoTime();
        flushing = true;
        int prevActiveTex = GlStateManager._getActiveTexture();
        boolean isFill = (mode == BATCH_GUI_FILL || mode == BATCH_GUI_OVERLAY_FILL);
        boolean didFillSetup = false;
        boolean didOverlayFillSetup = false;
        boolean didColorBlend = false;
        boolean didPremulBlend = false;
        boolean prevPremulBlend = false;
        try {
            if (mode == BATCH_GUI_FILL) {
                RenderType.m_285907_().m_110185_();
                didFillSetup = true;
            } else if (mode == BATCH_GUI_OVERLAY_FILL) {
                RenderType.m_286086_().m_110185_();
                didOverlayFillSetup = true;
            } else {
                if (mode == BATCH_COLOR_TEX) {
                    RenderSystem.enableBlend();
                    didColorBlend = true;
                } else if (mode == BATCH_TEX_PREMUL) {
                    prevPremulBlend = GL11C.glIsEnabled(GL11C.GL_BLEND);
                    RenderSystem.enableBlend();
                    RenderSystem.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
                    didPremulBlend = true;
                }
                GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
                GlStateManager._bindTexture(texId);
            }

            GL20C.glUseProgram(program);
            if (locProjMat >= 0) {
                GL20C.glUniformMatrix4fv(locProjMat, false, BATCH_PROJ);
            }
            GlStateManager._glBindVertexArray(vao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
            if (vboQuadOffset + quads > MAX_QUADS) {
                GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, VBO_CAPACITY, GL15C.GL_STREAM_DRAW);
                vboQuadOffset = 0;
            }
            int byteLen = quads * 4 * VERTEX_STRIDE;
            staging.position(0);
            staging.limit(byteLen);
            long dstOffset = (long) vboQuadOffset * 4L * VERTEX_STRIDE;
            GL15C.glBufferSubData(GL15C.GL_ARRAY_BUFFER, dstOffset, staging);
            staging.clear();

            GL32C.glDrawElementsBaseVertex(GL11C.GL_TRIANGLES, quads * 6, GL11C.GL_UNSIGNED_SHORT, 0L, vboQuadOffset * 4);
            vboQuadOffset += quads;

            liveQuads += quads;
            liveFlushes++;
            winBatchedQuads += quads;
            winBatchFlushes++;
            winFlushNs += (System.nanoTime() - startNs);
        } catch (Throwable t) {
            winErrors++;
            latch(t);
        } finally {
            try {
                GlStateManager._glBindVertexArray(0);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
                BufferUploader.m_231208_();
                ProgramManager.m_85578_(0);
                ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
                ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
                if (!isFill) {
                    GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
                    GlStateManager._bindTexture(0);
                }
                GlStateManager._activeTexture(prevActiveTex);
                if (didPremulBlend) {
                    RenderSystem.defaultBlendFunc();
                    if (!prevPremulBlend) {
                        RenderSystem.disableBlend();
                    }
                }
                if (didColorBlend) {
                    RenderSystem.disableBlend();
                }
                if (didFillSetup) {
                    RenderType.m_285907_().m_110188_();
                    RenderSystem.enableDepthTest();
                }
                if (didOverlayFillSetup) {
                    RenderType.m_286086_().m_110188_();
                    RenderSystem.enableDepthTest();
                }
            } finally {
                flushing = false;
            }
        }
    }

    private static boolean ensureGl() {
        if (glReady) return true;
        if (glFailed || !RenderSystem.isOnRenderThread() || !GlCapabilitiesGuard.isSupported()) return false;
        int vs = 0;
        int fs = 0;
        try {
            vs = compileShader(GL20C.GL_VERTEX_SHADER, VERT_SRC);
            fs = compileShader(GL20C.GL_FRAGMENT_SHADER, FRAG_SRC);
            program = GL20C.glCreateProgram();
            GL20C.glAttachShader(program, vs);
            GL20C.glAttachShader(program, fs);
            GL20C.glLinkProgram(program);
            if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL11C.GL_FALSE) {
                throw new IllegalStateException("HUD shader link failed: " + GL20C.glGetProgramInfoLog(program));
            }
            GL20C.glDeleteShader(vs);
            GL20C.glDeleteShader(fs);
            vs = 0;
            fs = 0;

            locProjMat = GL20C.glGetUniformLocation(program, "uProjMat");
            int locTex = GL20C.glGetUniformLocation(program, "uTex");
            GL20C.glUseProgram(program);
            if (locTex >= 0) {
                GL20C.glUniform1i(locTex, 0);
            }
            ProgramManager.m_85578_(0);
            ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
            ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);

            vao = GL30C.glGenVertexArrays();
            vbo = GL15C.glGenBuffers();
            ebo = GL15C.glGenBuffers();

            GlStateManager._glBindVertexArray(vao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, VBO_CAPACITY, GL15C.GL_STREAM_DRAW);

            ShortBuffer idx = ByteBuffer.allocateDirect(MAX_QUADS * 6 * 2)
                    .order(ByteOrder.nativeOrder())
                    .asShortBuffer();
            for (int q = 0; q < MAX_QUADS; q++) {
                int base = q * 4;
                idx.put((short) base);
                idx.put((short) (base + 1));
                idx.put((short) (base + 2));
                idx.put((short) (base + 2));
                idx.put((short) (base + 3));
                idx.put((short) base);
            }
            idx.flip();
            GL15C.glBindBuffer(GL15C.GL_ELEMENT_ARRAY_BUFFER, ebo);
            GL15C.glBufferData(GL15C.GL_ELEMENT_ARRAY_BUFFER, idx, GL15C.GL_STATIC_DRAW);

            GL20C.glEnableVertexAttribArray(0);
            GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, VERTEX_STRIDE, 0L);
            GL20C.glEnableVertexAttribArray(1);
            GL20C.glVertexAttribPointer(1, 4, GL11C.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE, 12L);
            GL20C.glEnableVertexAttribArray(2);
            GL20C.glVertexAttribPointer(2, 2, GL11C.GL_FLOAT, false, VERTEX_STRIDE, 16L);
            GL20C.glEnableVertexAttribArray(3);
            GL20C.glVertexAttribPointer(3, 1, GL11C.GL_FLOAT, false, VERTEX_STRIDE, 24L);

            GlStateManager._glBindVertexArray(0);
            BufferUploader.m_231208_();
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);

            staging = ByteBuffer.allocateDirect(VBO_CAPACITY).order(ByteOrder.nativeOrder());
            vboQuadOffset = 0;
            glReady = true;
            return true;
        } catch (Throwable t) {
            if (vs != 0) GL20C.glDeleteShader(vs);
            if (fs != 0) GL20C.glDeleteShader(fs);
            destroyGl();
            glFailed = true;
            latch(t);
            return false;
        }
    }

    private static int compileShader(int type, String src) {
        int id = GL20C.glCreateShader(type);
        GL20C.glShaderSource(id, src);
        GL20C.glCompileShader(id);
        if (GL20C.glGetShaderi(id, GL20C.GL_COMPILE_STATUS) == GL11C.GL_FALSE) {
            String log = GL20C.glGetShaderInfoLog(id);
            GL20C.glDeleteShader(id);
            throw new IllegalStateException("HUD shader compile failed: " + log);
        }
        return id;
    }

    private static void destroyGl() {
        glReady = false;
        locProjMat = -1;
        vboQuadOffset = 0;
        if (vao != 0) {
            GL30C.glDeleteVertexArrays(vao);
            vao = 0;
        }
        if (vbo != 0) {
            GL15C.glDeleteBuffers(vbo);
            vbo = 0;
        }
        if (ebo != 0) {
            GL15C.glDeleteBuffers(ebo);
            ebo = 0;
        }
        if (program != 0) {
            GL20C.glDeleteProgram(program);
            program = 0;
        }
    }

    private static void latch(Throwable t) {
        if (!latched) {
            latched = true;
            hudActive = false;
            Tangyuan.LOG.warn("[Tangyuan] HUD 2D GPU batch pipeline latched off; falling back to vanilla GUI rendering", t);
        }
    }
}
