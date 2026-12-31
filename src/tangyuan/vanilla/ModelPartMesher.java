package tangyuan.vanilla;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.joml.Vector3f;
import tangyuan.Tangyuan;
import tangyuan.core.Mesh;
import tangyuan.mixin.ModelPartAccessor;

/**
 * Triangulates and caches immutable GPU Meshes for vanilla ModelPart cubes.
 * Plain (sprite == null) entries are cached directly on ModelPart via CachedModelPart
 * with an epoch check (1 field read + 1 int compare, zero hashing).
 * Sprite entries use IdentityHashMap cleared on resource reload / logout.
 */
public final class ModelPartMesher {
    public static final class CachedEntry {
        public final int epoch;
        private final VanillaColdCache.Slot<Mesh> slot;
        private final Mesh fallbackMesh;

        CachedEntry(VanillaColdCache.Slot<Mesh> slot, Mesh fallbackMesh, int epoch) {
            this.slot = slot;
            this.fallbackMesh = slot == null ? fallbackMesh : null;
            this.epoch = epoch;
        }

        Mesh acquire(long stamp) {
            return slot != null ? slot.get(stamp) : fallbackMesh;
        }

        boolean isDead() {
            return slot != null && slot.isDead();
        }
    }

    private static final int MAX_SPRITE_CACHE_PARTS = 4096;
    private static int cacheEpoch = 1;
    private static int builtEntries;
    private static long builtBytes;
    private static final IdentityHashMap<ModelPart, IdentityHashMap<TextureAtlasSprite, CachedEntry>> SPRITE_CACHE = new IdentityHashMap<>();

    private static final Field CUBE_POLYGONS;
    private static final Field POLY_VERTICES;
    private static final Field POLY_NORMAL;
    private static final Field VERT_POS;
    private static final Field VERT_U;
    private static final Field VERT_V;
    private static final boolean REFLECTION_OK;

    static {
        Field cubePolys = null, polyVerts = null, polyNorm = null, vertPos = null, vertU = null, vertV = null;
        boolean ok = false;
        try {
            cubePolys = ModelPart.Cube.class.getDeclaredField("f_104341_");
            cubePolys.setAccessible(true);

            Class<?> polyCls = Class.forName("net.minecraft.client.model.geom.ModelPart$Polygon");
            polyVerts = polyCls.getDeclaredField("f_104359_");
            polyVerts.setAccessible(true);
            polyNorm = polyCls.getDeclaredField("f_104360_");
            polyNorm.setAccessible(true);

            Class<?> vertCls = Class.forName("net.minecraft.client.model.geom.ModelPart$Vertex");
            vertPos = vertCls.getDeclaredField("f_104371_");
            vertPos.setAccessible(true);
            vertU = vertCls.getDeclaredField("f_104372_");
            vertU.setAccessible(true);
            vertV = vertCls.getDeclaredField("f_104373_");
            vertV.setAccessible(true);
            ok = true;
        } catch (Throwable t) {
            Tangyuan.LOG.warn("[VanillaModelPipeline] Failed to initialize ModelPart$Polygon reflection; vanilla fallback active", t);
        }
        CUBE_POLYGONS = cubePolys;
        POLY_VERTICES = polyVerts;
        POLY_NORMAL = polyNorm;
        VERT_POS = vertPos;
        VERT_U = vertU;
        VERT_V = vertV;
        REFLECTION_OK = ok;
    }

    private ModelPartMesher() {
    }

    public static void clear() {
        cacheEpoch++;
        if (cacheEpoch == 0) cacheEpoch = 1;
        SPRITE_CACHE.clear();
        builtEntries = 0;
        builtBytes = 0L;
        ArmorStandSnapshotCache.invalidateAll();
    }

    public static int entryCount() {
        return builtEntries;
    }

    public static long estimatedBytes() {
        return builtBytes;
    }

    public static Mesh getOrBuildMesh(ModelPart part, TextureAtlasSprite sprite) {
        if (!REFLECTION_OK || part == null) return null;
        long stamp = VanillaColdCache.frameStamp();
        if (sprite == null) {
            CachedModelPart cmp = (CachedModelPart) (Object) part;
            CachedEntry hit = cmp.tangyuan$getPlainEntry();
            if (hit != null && hit.epoch == cacheEpoch) {
                Mesh mesh = hit.acquire(stamp);
                if (mesh != null) return mesh;
            }
            Mesh built = build(part, null);
            if (built != null) {
                cmp.tangyuan$setPlainEntry(wrap(built, stamp));
            }
            return built;
        }
        IdentityHashMap<TextureAtlasSprite, CachedEntry> bySprite = SPRITE_CACHE.get(part);
        if (bySprite != null) {
            CachedEntry hit = bySprite.get(sprite);
            if (hit != null && hit.epoch == cacheEpoch) {
                Mesh mesh = hit.acquire(stamp);
                if (mesh != null) return mesh;
            }
        }
        Mesh built = build(part, sprite);
        if (built != null) {
            if (bySprite == null) {
                if (SPRITE_CACHE.size() >= MAX_SPRITE_CACHE_PARTS) {
                    pruneSpriteCache();
                }
                bySprite = new IdentityHashMap<>(4);
                SPRITE_CACHE.put(part, bySprite);
            }
            bySprite.put(sprite, wrap(built, stamp));
        }
        return built;
    }

