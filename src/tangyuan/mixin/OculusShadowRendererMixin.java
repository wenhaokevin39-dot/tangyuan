package tangyuan.mixin;

import net.minecraft.client.renderer.RenderBuffers;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.gl.IrisBridge;

/**
 * Hooks Oculus ShadowRenderer.renderShadows so Tangyuan's IrisResidentBackend and
 * ArmorStandSnapshotCache accelerate Shadow Pass entities and block entities using
 * ShadowRenderer.PROJECTION and ShadowRenderer's own FullyBufferedMultiBufferSource.
 * Gated by TangyuanMixinPlugin (only applied when Oculus/Iris is present).
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
abstract class OculusShadowRendererMixin {
    @Shadow
    private RenderBuffers buffers;

    @Inject(
            method = "renderShadows(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;Lnet/minecraft/client/Camera;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/RenderBuffers;m_110104_()Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;",
                    shift = At.Shift.AFTER
            )
    )
    private void tangyuan$beginShadowEntities(CallbackInfo ci) {
        if (this.buffers == null) return;
        Matrix4f shadowProj = IrisBridge.shadowProjection();
        Matrix4f shadowView = IrisBridge.shadowModelView();
        if (shadowProj != null) {
            TangyuanWorldContext.beginShadowPass(shadowProj, shadowView, this.buffers.m_110104_());
        }
    }

    @Inject(
            method = "renderShadows(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;Lnet/minecraft/client/Camera;)V",
            at = @At("RETURN")
    )
    private void tangyuan$endShadowEntities(CallbackInfo ci) {
        TangyuanWorldContext.endShadowPass();
    }
}
