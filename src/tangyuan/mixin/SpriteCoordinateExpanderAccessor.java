package tangyuan.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = SpriteCoordinateExpander.class, remap = false)
public interface SpriteCoordinateExpanderAccessor {
    @Accessor("f_110795_")
    VertexConsumer tangyuan$delegate();

    @Accessor("f_110796_")
    TextureAtlasSprite tangyuan$sprite();
}
