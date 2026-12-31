package tangyuan.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.hud.HudBatchPipeline;

@Mixin(value = MultiBufferSource.BufferSource.class, priority = 1500, remap = false)
abstract class BufferSourceMixin {
    @Inject(
            method = "m_6299_(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
            at = @At("RETURN")
    )
    private void tangyuan$onGetBuffer(RenderType renderType, CallbackInfoReturnable<VertexConsumer> cir) {
        TangyuanWorldContext.onGetBuffer((MultiBufferSource.BufferSource) (Object) this, renderType, cir.getReturnValue());
    }

    @Inject(method = "m_109911_()V", at = @At("HEAD"))
    private void tangyuan$onEndBatch(CallbackInfo ci) {
        HudBatchPipeline.onBufferSourceEndBatch();
        TangyuanWorldContext.flushForBufferSource((MultiBufferSource.BufferSource) (Object) this);
    }
}
