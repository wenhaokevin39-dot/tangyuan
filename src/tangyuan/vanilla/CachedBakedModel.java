package tangyuan.vanilla;

/**
 * Duck interface mixed into SimpleBakedModel via SimpleBakedModelMixin
 * for O(1) direct field caching of triangulated BakedModelMesher entries.
 */
public interface CachedBakedModel {
    BakedModelMesher.CachedModel tangyuan$getCachedModel();
    void tangyuan$setCachedModel(BakedModelMesher.CachedModel cached);
}
