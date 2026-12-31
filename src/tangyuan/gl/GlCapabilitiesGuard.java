package tangyuan.gl;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GLCapabilities;
import tangyuan.Tangyuan;

/**
 * Single authoritative, zero-per-frame-overhead OpenGL 4.3+ capability gate.
 * Probes once on the render thread after a GL context is current and latches either
 * SUPPORTED or UNSUPPORTED so drivers below OpenGL 4.3 (e.g. macOS 4.1 / legacy iGPUs)
 * cleanly fall back to vanilla rendering with a single log warning and one chat notice.
 */
public final class GlCapabilitiesGuard {
    public static final int UNKNOWN = 0;
    public static final int SUPPORTED = 1;
    public static final int UNSUPPORTED = 2;

    /** Rigged bone SSBO uses binding = 7, so at least 8 SSBO bindings are required. */
    public static final int MIN_SSBO_BINDINGS = 8;

    private static volatile int state = UNKNOWN;
    private static volatile String detectedVersion = "unknown";
    private static volatile String detectedRenderer = "unknown";
    private static volatile String unsupportedReason = "";
    private static final AtomicBoolean chatNotified = new AtomicBoolean(false);

    private GlCapabilitiesGuard() {
    }

    private static String safe(String value) {
        return (value == null || value.isBlank()) ? "unknown" : value.trim();
    }

    /**
     * Pure capability evaluation helper (unit-testable without a GL context).
     *
     * @return {@code null} when supported, or a human-readable unsupported summary.
     */
    static String evaluate(boolean openGl43, int maxSsboBindings, String glVersion, String glRenderer) {
        if (openGl43 && maxSsboBindings >= MIN_SSBO_BINDINGS) {
            return null;
        }
        String ver = safe(glVersion);
        String ren = safe(glRenderer);
        if (!openGl43) {
            return "OpenGL 4.3+ required, detected " + ver + " (" + ren + ")";
        }
        return "OpenGL 4.3 SSBO bindings >= " + MIN_SSBO_BINDINGS
                + " required, detected " + maxSsboBindings + " (" + ver + " / " + ren + ")";
    }

    public static boolean isSupported() {
        int s = state;
        if (s == SUPPORTED) return true;
        if (s == UNSUPPORTED) return false;
        if (RenderSystem.isOnRenderThread()) {
            probeOnRenderThread();
            return state != UNSUPPORTED;
        }
        return true;
    }

    public static boolean isUnsupported() {
        if (state == UNKNOWN && RenderSystem.isOnRenderThread()) {
            probeOnRenderThread();
        }
        return state == UNSUPPORTED;
    }

    public static void probeOnRenderThread() {
        if (state != UNKNOWN) {
            return;
        }
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps == null) {
                return;
            }
            String ver = GL11C.glGetString(GL11C.GL_VERSION);
            String ren = GL11C.glGetString(GL11C.GL_RENDERER);
            boolean gl43 = caps.OpenGL43;
            int ssbo = gl43 ? GL11C.glGetInteger(GL43C.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS) : 0;
            applyProbeResult(gl43, ssbo, ver, ren);
        } catch (IllegalStateException noContextYet) {
            // Leave state = UNKNOWN so we probe once a GL context is actually current.
        } catch (Throwable t) {
            synchronized (GlCapabilitiesGuard.class) {
                if (state == UNKNOWN) {
                    String reason = "OpenGL capability probe failed: " + t.getClass().getSimpleName();
                    unsupportedReason = reason;
                    state = UNSUPPORTED;
                    Tangyuan.LOG.warn("[Tangyuan] {}; Tangyuan GPU pipelines have automatically entered safe vanilla fallback mode.", reason);
                }
            }
        }
    }

    static synchronized void applyProbeResult(boolean gl43, int maxSsboBindings, String glVersion, String glRenderer) {
        detectedVersion = safe(glVersion);
        detectedRenderer = safe(glRenderer);
        String reason = evaluate(gl43, maxSsboBindings, glVersion, glRenderer);
        if (reason == null) {
            unsupportedReason = "";
            state = SUPPORTED;
        } else {
            boolean shouldLog = (state != UNSUPPORTED);
            unsupportedReason = reason;
            state = UNSUPPORTED;
            if (shouldLog) {
                Tangyuan.LOG.warn("[Tangyuan] {}; Tangyuan GPU pipelines have automatically entered safe vanilla fallback mode.", reason);
            }
        }
    }

    public static void maybeNotifyPlayerInChat() {
        if (!isUnsupported()) {
            return;
        }
        try {
            Minecraft mc = Minecraft.m_91087_();
            if (mc == null || mc.f_91065_ == null || mc.f_91065_.m_93076_() == null) {
                return;
            }
            if (!chatNotified.compareAndSet(false, true)) {
                return;
            }
            mc.f_91065_.m_93076_().m_93785_(
                    Component.m_237110_("tangyuan.fallback.chat_notice", detectedVersionOrUnknown())
            );
        } catch (Throwable ignored) {
        }
    }

    public static String unsupportedReason() {
        return unsupportedReason;
    }

    public static String detectedVersionOrUnknown() {
        return safe(detectedVersion);
    }

    public static String detectedRendererOrUnknown() {
        return safe(detectedRenderer);
    }

    /** Test-only helper to reset guard state back to UNKNOWN. */
    public static synchronized void resetForTest() {
        state = UNKNOWN;
        detectedVersion = "unknown";
        detectedRenderer = "unknown";
        unsupportedReason = "";
        chatNotified.set(false);
    }

    /** Test-only helper to inject a synthetic probe result without a GL context. */
    public static synchronized void setForTest(boolean gl43, int maxSsboBindings, String ver, String ren) {
        state = UNKNOWN;
        chatNotified.set(false);
        applyProbeResult(gl43, maxSsboBindings, ver, ren);
    }
}
