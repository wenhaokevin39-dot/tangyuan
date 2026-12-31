package tangyuan.mixin;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import tangyuan.gl.CachedParticleLight;

@Mixin(value = Particle.class, remap = false)
abstract class ParticleLightCacheMixin implements CachedParticleLight {
    @Unique
    private long tangyuan$lightPosKey = Long.MIN_VALUE;

    @Unique
    private long tangyuan$lightTick = Long.MIN_VALUE;

    @Unique
    private int tangyuan$cachedLight;

    @Override
    public long tangyuan$getLightCacheKey() {
        return tangyuan$lightPosKey;
    }

    @Override
    public long tangyuan$getLightCacheTick() {
        return tangyuan$lightTick;
    }

    @Override
    public int tangyuan$getCachedLight() {
        return tangyuan$cachedLight;
    }

    @Override
    public void tangyuan$setLightCache(long posLong, long gameTick, int light) {
        this.tangyuan$lightPosKey = posLong;
        this.tangyuan$lightTick = gameTick;
        this.tangyuan$cachedLight = light;
    }
}
