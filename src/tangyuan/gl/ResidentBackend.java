package tangyuan.gl;

import java.util.List;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import tangyuan.core.RenderPass;

/**
 * Internal SPI decoupling Tangyuan's resident GPU submission backend (Vanilla vs future Oculus/Iris)
 * from StreamingBackend's RenderPass scheduling, RenderType lifecycle, and CPU fallback packing.
 */
interface ResidentBackend {
    String name();

    boolean isAvailable(int residentBytes);

    void setProjection(Matrix4f projection);

    default void beginFlush() {
    }

    default void endFlush() {
    }

    default void releaseResident() {
    }

    /**
     * Attempts to draw {@code visible} using this resident GPU backend.
     * Caller owns {@code rt.setupRenderState()}/{@code clearRenderState()} and guarantees render thread.
     * Returning {@code false} leaves ownership with StreamingBackend for per-material CPU fallback.
     */
    boolean tryDraw(
            RenderType rt,
            ShaderInstance shader,
            List<RenderPass.Part> visible,
            boolean transformNormal,
            boolean rigged,
            int residentBytes,
            RenderPass.Stats stats
    );

    default boolean tryDrawKinetic(
            RenderType rt,
            ShaderInstance shader,
            List<RenderPass.KineticSubmission> items,
            boolean transformNormal,
            int residentBytes,
            RenderPass.Stats stats
    ) {
        return false;
    }

    Resident geometry();

    long stagingBytes();

    boolean isStagingManaged();

    void releaseFrameStaging();

    long vramBytes();

    long perProgramFallbacks();

    void reset();
}
