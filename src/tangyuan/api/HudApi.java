package tangyuan.api;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.RenderType;
import tangyuan.hud.HudBatchPipeline;

/**
 * Public facade for external adapters to submit 2D HUD geometry into Tangyuan's
 * GPU batch pipeline without touching internal packages.
 */
public final class HudApi {
    private HudApi() {
    }

    public static boolean isHudPipelineActive() {
        return HudBatchPipeline.isActive();
    }

    public static boolean submitFillFloat(
            PoseStack poseStack,
            RenderType rt,
            float x1, float y1, float x2, float y2, float z,
            int argb
    ) {
        return HudBatchPipeline.submitFillFloat(poseStack, rt, x1, y1, x2, y2, z, argb);
    }
}
