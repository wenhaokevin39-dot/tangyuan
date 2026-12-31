package tangyuan.mixin;

import net.minecraft.client.resources.model.SimpleBakedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import tangyuan.vanilla.BakedModelMesher;
import tangyuan.vanilla.CachedBakedModel;

@Mixin(value = SimpleBakedModel.class, remap = false)
abstract class SimpleBakedModelMixin implements CachedBakedModel {
    @Unique
    private BakedModelMesher.CachedModel tangyuan$cachedModel;

    @Override
    public BakedModelMesher.CachedModel tangyuan$getCachedModel() {
        return tangyuan$cachedModel;
    }

    @Override
    public void tangyuan$setCachedModel(BakedModelMesher.CachedModel cached) {
        this.tangyuan$cachedModel = cached;
    }
}
