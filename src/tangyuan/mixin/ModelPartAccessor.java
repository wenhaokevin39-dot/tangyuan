package tangyuan.mixin;

import java.util.List;
import java.util.Map;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ModelPart.class, remap = false)
public interface ModelPartAccessor {
    @Accessor("f_104212_")
    List<ModelPart.Cube> tangyuan$cubes();

    @Accessor("f_104213_")
    Map<String, ModelPart> tangyuan$children();
}
