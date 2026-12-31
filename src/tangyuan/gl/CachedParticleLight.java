package tangyuan.gl;

public interface CachedParticleLight {
    long tangyuan$getLightCacheKey();

    long tangyuan$getLightCacheTick();

    int tangyuan$getCachedLight();

    void tangyuan$setLightCache(long posLong, long gameTick, int light);
}
