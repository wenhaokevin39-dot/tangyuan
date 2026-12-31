package tangyuan.vanilla;

/**
 * Mixin-backed per-ArmorStand render snapshot slot for O(1) lookup.
 */
public interface CachedArmorStand {
    Object tangyuan$getRenderSnapshot();
    void tangyuan$setRenderSnapshot(Object snapshot);
}
