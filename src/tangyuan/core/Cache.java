package tangyuan.core;

import java.util.LinkedHashMap;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

public final class Cache<K,V> implements ResourceBudget {
    private final LinkedHashMap<K,V> items=new LinkedHashMap<>(64,.75f,true);
    private final Domain domain;
    private final ToLongFunction<V> size;
    private final Consumer<V> release;
    private long used;
    public Cache(Domain domain,ToLongFunction<V> size,Consumer<V> release){
        this.domain=domain; this.size=size; this.release=release;
    }
    public V get(K key){return items.get(key);}
    public void put(K key,V value){
        V prev=items.put(key,value);
        if(prev!=null){used-=size.applyAsLong(prev);release.accept(prev);}
        used+=size.applyAsLong(value);
    }
    public Domain domain(){return domain;}
    public int size(){return items.size();}
    public long retainedBytes(){return used;}
    public long trimTo(long target){
        long old=used;
        var it=items.values().iterator();
        while((used>target || target<=0 || items.size()>8192) && it.hasNext()){
            V v=it.next(); it.remove();
            used-=size.applyAsLong(v); release.accept(v);
        }
        return old-used;
    }
}
