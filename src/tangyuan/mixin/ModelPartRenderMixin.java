package tangyuan.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.vanilla.CachedModelPart;
import tangyuan.vanilla.ModelPartMesher;
import tangyuan.vanilla.VanillaModelPipeline;

/**
 * In Sponge Mixin 0.8.5, mixins are applied in ascending priority order and each
 * {@code @At("HEAD")} injector inserts before the same original first instruction,
 * so LOWER priority executes FIRST at HEAD. Accelerated Rendering 1.0.17's
 * {@code ModelPartMixin} uses priority 800, so this mixin MUST use priority &lt; 800
 * (500) to intercept {@code ModelPart.m_104306_} before AR cancels it.
 * Only cancels when VanillaModelPipeline atomically submits the entire visible ModelPart subtree.
 */
@Mixin(value = ModelPart.class, priority = 500, remap = false)
abstract class ModelPartRenderMixin implements CachedModelPart {
    @Unique
    private ModelPartMesher.CachedEntry tangyuan$plainEntry;

    @Override
    public ModelPartMesher.CachedEntry tangyuan$getPlainEntry() {
        return tangyuan$plainEntry;
    }

    @Override
    public void tangyuan$setPlainEntry(ModelPartMesher.CachedEntry entry) {
        this.tangyuan$plainEntry = entry;
    }
    @Inject(
            method = "m_104306_(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$renderModelPart(
            PoseStack poseStack,
            VertexConsumer consumer,
            int packedLight,
            int packedOverlay,
            float red,
            float green,
            float blue,
            float alpha,
            CallbackInfo ci
    ) {
        if (VanillaModelPipeline.tryRenderModelPart(
                (ModelPart) (Object) this,
                poseStack,
                consumer,
                packedLight,
                packedOverlay,
                red,
                green,
                blue,
                alpha
        )) {
            ci.cancel();
        }
    }
}
