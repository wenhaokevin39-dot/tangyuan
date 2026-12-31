package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.Map;
import java.util.Queue;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.gl.ParticleGpuPipeline;

/**
 * Intercepts standard billboard particle queues in Forge's ParticleEngine.render(...)
 * while preserving Oculus MixinParticleEngine's keySet()/setShader() redirects and
 * leaving custom ParticleRenderTypes and non-billboard Particle subclasses untouched.
 */
@Mixin(value = ParticleEngine.class, remap = false)
abstract class ParticleEngineMixin {
    @Inject(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At("HEAD")
    )
    private void tangyuan$beginParticles(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum frustum,
            CallbackInfo ci
    ) {
        ParticleGpuPipeline.beginEngineRender(camera, partialTick, frustum);
    }

    @Redirect(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"
            )
    )
    private Object tangyuan$interceptQueue(Map<ParticleRenderType, Queue<Particle>> map, Object key) {
        Queue<Particle> queue = map.get(key);
        return ParticleGpuPipeline.interceptQueue(key, queue);
    }

    @Inject(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At("RETURN")
    )
    private void tangyuan$endParticles(CallbackInfo ci) {
        ParticleGpuPipeline.endEngineRender();
    }
}
