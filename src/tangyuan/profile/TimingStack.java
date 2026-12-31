package tangyuan.profile;

import java.util.Arrays;

/**
 * Pure Java nested timing stack for accurate selfNs / totalNs / maxNs attribution.
 * Zero allocation during push/pop once warmed up.
 */
public final class TimingStack {
    public static final class Entry {
        public final String id;
        public final String rendererClass;
        public long dispatchCalls;
        public long actualDraws;
        public long totalNs;
        public long selfNs;
        public long maxNs;

        public Entry(String id, String rendererClass) {
            this.id = id;
            this.rendererClass = rendererClass;
        }

        public Entry snapshot() {
            Entry copy = new Entry(id, rendererClass);
            copy.dispatchCalls = dispatchCalls;
            copy.actualDraws = actualDraws;
            copy.totalNs = totalNs;
            copy.selfNs = selfNs;
            copy.maxNs = maxNs;
            return copy;
        }
    }

    private Entry[] entries;
    private long[] startNs;
    private long[] childNs;
    private int depth;
    private long lastSelf;
    public long lastSelfNs() { return lastSelf; }

    public TimingStack() {
        this(16);
    }

    public TimingStack(int initialCapacity) {
        int cap = Math.max(4, initialCapacity);
        this.entries = new Entry[cap];
        this.startNs = new long[cap];
        this.childNs = new long[cap];
    }

    public int depth() {
        return depth;
    }

    public void push(Entry entry, long nowNs) {
        if (depth == entries.length) {
            int next = entries.length << 1;
            entries = Arrays.copyOf(entries, next);
            startNs = Arrays.copyOf(startNs, next);
            childNs = Arrays.copyOf(childNs, next);
        }
        entries[depth] = entry;
        startNs[depth] = nowNs;
        childNs[depth] = 0L;
        depth++;
    }

    public long pop(long nowNs) {
        if (depth <= 0) return 0;
        depth--;
        Entry e = entries[depth];
        entries[depth] = null;
        long elapsed = nowNs - startNs[depth];
        if (elapsed < 0L) elapsed = 0L;
        long self = elapsed - childNs[depth];
        if (self < 0L) self = 0L;
        lastSelf = self;
        if (e != null) {
            e.actualDraws++;
            e.totalNs += elapsed;
            e.selfNs += self;
            if (elapsed > e.maxNs) e.maxNs = elapsed;
        }
        if (depth > 0) {
            childNs[depth - 1] += elapsed;
        }
        return elapsed;
    }

    public void clear() {
        if (depth > 0) {
            Arrays.fill(entries, 0, depth, null);
            depth = 0;
        }
    }
}
