package tangyuan.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.gl.IrisBridge;
import tangyuan.hud.HudBatchPipeline;

/**
 * Adapts Oculus's batchedentityrendering FullyBufferedMultiBufferSource, which
 * overrides m_6299_/m_109911_ without calling super and adds endBatchWithType.
 * Priority 1500 runs AFTER AR 1.0.17's FullyBufferedMultiBufferSourceMixin (1000)
 * at @At("RETURN") so we capture the exact VertexConsumer returned to callers.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.batchedentityrendering.impl.FullyBufferedMultiBufferSource", priority = 1500, remap = false)
abstract class OculusBufferSourceMixin {
    @Shadow(remap = false)
    private boolean isReady;

    @Shadow(remap = false)
    private Map<RenderType, List<?>> typeToSegment;

    @Inject(method = "removeReady()V", at = @At("HEAD"))
    private void tangyuan$onOculusRemoveReady(CallbackInfo ci) {
        if (this.isReady && this.typeToSegment != null && !this.typeToSegment.isEmpty()) {
            IrisBridge.releaseUnreleasedOculusSegments(this.typeToSegment);
        }
    }

    @Inject(
            method = "m_6299_(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
            at = @At("RETURN")
    )
    private void tangyuan$onOculusGetBuffer(RenderType renderType, CallbackInfoReturnable<VertexConsumer> cir) {
        TangyuanWorldContext.onGetBuffer((MultiBufferSource.BufferSource) (Object) this, renderType, cir.getReturnValue());
    }

    @Inject(method = "m_109911_()V", at = @At("HEAD"))
    private void tangyuan$onOculusEndBatch(CallbackInfo ci) {
        HudBatchPipeline.onBufferSourceEndBatch();
        TangyuanWorldContext.flushForBufferSource((MultiBufferSource.BufferSource) (Object) this);
    }

    @Inject(
            method = "endBatchWithType(Lnet/irisshaders/batchedentityrendering/impl/TransparencyType;)V",
            at = @At("HEAD")
    )
    private void tangyuan$onOculusEndBatchWithType(@Coerce Object transparencyType, CallbackInfo ci) {
        TangyuanWorldContext.flushForBufferSourceWithType((MultiBufferSource.BufferSource) (Object) this, transparencyType);
    }
}
