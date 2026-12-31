package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.api.TangyuanEngine;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.ShadowCuller;
import tangyuan.profile.RenderProfiler;
import tangyuan.vanilla.BannerSnapshotCache;
import tangyuan.vanilla.VanillaModelPipeline;

@Mixin(value = BlockEntityRenderDispatcher.class, remap = false)
abstract class BlockEntityDispatchMixin {
    @Inject(
            method = "m_112267_(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$dispatch(BlockEntity be, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, CallbackInfo ci) {
        if (TangyuanEngine.shouldSkipBlockEntity(be)) {
            ci.cancel();
            return;
        }
        RenderProfiler.onBlockEntityDispatch(be);
        BannerSnapshotCache.enterDispatch(bufferSource);
    }

    @Inject(
            method = "m_112267_(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V",
            at = @At("RETURN")
    )
    private void tangyuan$dispatchExit(CallbackInfo ci) {
        BannerSnapshotCache.exitDispatch();
    }

    @Inject(
            method = "m_112284_(Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private static void tangyuan$enterRender(BlockEntityRenderer<?> renderer, BlockEntity be, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, CallbackInfo ci) {
        if (!ShadowCuller.shouldRenderBlockEntity(be) || !HiZVisibility.checkAndQueueBlockEntity(renderer, be)) {
            ci.cancel();
            return;
        }
        RenderProfiler.enterBlockEntityRender(renderer, be);
        if (BannerSnapshotCache.tryReplayOrBeginRecord(renderer, be, partialTick, poseStack, bufferSource)) {
            RenderProfiler.exitBlockEntityRender();
            ci.cancel();
            return;
        }
        VanillaModelPipeline.enterBlockEntityRender(be);
    }

    @Inject(
            method = "m_112284_(Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V",
            at = @At("RETURN")
    )
    private static void tangyuan$exitRender(CallbackInfo ci) {
        BannerSnapshotCache.finishRecording();
        VanillaModelPipeline.exitBlockEntityRender();
        RenderProfiler.exitBlockEntityRender();
    }
}
