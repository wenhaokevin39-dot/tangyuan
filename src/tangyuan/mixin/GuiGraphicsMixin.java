package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import tangyuan.hud.HudBatchPipeline;

/**
 * Routes GuiGraphics blits, gui fills, and fillGradients into HudBatchPipeline
 * during ForgeGui.render(), coalesces unmanaged drawString flushes, and inserts
 * ordering barriers on explicit flushes, color/scissor changes, and item renders.
 */
@Mixin(value = GuiGraphics.class, remap = false)
abstract class GuiGraphicsMixin {
    @Shadow
    private boolean f_285610_;

    @Shadow
    @Final
    private PoseStack f_279612_;

    @Inject(
            method = "m_280444_(Lnet/minecraft/resources/ResourceLocation;IIIIIFFFF)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$innerBlit(
            ResourceLocation loc,
            int x1, int x2, int y1, int y2, int z,
            float u0, float u1, float v0, float v1,
            CallbackInfo ci
    ) {
        if (HudBatchPipeline.submitBlit(this.f_279612_, loc, x1, x2, y1, y2, z, u0, u1, v0, v1)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "m_280479_(Lnet/minecraft/resources/ResourceLocation;IIIIIFFFFFFFF)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$innerBlitColor(
            ResourceLocation loc,
            int x1, int x2, int y1, int y2, int z,
            float u0, float u1, float v0, float v1,
            float r, float g, float b, float a,
            CallbackInfo ci
    ) {
        if (HudBatchPipeline.submitBlitColor(this.f_279612_, loc, x1, x2, y1, y2, z, u0, u1, v0, v1, r, g, b, a)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "m_285795_(Lnet/minecraft/client/renderer/RenderType;IIIIII)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$fill(
            RenderType rt,
            int x1, int y1, int x2, int y2, int z, int color,
            CallbackInfo ci
    ) {
        if (HudBatchPipeline.submitFill(this.f_279612_, rt, x1, y1, x2, y2, z, color)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "m_285978_(Lnet/minecraft/client/renderer/RenderType;IIIIIII)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$fillGradient(
            RenderType rt,
            int x1, int y1, int x2, int y2, int z, int colorFrom, int colorTo,
            CallbackInfo ci
    ) {
        if (HudBatchPipeline.submitFillGradient(this.f_279612_, rt, x1, y1, x2, y2, z, colorFrom, colorTo)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "drawString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;FFIZ)I",
            at = @At("HEAD")
    )
    private void tangyuan$drawStringEnter(CallbackInfoReturnable<Integer> cir) {
        HudBatchPipeline.enterDrawString();
    }

    @Inject(
            method = "drawString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;FFIZ)I",
            at = @At("RETURN")
    )
    private void tangyuan$drawStringExit(CallbackInfoReturnable<Integer> cir) {
        HudBatchPipeline.exitDrawString();
    }

    @Inject(
            method = "drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;FFIZ)I",
            at = @At("HEAD")
    )
    private void tangyuan$drawFormattedEnter(CallbackInfoReturnable<Integer> cir) {
        HudBatchPipeline.enterDrawString();
    }

    @Inject(
            method = "drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;FFIZ)I",
            at = @At("RETURN")
    )
    private void tangyuan$drawFormattedExit(CallbackInfoReturnable<Integer> cir) {
        HudBatchPipeline.exitDrawString();
    }

    @Inject(method = "m_286081_()V", at = @At("HEAD"), cancellable = true)
    private void tangyuan$deferFlushIfUnmanaged(CallbackInfo ci) {
        if (HudBatchPipeline.shouldDeferFlushIfUnmanaged((GuiGraphics) (Object) this, this.f_285610_)) {
            ci.cancel();
        }
    }

    @Inject(method = "m_280262_()V", at = @At("HEAD"))
    private void tangyuan$onFlush(CallbackInfo ci) {
        HudBatchPipeline.onGuiGraphicsBarrier();
    }

    @Inject(method = "m_280246_(FFFF)V", at = @At("HEAD"))
    private void tangyuan$onSetColor(float r, float g, float b, float a, CallbackInfo ci) {
        HudBatchPipeline.onSetColor(r, g, b, a);
    }

    @Inject(method = "m_280185_(Lnet/minecraft/client/gui/navigation/ScreenRectangle;)V", at = @At("HEAD"))
    private void tangyuan$onApplyScissor(CallbackInfo ci) {
        HudBatchPipeline.onGuiGraphicsBarrier();
    }

    @Inject(
            method = "m_280405_(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;IIII)V",
            at = @At("HEAD")
    )
    private void tangyuan$onRenderItem(CallbackInfo ci) {
        HudBatchPipeline.onRenderItem();
    }
}
