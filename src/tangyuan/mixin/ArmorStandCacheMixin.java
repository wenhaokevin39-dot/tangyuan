package tangyuan.mixin;

import net.minecraft.world.entity.decoration.ArmorStand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import tangyuan.vanilla.CachedArmorStand;

@Mixin(value = ArmorStand.class, remap = false)
abstract class ArmorStandCacheMixin implements CachedArmorStand {
    @Unique
    private Object tangyuan$renderSnapshot;

    @Override
    public Object tangyuan$getRenderSnapshot() {
        return this.tangyuan$renderSnapshot;
    }

    @Override
    public void tangyuan$setRenderSnapshot(Object snapshot) {
        this.tangyuan$renderSnapshot = snapshot;
    }
}
