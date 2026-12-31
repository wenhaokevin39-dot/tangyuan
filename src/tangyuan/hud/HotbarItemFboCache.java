package tangyuan.hud;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.nio.ByteBuffer;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;
import tangyuan.Tangyuan;

/**
 * Universal 10-slot atlas FBO cache for hotbar + offhand 3D item icons (Gui.renderSlot).
 * Refreshes every 50 ms (20 TPS) for animated sprites/BEWLRs and bypasses cleanly for
 * pickup-bounce, glint/foil, scissor, tinted shader color, or non-main render targets.
 */
public final class HotbarItemFboCache {
    private static final int SLOT_COUNT = 10;
    private static final int PAD = 2;
    private static final int TILE_GUI = 16 + 2 * PAD; // 20
    private static final long REFRESH_NS = 50_000_000L; // 50 ms

    private static final class SlotEntry {
        Item item;
        int damage;
        int count;
        CompoundTag tagCopy;
        int tagHash;
        long lastCaptureNs;
        boolean valid;

        void clear() {
            item = null;
            damage = 0;
            count = 0;
            tagCopy = null;
            tagHash = 0;
            lastCaptureNs = 0L;
            valid = false;
        }
    }

    private static final SlotEntry[] SLOTS = new SlotEntry[SLOT_COUNT];
    private static final int[] SAVED_VP = new int[4];
    private static final Matrix4f SAVED_PROJ = new Matrix4f();
    private static final Matrix4f TILE_PROJ = new Matrix4f();

    static {
        for (int i = 0; i < SLOT_COUNT; i++) {
            SLOTS[i] = new SlotEntry();
        }
    }

    private static boolean capturing;
    private static volatile boolean latched;
    private static int fbo;
    private static int colorTex;
    private static int depthRbo;
    private static int cachedSlotPx;

    // Window telemetry counters
    private static volatile long winHits;
    private static volatile long winMisses;
    private static volatile long winBypasses;
    private static volatile long winFallbacks;
    // Cumulative counters (never reset by beginWindow)
    private static long totalHits;
    private static long totalMisses;

    private HotbarItemFboCache() {
    }

    public static void beginWindow() {
        winHits = 0L;
        winMisses = 0L;
        winBypasses = 0L;
        winFallbacks = 0L;
    }

    public static void resetCountersAndLatch() {
        latched = false;
        beginWindow();
        invalidateAllSlots();
    }

    public static long winHits() {
        return winHits;
    }

    public static long winMisses() {
        return winMisses;
    }

    public static long winBypasses() {
        return winBypasses;
    }

    public static long winFallbacks() {
        return winFallbacks;
    }

    public static long vramBytes() {
        return (fbo != 0 && cachedSlotPx > 0) ? 8L * SLOT_COUNT * cachedSlotPx * cachedSlotPx : 0L;
    }

