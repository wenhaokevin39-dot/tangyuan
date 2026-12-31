package tangyuan.api;

import net.minecraft.client.renderer.RenderType;
import tangyuan.core.MeshHandle;
import tangyuan.core.RenderObject;

/**
 * Reusable geometry key for dynamic FloatBuffer submissions.
 * Caches the bound RenderObject internally so callers avoid per-frame allocations.
 */
public final class DynamicGeometryKey {
    private final MeshHandle handle = new MeshHandle();
    private RenderType lastMaterial;
    private RenderObject<RenderType> cachedObj;

    public DynamicGeometryKey() {
    }

    RenderObject<RenderType> objectFor(RenderType material) {
        if (cachedObj != null && lastMaterial == material) {
            return cachedObj;
        }
        RenderObject<RenderType> obj = new RenderObject<>(handle, material);
        lastMaterial = material;
        cachedObj = obj;
        return obj;
    }
}
