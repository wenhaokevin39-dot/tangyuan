package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.ShadowCuller;
import tangyuan.profile.RenderProfiler;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.VanillaModelPipeline;

@Mixin(value = EntityRenderDispatcher.class, remap = false)
abstract class EntityDispatchMixin {
    @Inject(
            method = "m_114384_(Lnet/minecraft/world/entity/Entity;DDDFFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$enterEntityRender(Entity entity, double x, double y, double z, float yaw, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight, CallbackInfo ci) {
        if (!ShadowCuller.shouldRenderEntity(entity) || !HiZVisibility.checkAndQueueEntity(entity)) {
            ci.cancel();
            return;
        }
        EntityRenderDispatcher self = (EntityRenderDispatcher) (Object) this;
        RenderProfiler.enterEntityRender(self, entity);
        if (ArmorStandSnapshotCache.tryReplay(self, entity, x, y, z, poseStack, bufferSource, packedLight)) {
            RenderProfiler.exitEntityRender();
            ci.cancel();
            return;
        }
        VanillaModelPipeline.enterEntityRender(entity);
        ArmorStandSnapshotCache.maybeBeginRecord(self, entity, x, y, z, poseStack, bufferSource);
    }

    @Inject(
            method = "m_114384_(Lnet/minecraft/world/entity/Entity;DDDFFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("RETURN")
    )
    private void tangyuan$exitEntityRender(Entity entity, double x, double y, double z, float yaw, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight, CallbackInfo ci) {
        ArmorStandSnapshotCache.endRecordIfActive(entity);
        VanillaModelPipeline.exitEntityRender();
        RenderProfiler.exitEntityRender();
    }
}
