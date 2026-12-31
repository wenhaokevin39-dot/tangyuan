package tangyuan.mixin;

import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RenderType.class, remap = false)
public interface RenderTypeAccessor {
    @Accessor("f_110393_")
    boolean tangyuan$sortOnUpload();
}
