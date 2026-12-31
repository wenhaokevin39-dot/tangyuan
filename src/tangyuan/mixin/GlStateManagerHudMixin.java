package tangyuan.mixin;

import com.mojang.blaze3d.platform.GlStateManager;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.hud.HudBatchPipeline;

/**
 * Flushes pending HUD quads and deferred fonts before actual GL state transitions
 * during ForgeGui.render(). Boolean toggles are handled by GlStateManagerBooleanStateMixin;
 * cached state setters inject strictly before their guard-protected PUTFIELD.
 */
@Mixin(value = GlStateManager.class, remap = false)
abstract class GlStateManagerHudMixin {
    @Inject(
            method = "_blendFunc(II)V",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/blaze3d/platform/GlStateManager$BlendState;f_84578_:I",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.BEFORE
            )
    )
    private static void tangyuan$onBlendFunc(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(
            method = "_blendFuncSeparate(IIII)V",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/blaze3d/platform/GlStateManager$BlendState;f_84578_:I",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.BEFORE
            )
    )
    private static void tangyuan$onBlendFuncSeparate(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(method = "_blendEquation(I)V", at = @At("HEAD"))
    private static void tangyuan$onBlendEquation(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(
            method = "_depthMask(Z)V",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/blaze3d/platform/GlStateManager$DepthState;f_84627_:Z",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.BEFORE
            )
    )
    private static void tangyuan$onDepthMask(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(
            method = "_depthFunc(I)V",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/blaze3d/platform/GlStateManager$DepthState;f_84628_:I",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.BEFORE
            )
    )
    private static void tangyuan$onDepthFunc(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(method = "_scissorBox(IIII)V", at = @At("HEAD"))
    private static void tangyuan$onScissorBox(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(
            method = "_colorMask(ZZZZ)V",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/blaze3d/platform/GlStateManager$ColorMask;f_84608_:Z",
                    opcode = Opcodes.PUTFIELD,
                    shift = At.Shift.BEFORE
            )
    )
    private static void tangyuan$onColorMask(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(method = "_glBindFramebuffer(II)V", at = @At("HEAD"))
    private static void tangyuan$onBindFramebuffer(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(method = "_viewport(IIII)V", at = @At("HEAD"))
    private static void tangyuan$onViewport(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }

    @Inject(method = "_clear(IZ)V", at = @At("HEAD"))
    private static void tangyuan$onClear(CallbackInfo ci) {
        HudBatchPipeline.onGlStateChange();
    }
}
