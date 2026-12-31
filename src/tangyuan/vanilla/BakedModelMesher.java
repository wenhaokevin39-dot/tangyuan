package tangyuan.vanilla;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.core.Direction;
import tangyuan.core.Mesh;

/**
 * Zero-allocation cached triangulation of static vanilla SimpleBakedModel instances.
 * Groups quads by tintIndex (-1 untinted, >= 0 tinted) into immutable unit-space GPU Meshes.
 * Invalid models are cached as a sentinel (valid=false) to avoid rescanning every frame.
 */
public final class BakedModelMesher {
    public static final class TintGroup {
        public final int tintIndex;
        public final Mesh mesh;

        TintGroup(int tintIndex, Mesh mesh) {
            this.tintIndex = tintIndex;
            this.mesh = mesh;
        }
    }

    public static final class CachedModel {
        public final int epoch;
        public final boolean valid;
        private final VanillaColdCache.Slot<TintGroup[]> slot;
        private final TintGroup[] fallbackGroups;

        CachedModel(VanillaColdCache.Slot<TintGroup[]> slot, TintGroup[] fallbackGroups, int epoch, boolean valid) {
            this.slot = slot;
            this.fallbackGroups = slot == null ? fallbackGroups : null;
            this.epoch = epoch;
            this.valid = valid;
        }

        static CachedModel invalid(int epoch) {
            return new CachedModel(null, EMPTY_GROUPS, epoch, false);
        }

        static CachedModel empty(int epoch) {
            return new CachedModel(null, EMPTY_GROUPS, epoch, true);
        }

        TintGroup[] acquire(long stamp) {
            return slot != null ? slot.get(stamp) : fallbackGroups;
        }
    }

    private static final TintGroup[] EMPTY_GROUPS = new TintGroup[0];
    private static final Direction[] DIRS = Direction.values();
    private static int cacheEpoch = 1;
    private static int builtEntries;
    private static long builtBytes;

    private BakedModelMesher() {
    }

    public static void clear() {
        cacheEpoch++;
        if (cacheEpoch == 0) cacheEpoch = 1;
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

    public static TintGroup[] getOrBuildGroups(BakedModel model) {
        if (model == null || model.getClass() != SimpleBakedModel.class) return null;
        CachedBakedModel cbm = (CachedBakedModel) model;
        long stamp = VanillaColdCache.frameStamp();
        CachedModel hit = cbm.tangyuan$getCachedModel();
        if (hit != null && hit.epoch == cacheEpoch) {
            if (!hit.valid) return null;
            TintGroup[] groups = hit.acquire(stamp);
            if (groups != null) return groups;
        }
        TintGroup[] built = build((SimpleBakedModel) model);
        if (built == null) {
            cbm.tangyuan$setCachedModel(CachedModel.invalid(cacheEpoch));
            return null;
        }
        if (built.length == 0) {
            cbm.tangyuan$setCachedModel(CachedModel.empty(cacheEpoch));
            return EMPTY_GROUPS;
        }
        long bytes = 0L;
        for (int i = 0; i < built.length; i++) {
            bytes += built[i].mesh.bytes();
        }
        VanillaColdCache.Slot<TintGroup[]> slot = VanillaColdCache.track(built, bytes, stamp);
        cbm.tangyuan$setCachedModel(new CachedModel(slot, slot == null ? built : null, cacheEpoch, true));
        builtEntries++;
        builtBytes += bytes;
        return built;
    }

    private static TintGroup[] build(SimpleBakedModel model) {
        ArrayList<BakedQuad> all = null;
        int firstTint = 0;
        boolean singleTint = true;
        Map<Integer, ArrayList<BakedQuad>> multi = null;

        for (int i = 0; i <= DIRS.length; i++) {
            Direction face = (i < DIRS.length) ? DIRS[i] : null;
            List<BakedQuad> quads = model.m_213637_(null, face, null);
            if (quads == null || quads.isEmpty()) continue;
            for (int q = 0; q < quads.size(); q++) {
                BakedQuad bq = quads.get(q);
                if (!isSupportedQuad(bq)) {
                    return null;
                }
                int tint = bq.m_111305_();
                if (all == null) {
                    all = new ArrayList<>(16);
                    firstTint = tint;
                    all.add(bq);
                } else if (singleTint && tint == firstTint) {
                    all.add(bq);
                } else {
                    if (singleTint) {
                        singleTint = false;
                        multi = new HashMap<>(4);
                        multi.put(firstTint, all);
                    }
                    multi.computeIfAbsent(tint, k -> new ArrayList<>(8)).add(bq);
                }
            }
        }

        if (all == null) {
            return EMPTY_GROUPS;
        }
        if (singleTint) {
            return new TintGroup[]{ new TintGroup(firstTint, buildMesh(all)) };
        }
        TintGroup[] groups = new TintGroup[multi.size()];
        int gi = 0;
        for (Map.Entry<Integer, ArrayList<BakedQuad>> e : multi.entrySet()) {
            groups[gi++] = new TintGroup(e.getKey(), buildMesh(e.getValue()));
        }
        return groups;
    }

    private static boolean isSupportedQuad(BakedQuad quad) {
        if (quad == null) return false;
        int[] data = quad.m_111303_();
        if (data == null || data.length != 32) return false;
        if (quad.m_111306_() == null) return false;
        for (int v = 0; v < 4; v++) {
            int off = v * 8;
            // Require pure white baked vertex color (0xFFFFFFFF) and zero baked emissive light
            if (data[off + 3] != -1 || data[off + 6] != 0) return false;
        }
        return true;
    }

    private static Mesh buildMesh(List<BakedQuad> quads) {
        float[] out = new float[quads.size() * 6 * 8];
        int dst = 0;
        for (int i = 0; i < quads.size(); i++) {
            BakedQuad q = quads.get(i);
            int[] data = q.m_111303_();
            Direction dir = q.m_111306_();
            float nx = dir.m_122429_();
            float ny = dir.m_122430_();
            float nz = dir.m_122431_();
            dst = QuadMath.emitQuadUnitVertexNormals(
                    out, dst,
                    nx, ny, nz,
                    Float.intBitsToFloat(data[0]),  Float.intBitsToFloat(data[1]),  Float.intBitsToFloat(data[2]),  Float.intBitsToFloat(data[4]),  Float.intBitsToFloat(data[5]),  data[7],
                    Float.intBitsToFloat(data[8]),  Float.intBitsToFloat(data[9]),  Float.intBitsToFloat(data[10]), Float.intBitsToFloat(data[12]), Float.intBitsToFloat(data[13]), data[15],
                    Float.intBitsToFloat(data[16]), Float.intBitsToFloat(data[17]), Float.intBitsToFloat(data[18]), Float.intBitsToFloat(data[20]), Float.intBitsToFloat(data[21]), data[23],
                    Float.intBitsToFloat(data[24]), Float.intBitsToFloat(data[25]), Float.intBitsToFloat(data[26]), Float.intBitsToFloat(data[28]), Float.intBitsToFloat(data[29]), data[31]
            );
        }
        return Mesh.build(out);
    }
}