    private static void pruneSpriteCache() {
        var it = SPRITE_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            IdentityHashMap<TextureAtlasSprite, CachedEntry> inner = it.next().getValue();
            if (inner == null || inner.isEmpty()) {
                it.remove();
                continue;
            }
            boolean anyLive = false;
            var innerIt = inner.entrySet().iterator();
            while (innerIt.hasNext()) {
                CachedEntry e = innerIt.next().getValue();
                if (e == null || e.epoch != cacheEpoch || e.isDead()) {
                    innerIt.remove();
                } else {
                    anyLive = true;
                }
            }
            if (!anyLive) {
                it.remove();
            }
        }
        if (SPRITE_CACHE.size() >= MAX_SPRITE_CACHE_PARTS) {
            SPRITE_CACHE.clear();
        }
    }

    private static CachedEntry wrap(Mesh mesh, long stamp) {
        long bytes = mesh.bytes();
        VanillaColdCache.Slot<Mesh> slot = VanillaColdCache.track(mesh, bytes, stamp);
        builtEntries++;
        builtBytes += bytes;
        return new CachedEntry(slot, slot == null ? mesh : null, cacheEpoch);
    }

    private static Mesh build(ModelPart part, TextureAtlasSprite sprite) {
        if (part.getClass() != ModelPart.class) return null;
        List<ModelPart.Cube> cubes = ((ModelPartAccessor) (Object) part).tangyuan$cubes();
        if (cubes == null || cubes.isEmpty()) return null;
        try {
            int quadCount = 0;
            for (int i = 0; i < cubes.size(); i++) {
                Object[] polys = (Object[]) CUBE_POLYGONS.get(cubes.get(i));
                if (polys == null) return null;
                for (Object poly : polys) {
                    if (poly == null) return null;
                    Object[] verts = (Object[]) POLY_VERTICES.get(poly);
                    if (verts == null || verts.length != 4) return null;
                    quadCount++;
                }
            }
            if (quadCount == 0) return null;

            float[] out = new float[quadCount * 6 * 8];
            int dst = 0;
            for (int i = 0; i < cubes.size(); i++) {
                Object[] polys = (Object[]) CUBE_POLYGONS.get(cubes.get(i));
                for (Object poly : polys) {
                    Vector3f n = (Vector3f) POLY_NORMAL.get(poly);
                    Object[] v = (Object[]) POLY_VERTICES.get(poly);
                    Vector3f p0 = (Vector3f) VERT_POS.get(v[0]);
                    Vector3f p1 = (Vector3f) VERT_POS.get(v[1]);
                    Vector3f p2 = (Vector3f) VERT_POS.get(v[2]);
                    Vector3f p3 = (Vector3f) VERT_POS.get(v[3]);
                    float u0 = VERT_U.getFloat(v[0]), v0 = VERT_V.getFloat(v[0]);
                    float u1 = VERT_U.getFloat(v[1]), v1 = VERT_V.getFloat(v[1]);
                    float u2 = VERT_U.getFloat(v[2]), v2 = VERT_V.getFloat(v[2]);
                    float u3 = VERT_U.getFloat(v[3]), v3 = VERT_V.getFloat(v[3]);
                    if (sprite != null) {
                        u0 = sprite.m_118367_(u0 * 16.0);
                        v0 = sprite.m_118393_(v0 * 16.0);
                        u1 = sprite.m_118367_(u1 * 16.0);
                        v1 = sprite.m_118393_(v1 * 16.0);
                        u2 = sprite.m_118367_(u2 * 16.0);
                        v2 = sprite.m_118393_(v2 * 16.0);
                        u3 = sprite.m_118367_(u3 * 16.0);
                        v3 = sprite.m_118393_(v3 * 16.0);
                    }
                    dst = QuadMath.emitQuad(
                            out, dst,
                            n.x(), n.y(), n.z(),
                            p0.x(), p0.y(), p0.z(), u0, v0,
                            p1.x(), p1.y(), p1.z(), u1, v1,
                            p2.x(), p2.y(), p2.z(), u2, v2,
                            p3.x(), p3.y(), p3.z(), u3, v3
                    );
                }
            }
            return Mesh.build(out);
        } catch (Throwable t) {
            Tangyuan.LOG.warn("[VanillaModelPipeline] Failed to mesh ModelPart; falling back to vanilla", t);
            return null;
        }
    }
}
