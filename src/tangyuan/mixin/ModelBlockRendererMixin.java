package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.model.data.ModelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.vanilla.BakedModelPipeline;

/**
 * Priority 500 executes BEFORE Embeddium (1000) and AR (800) at @At("HEAD").
 */
@Mixin(value = ModelBlockRenderer.class, priority = 500, remap = false)
abstract class ModelBlockRendererMixin {
    @Inject(
            method = "renderModel(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/resources/model/BakedModel;FFFIILnet/minecraftforge/client/model/data/ModelData;Lnet/minecraft/client/renderer/RenderType;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$renderBlockModel(
            PoseStack.Pose pose,
            VertexConsumer consumer,
            BlockState state,
            BakedModel model,
            float red,
            float green,
            float blue,
            int packedLight,
            int packedOverlay,
            ModelData modelData,
            RenderType renderType,
            CallbackInfo ci
    ) {
        if (BakedModelPipeline.tryRenderBlockModel(pose, consumer, model, red, green, blue, packedLight, packedOverlay)) {
            ci.cancel();
        }
    }
}
