package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.api.TangyuanWorldContext;

/**
 * Priority 1500 runs AFTER Oculus batchedentityrendering.mixin.MixinLevelRenderer (999)
 * at @At("HEAD") so beginLevelRendering() has already replaced the active BufferSource
 * before we capture mc.renderBuffers().m_110104_().
 */
@Mixin(value = LevelRenderer.class, priority = 1500, remap = false)
abstract class LevelRenderWorldMixin {
    @Inject(
            method = "m_109599_(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
            at = @At("HEAD")
    )
    private void tangyuan$beginWorldRender(
            PoseStack poseStack,
            float partialTick,
            long finishNanoTime,
            boolean renderBlockOutline,
            Camera camera,
            GameRenderer gameRenderer,
            LightTexture lightTexture,
            Matrix4f projectionMatrix,
            CallbackInfo ci
    ) {
        Matrix4f viewMat = (poseStack != null) ? poseStack.m_85850_().m_252922_() : null;
        Vec3 camPos = (camera != null) ? camera.m_90583_() : null;
        TangyuanWorldContext.beginWorldRender(
                projectionMatrix,
                viewMat,
                camPos != null ? camPos.f_82479_ : 0.0,
                camPos != null ? camPos.f_82480_ : 0.0,
                camPos != null ? camPos.f_82481_ : 0.0,
                camera != null ? camera.m_90590_() : 0.0f,
                camera != null ? camera.m_90589_() : 0.0f
        );
    }

    @Inject(
            method = "m_109599_(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;m_172993_(Lnet/minecraft/client/renderer/RenderType;Lcom/mojang/blaze3d/vertex/PoseStack;DDDLorg/joml/Matrix4f;)V",
                    ordinal = 2,
                    shift = At.Shift.AFTER
            )
    )
    private void tangyuan$afterOpaqueTerrain(CallbackInfo ci) {
        TangyuanWorldContext.onOpaqueTerrainRendered();
    }

    @Inject(
            method = "m_109599_(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
            at = @At("RETURN")
    )
    private void tangyuan$endWorldRender(CallbackInfo ci) {
        TangyuanWorldContext.endWorldRender();
    }
}
