package tangyuan.mixin;

import com.mojang.blaze3d.vertex.BufferUploader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.hud.HudBatchPipeline;

/**
 * Ensures any queued HUD batch or deferred font flush completes before an external
 * BufferUploader draw submits vertices, preserving strict painter's algorithm order.
 */
@Mixin(value = BufferUploader.class, remap = false)
abstract class BufferUploaderMixin {
    @Inject(method = "m_231202_(Lcom/mojang/blaze3d/vertex/BufferBuilder$RenderedBuffer;)V", at = @At("HEAD"))
    private static void tangyuan$beforeDrawWithShader(CallbackInfo ci) {
        HudBatchPipeline.onExternalDraw();
    }

    @Inject(method = "m_231209_(Lcom/mojang/blaze3d/vertex/BufferBuilder$RenderedBuffer;)V", at = @At("HEAD"))
    private static void tangyuan$beforeDraw(CallbackInfo ci) {
        HudBatchPipeline.onExternalDraw();
    }
}