    public static int validSlotCount() {
        int n = 0;
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (SLOTS[i].valid) n++;
        }
        return n;
    }

    public static double hitRate() {
        long total = totalHits + totalMisses;
        return total > 0L ? (double) totalHits / (double) total : -1.0;
    }

    public static void invalidateAllSlots() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            SLOTS[i].clear();
        }
    }

    public static void destroyGl() {
        invalidateAllSlots();
        cachedSlotPx = 0;
        if (!RenderSystem.isOnRenderThread()) {
            fbo = 0;
            colorTex = 0;
            depthRbo = 0;
            return;
        }
        if (fbo != 0) {
            GL30C.glDeleteFramebuffers(fbo);
            fbo = 0;
        }
        if (colorTex != 0) {
            GL11C.glDeleteTextures(colorTex);
            colorTex = 0;
        }
        if (depthRbo != 0) {
            GL30C.glDeleteRenderbuffers(depthRbo);
            depthRbo = 0;
        }
    }

    public static void renderHotbarItem(
            GuiGraphics gui,
            LivingEntity entity,
            ItemStack stack,
            int x,
            int y,
            int seed
    ) {
        if (capturing) {
            gui.m_280638_(entity, stack, x, y, seed);
            return;
        }
        if (!HudBatchPipeline.isActive() || latched || stack == null || stack.m_41619_()) {
            winBypasses++;
            gui.m_280638_(entity, stack, x, y, seed);
            return;
        }
        if (seed < 1 || seed > SLOT_COUNT
                || stack.m_41612_() > 0
                || stack.m_41790_()
                || GL11C.glIsEnabled(GL11C.GL_SCISSOR_TEST)) {
            winBypasses++;
            gui.m_280638_(entity, stack, x, y, seed);
            return;
        }
        float[] sc = RenderSystem.getShaderColor();
        if (sc[0] != 1.0f || sc[1] != 1.0f || sc[2] != 1.0f || sc[3] != 1.0f) {
            winBypasses++;
            gui.m_280638_(entity, stack, x, y, seed);
            return;
        }
        Minecraft mc = Minecraft.m_91087_();
        if (mc == null || mc.m_91385_() == null) {
            winBypasses++;
            gui.m_280638_(entity, stack, x, y, seed);
            return;
        }
        int activeDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        if (activeDrawFbo != mc.m_91385_().f_83920_) {
            winBypasses++;
            gui.m_280638_(entity, stack, x, y, seed);
            return;
        }

        try {
            double guiScale = mc.m_91268_().m_85449_();
            if (guiScale <= 0.0) guiScale = 1.0;
            int slotPx = Math.max(20, Math.min(160, (int) Math.ceil(TILE_GUI * guiScale)));
            if (!ensureAtlas(mc, slotPx)) {
                winFallbacks++;
                gui.m_280638_(entity, stack, x, y, seed);
                return;
            }

            int slotIdx = seed - 1;
            SlotEntry entry = SLOTS[slotIdx];
            Item curItem = stack.m_41720_();
            int curDamage = stack.m_41773_();
            int curCount = stack.m_41613_();
            CompoundTag curTag = stack.m_41783_();
            int curTagHash = (curTag == null) ? 0 : curTag.hashCode();
            long now = System.nanoTime();

            boolean hit = entry.valid
                    && entry.item == curItem
                    && entry.damage == curDamage
                    && entry.count == curCount
                    && entry.tagHash == curTagHash
                    && (curTag == null ? entry.tagCopy == null : Objects.equals(entry.tagCopy, curTag))
                    && (now - entry.lastCaptureNs) < REFRESH_NS;

            if (hit) {
                winHits++;
                totalHits++;
            } else {
                winMisses++;
                totalMisses++;
                HudBatchPipeline.flushBarrier();
                gui.m_280262_();

                SAVED_PROJ.set(RenderSystem.getProjectionMatrix());
                VertexSorting savedSorting = RenderSystem.getVertexSorting();
                GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, SAVED_VP);
                boolean prevBlend = GL11C.glIsEnabled(GL11C.GL_BLEND);
                boolean prevDepth = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
                boolean prevDepthWrite = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);

                capturing = true;
                try {
                    GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
                    int vx = slotIdx * slotPx;
                    GlStateManager._viewport(vx, 0, slotPx, slotPx);
                    GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
                    GL11C.glScissor(vx, 0, slotPx, slotPx);

                    RenderSystem.colorMask(true, true, true, true);
                    RenderSystem.depthMask(true);
                    RenderSystem.clearColor(0.0f, 0.0f, 0.0f, 0.0f);
                    RenderSystem.clearDepth(1.0);
                    RenderSystem.clear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT, Minecraft.f_91002_);

                    TILE_PROJ.set(SAVED_PROJ);
                    TILE_PROJ.m00(2.0f / (float) TILE_GUI);
                    TILE_PROJ.m11(-2.0f / (float) TILE_GUI);
                    TILE_PROJ.m30(-1.0f);
                    TILE_PROJ.m31(1.0f);
                    RenderSystem.setProjectionMatrix(TILE_PROJ, VertexSorting.f_276633_);

                    PoseStack pose = gui.m_280168_();
                    pose.m_85836_();
                    try {
                        pose.m_85850_().m_252922_().identity();
                        pose.m_85850_().m_252943_().identity();
                        gui.m_280638_(entity, stack, PAD, PAD, seed);
                    } finally {
                        pose.m_85849_();
                    }
                } finally {
                    capturing = false;
                    GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
                    mc.m_91385_().m_83947_(false);
                    GlStateManager._viewport(SAVED_VP[0], SAVED_VP[1], SAVED_VP[2], SAVED_VP[3]);
                    RenderSystem.setProjectionMatrix(SAVED_PROJ, savedSorting);
                    if (prevBlend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
                    if (prevDepth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
                    RenderSystem.depthMask(prevDepthWrite);
                    RenderSystem.defaultBlendFunc();
                }

                entry.item = curItem;
                entry.damage = curDamage;
                entry.count = curCount;
                entry.tagCopy = (curTag == null) ? null : curTag.m_6426_();
                entry.tagHash = curTagHash;
                entry.lastCaptureNs = now;
                entry.valid = true;
            }

            float u0 = (float) slotIdx / (float) SLOT_COUNT;
            float u1 = (float) (slotIdx + 1) / (float) SLOT_COUNT;
            if (!HudBatchPipeline.submitPremulTexQuad(
                    gui.m_280168_(), colorTex,
                    (float) (x - PAD), (float) (x + 16 + PAD),
                    (float) (y - PAD), (float) (y + 16 + PAD),
                    150.0f, u0, u1, 1.0f, 0.0f)) {
                winFallbacks++;
                gui.m_280638_(entity, stack, x, y, seed);
            }
        } catch (Throwable t) {
            winFallbacks++;
            if (!latched) {
                latched = true;
                Tangyuan.LOG.warn("[Tangyuan] HotbarItemFboCache latched off; falling back to live item rendering", t);
            }
            destroyGl();
            gui.m_280638_(entity, stack, x, y, seed);
        }
    }

    private static boolean ensureAtlas(Minecraft mc, int slotPx) {
        if (fbo != 0 && colorTex != 0 && depthRbo != 0 && cachedSlotPx == slotPx) {
            return true;
        }
        destroyGl();
        int atlasW = slotPx * SLOT_COUNT;
        int atlasH = slotPx;
        try {
            fbo = GL30C.glGenFramebuffers();
            colorTex = GL11C.glGenTextures();
            depthRbo = GL30C.glGenRenderbuffers();

            int prevActiveTex = GlStateManager._getActiveTexture();
            GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
            GlStateManager._bindTexture(colorTex);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, atlasW, atlasH, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            GlStateManager._bindTexture(0);
            GlStateManager._activeTexture(prevActiveTex);

            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, depthRbo);
            GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL30C.GL_DEPTH_COMPONENT24, atlasW, atlasH);
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, 0);

            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
            GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL11C.GL_TEXTURE_2D, colorTex, 0);
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_RENDERBUFFER, depthRbo);

            int status = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER);
            mc.m_91385_().m_83947_(false);
            if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
                destroyGl();
                latched = true;
                return false;
            }
            cachedSlotPx = slotPx;
            invalidateAllSlots();
            return true;
        } catch (Throwable t) {
            mc.m_91385_().m_83947_(false);
            destroyGl();
            latched = true;
            return false;
        }
    }
}
