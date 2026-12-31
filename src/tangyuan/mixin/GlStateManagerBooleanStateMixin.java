package tangyuan.mixin;

import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.hud.HudBatchPipeline;

/**
 * Fires HudBatchPipeline.onGlStateChange() ONLY when a GlStateManager BooleanState
 * actually transitions (strictly before PUTFIELD f_84586_), eliminating batch breaks
 * from redundant no-op enable/disable calls.
 */
@Mixin(targets = "com.mojang.blaze3d.platform.GlStateManager$BooleanState", remap = false)
abstract class GlStateManagerBooleanStateMixin {
    @Inject(
            method = "m_84590_(Z)V",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/blaze3d/platform/GlStateManager$BooleanState;f_84586_:Z",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.BEFORE
            )
    )
    private void tangyuan$onBooleanStateChange(boolean enabled, CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }
}
