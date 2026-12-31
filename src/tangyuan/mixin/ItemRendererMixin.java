package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.color.item.ItemColors;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.BakedModelPipeline;

/**
 * Priority 50 executes BEFORE Flerovium (100), AR (800), and Embeddium (1000)
 * at both @ModifyArgs and @At("HEAD").
 */
@Mixin(value = ItemRenderer.class, priority = 50, remap = false)
abstract class ItemRendererMixin {
    @Shadow
    @Final
    private ItemColors f_115097_;

    @Inject(
            method = "m_115143_(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At("HEAD")
    )
    private void tangyuan$enterItemRender(
            ItemStack stack,
            ItemDisplayContext displayContext,
            boolean leftHand,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int combinedLight,
            int combinedOverlay,
            BakedModel model,
            CallbackInfo ci
    ) {
        tangyuan.profile.SlowCalls.itemBegin(model);
        BakedModelPipeline.enterItemRender(displayContext);
        if (model != null && model.m_7521_() && ArmorStandSnapshotCache.isRecording()) {
            ArmorStandSnapshotCache.abortRecord();
        }
    }

    @Inject(
            method = "m_115143_(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At("RETURN")
    )
    private void tangyuan$exitItemRender(CallbackInfo ci) {
        BakedModelPipeline.exitItemRender();
        tangyuan.profile.SlowCalls.itemEnd();
    }

    @ModifyArgs(
            method = "m_115143_(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/ItemRenderer;m_115189_(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"
            )
    )
    private void tangyuan$interceptRenderModelLists(Args args) {
        BakedModel model = args.get(0);
        ItemStack stack = args.get(1);
        int combinedLight = args.get(2);
        int combinedOverlay = args.get(3);
        PoseStack poseStack = args.get(4);
        VertexConsumer consumer = args.get(5);
        if (BakedModelPipeline.interceptRenderModelLists(model, stack, combinedLight, combinedOverlay, poseStack, consumer, this.f_115097_)) {
            args.set(0, BakedModelPipeline.CONSUMED_SENTINEL);
        }
    }

    @Inject(
            method = "m_115189_(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$renderModelLists(
            BakedModel model,
            ItemStack stack,
            int combinedLight,
            int combinedOverlay,
            PoseStack poseStack,
            VertexConsumer consumer,
            CallbackInfo ci
    ) {
        if (model == BakedModelPipeline.CONSUMED_SENTINEL) {
            ci.cancel();
            return;
        }
        if (BakedModelPipeline.consumeSkipNextModelLists()) {
            return;
        }
        if (BakedModelPipeline.tryRenderItemModel(model, stack, combinedLight, combinedOverlay, poseStack, consumer, this.f_115097_)) {
            ci.cancel();
        }
    }
}
