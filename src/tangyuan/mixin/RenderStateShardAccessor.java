package tangyuan.mixin;

import net.minecraft.client.renderer.RenderStateShard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RenderStateShard.class, remap = false)
public interface RenderStateShardAccessor {
    @Accessor("f_110133_")
    String tangyuan$name();
}
