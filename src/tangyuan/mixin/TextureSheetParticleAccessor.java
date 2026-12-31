package tangyuan.mixin;

import net.minecraft.client.particle.TextureSheetParticle;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = TextureSheetParticle.class, remap = false)
public interface TextureSheetParticleAccessor {
    @Accessor("f_108321_")
    TextureAtlasSprite tangyuan$sprite();
}
