package tangyuan.vanilla;

/**
 * Duck interface mixed into vanilla ModelPart via ModelPartRenderMixin
 * for O(1) direct field caching of sprite-free ModelPartMesher entries.
 */
public interface CachedModelPart {
    ModelPartMesher.CachedEntry tangyuan$getPlainEntry();
    void tangyuan$setPlainEntry(ModelPartMesher.CachedEntry entry);
}
