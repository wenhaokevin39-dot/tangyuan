package tangyuan.mixin;

import com.mojang.blaze3d.shaders.BlendMode;
import net.minecraft.client.renderer.ShaderInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ShaderInstance.class, remap = false)
public interface ShaderInstanceAccessor {
    @Accessor("f_173302_")
    BlendMode tangyuan$blend();

    @Accessor("f_173327_")
    static void tangyuan$setLastProgramId(int id) {
        throw new AssertionError();
    }

    @Accessor("f_173326_")
    static void tangyuan$setLastAppliedShader(ShaderInstance shader) {
        throw new AssertionError();
    }
}
