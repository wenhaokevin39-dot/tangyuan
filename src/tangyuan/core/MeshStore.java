package tangyuan.core;

import java.lang.ref.WeakReference;
import java.nio.FloatBuffer;
import java.util.Objects;

/** Render-thread LRU. Eviction invalidates only the cached snapshot, never a submitted part. */
public final class MeshStore implements ResourceBudget {
    private static final class Entry {
        final Mesh mesh;
        WeakReference<FloatBuffer> source;
        Entry(Mesh m,FloatBuffer src){mesh=m;source=new WeakReference<>(src);}
    }
    private final Cache<MeshHandle,Entry> cache=new Cache<>(Domain.HEAP,e->e.mesh.bytes(),e->{});
    private long builds,unchanged;
    public Mesh resolve(MeshHandle key,FloatBuffer src,boolean dirty,long budget){
        Objects.requireNonNull(key);
        if(src.limit()==0 || src.limit()%24!=0)throw new IllegalArgumentException("Expected triangles");
        Entry e=cache.get(key);
        boolean replaced=e==null || e.source.get()!=src;
        if(e==null || e.mesh.sourceLimit!=src.limit() || ((replaced || dirty) && !e.mesh.matches(src))){
            e=new Entry(Mesh.build(src),src);
            cache.put(key,e);
            cache.trimTo(budget);
            builds++;
        }else if(replaced || dirty){
            unchanged++;
            if(replaced)e.source=new WeakReference<>(src);
        }
        return e.mesh;
    }

    /** Registers a prebuilt Mesh under MeshStore's ResourceBudget if absent. */
    public Mesh putIfAbsent(MeshHandle key, Mesh mesh, long budget) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(mesh);
        Entry e = cache.get(key);
        if (e != null) return e.mesh;
        e = new Entry(mesh, null);
        cache.put(key, e);
        cache.trimTo(budget);
        builds++;
        return e.mesh;
    }
    public long builds(){return builds;}
    public long unchanged(){return unchanged;}
    public void clearStats(){builds=unchanged=0;}
    public Domain domain(){return Domain.HEAP;}
    public int size(){return cache.size();}
    public long retainedBytes(){return cache.retainedBytes();}
    public long trimTo(long bytes){return cache.trimTo(bytes);}
}
