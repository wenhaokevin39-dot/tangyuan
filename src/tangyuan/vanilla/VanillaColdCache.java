package tangyuan.vanilla;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongBinaryOperator;
import java.util.function.Supplier;

/**
 * Pure-Java optional cold heap index for BakedModelMesher and ModelPartMesher caches.
 * Operates in two mutually exclusive modes:
 * <ul>
 *   <li><b>Fangtang-managed</b>: {@link #connect()} registered with {@code fangtang.api.FangtangApi};
 *       Fangtang owns eviction via {@code snapshot()}/{@code evict()}. Built-in sweep stays idle.</li>
 *   <li><b>Standalone safety valve</b>: when Fangtang is absent, periodic 10s bounded sweeps
 *       enforce soft (48 MiB cold-only) and hard (72 MiB oldest-first) heap ceilings automatically.</li>
 * </ul>
 * Holds only WeakReference&lt;Slot&lt;?&gt;&gt; entries and never imports or retains MC, LWJGL,
 * Fangtang, ModelPart, SimpleBakedModel, ClientLevel, or GL context references.
 */
public final class VanillaColdCache {
    static final long COLD_NS = 60_000_000_000L;
    static final long STANDALONE_SWEEP_INTERVAL_NS = 10_000_000_000L;
    static final long STANDALONE_SOFT_BUDGET_BYTES = 48L * 1024L * 1024L;
    static final long STANDALONE_HARD_BUDGET_BYTES = 72L * 1024L * 1024L;
    static final long STANDALONE_STEP_BUDGET_NS = 500_000L;
    static final int STANDALONE_MAX_EVICT_PER_STEP = 32;

    private static final long DEAD = Long.MIN_VALUE;
    private static final int LIMIT = 32768;
    private static final int PROBE_LIMIT = 32;
    private static final int MAX_EVICT_PER_STEP = 16;
    private static final long FRAME_QUANTUM_NS = 1_000_000_000L;
    private static final long BATCH_TTL_NS = 500_000_000L;

    private static long frameStampNs = sanitizeStamp(System.nanoTime());
    private static volatile VanillaColdCache current;
    private static AutoCloseable registration;
    private static volatile boolean fangtangManaged;
    private static volatile boolean standalone;
    private static volatile long lastStandaloneSweepNs;
    private static volatile long standaloneEvictions;
    private static volatile long standaloneFreedBytes;

    private final AtomicReferenceArray<WeakReference<Slot<?>>> index = new AtomicReferenceArray<>(LIMIT);
    private int cursor; // single render writer
    private volatile Batch batch;

    private VanillaColdCache() {
    }

    private static long sanitizeStamp(long ns) {
        return ns == DEAD ? DEAD + 1L : ns;
    }

    public static void beginFrame(long nowNs) {
        long cur = frameStampNs;
        if (nowNs - cur >= FRAME_QUANTUM_NS || nowNs < cur) {
            frameStampNs = sanitizeStamp(nowNs);
        }
        if (standalone && !fangtangManaged && current != null) {
            long prev = lastStandaloneSweepNs;
            if (prev == 0L) {
                lastStandaloneSweepNs = nowNs;
                return;
            }
            if (nowNs >= prev && nowNs - prev < STANDALONE_SWEEP_INTERVAL_NS) {
                return;
            }
            lastStandaloneSweepNs = nowNs;
            runStandaloneSweep(nowNs, STANDALONE_SOFT_BUDGET_BYTES, STANDALONE_HARD_BUDGET_BYTES);
        }
    }

    public static long frameStamp() {
        return frameStampNs;
    }

    public static synchronized boolean connect() {
        if (fangtangManaged && registration != null) return true;
        try {
            Class<?> api = Class.forName("fangtang.api.FangtangApi");
            Method method = api.getMethod(
                    "registerColdHeapCache",
                    String.class,
                    String.class,
                    double.class,
                    Supplier.class,
                    LongBinaryOperator.class
            );
            AutoCloseable handle = (AutoCloseable) method.invoke(
                    null,
                    "tangyuan:baked_model_cache",
                    "tangyuan",
                    1.5,
                    (Supplier<long[]>) VanillaColdCache::snapshot,
                    (LongBinaryOperator) VanillaColdCache::evict
            );
            if (handle != null) {
                registration = handle;
                fangtangManaged = true;
                standalone = false;
                lastStandaloneSweepNs = 0L;
                if (current == null) {
                    current = new VanillaColdCache();
                }
                return true;
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {
        }
        enableStandaloneIfUnmanaged();
        return false;
    }

    public static synchronized void enableStandaloneIfUnmanaged() {
        if (fangtangManaged) return;
        if (current == null) {
            current = new VanillaColdCache();
        }
        standalone = true;
        lastStandaloneSweepNs = 0L;
    }

    public static boolean active() {
        return current != null;
    }

    public static boolean isFangtangManaged() {
        return fangtangManaged;
    }

    public static boolean isStandaloneActive() {
        return standalone && !fangtangManaged && current != null;
    }

    public static long standaloneEvictions() {
        return standaloneEvictions;
    }

    public static long standaloneFreedBytes() {
        return standaloneFreedBytes;
    }

    public static void reset() {
        if (current != null) {
            current = new VanillaColdCache();
            lastStandaloneSweepNs = 0L;
        }
    }

    static synchronized void resetForTest(boolean enableStandalone) {
        registration = null;
        fangtangManaged = false;
        standalone = enableStandalone;
        lastStandaloneSweepNs = 0L;
        standaloneEvictions = 0L;
        standaloneFreedBytes = 0L;
        current = enableStandalone ? new VanillaColdCache() : null;
    }

    static long runStandaloneSweepForTest(long nowNs, long softBudget, long hardBudget) {
        return runStandaloneSweep(nowNs, softBudget, hardBudget);
    }

    public static final class Slot<T> {
        @SuppressWarnings("rawtypes")
        private static final AtomicLongFieldUpdater<Slot> TOUCH =
                AtomicLongFieldUpdater.newUpdater(Slot.class, "touch");

        private volatile long touch;
        private volatile T value;
        private final long bytes;

        private Slot(T value, long bytes, long stamp) {
            this.value = value;
            this.bytes = bytes;
            this.touch = stamp;
        }

        public T get(long stamp) {
            long seen = touch;
            if (seen == DEAD) return null;
            if (seen != stamp && !TOUCH.compareAndSet(this, seen, stamp)) return null;
            return value;
        }

        public boolean isDead() {
            return touch == DEAD;
        }

        public void invalidate() {
            touch = DEAD;
            value = null;
        }

        long detach(long now, long limit) {
            long seen = touch;
            if (seen == DEAD || bytes > limit || now - seen < COLD_NS
                    || !TOUCH.compareAndSet(this, seen, DEAD)) {
                return 0L;
            }
            value = null;
            return bytes;
        }

        long detachCold(long now) {
            long seen = touch;
            if (seen == DEAD || now - seen < COLD_NS
                    || !TOUCH.compareAndSet(this, seen, DEAD)) {
                return 0L;
            }
            value = null;
            return bytes;
        }

        long detachForce() {
            long seen = touch;
            if (seen == DEAD || !TOUCH.compareAndSet(this, seen, DEAD)) {
                return 0L;
            }
            value = null;
            return bytes;
        }
    }

    public static <T> Slot<T> track(T value, long bytes, long stamp) {
        VanillaColdCache pool = current;
        if (pool == null || value == null || bytes <= 0L) return null;
        long safeStamp = sanitizeStamp(stamp);
        for (int i = 0; i < PROBE_LIMIT; i++) {
            int pos = pool.cursor++ & (LIMIT - 1);
            WeakReference<Slot<?>> ref = pool.index.get(pos);
            Slot<?> old = ref == null ? null : ref.get();
            if (old != null && old.touch != DEAD) continue;
            Slot<T> slot = new Slot<>(value, bytes, safeStamp);
            pool.index.set(pos, new WeakReference<>(slot));
            return slot;
        }
        return null;
    }

    private static long runStandaloneSweep(long nowNs, long softBudget, long hardBudget) {
        VanillaColdCache pool = current;
        if (pool == null || fangtangManaged) return 0L;
        long used = 0L;
        for (int i = 0; i < LIMIT; i++) {
            WeakReference<Slot<?>> ref = pool.index.get(i);
            if (ref == null) continue;
            Slot<?> slot = ref.get();
            if (slot == null || slot.touch == DEAD) continue;
            used += slot.bytes;
        }
        if (used <= softBudget) return 0L;

        long start = System.nanoTime();
        long freed = 0L;
        int count = 0;
        boolean needHard = used > hardBudget;
        ArrayList<Slot<?>> live = needHard ? new ArrayList<>() : null;

        // Pass 1: soft pressure — evict cold entries (>= COLD_NS)
        // Under hard pressure, collect surviving live slots in the same pass so Pass 2 never rescans.
        for (int i = 0; i < LIMIT && (used - freed) > softBudget
                && count < STANDALONE_MAX_EVICT_PER_STEP; i++) {
            if (!needHard && System.nanoTime() - start >= STANDALONE_STEP_BUDGET_NS) {
                break;
            }
            if (current != pool || fangtangManaged) {
                break;
            }
            WeakReference<Slot<?>> ref = pool.index.get(i);
            if (ref == null) continue;
            Slot<?> slot = ref.get();
            if (slot == null || slot.touch == DEAD) continue;
            long b = slot.detachCold(nowNs);
            if (b > 0L) {
                freed += b;
                count++;
            } else if (live != null) {
                live.add(slot);
            }
        }

        // Pass 2: hard pressure — force-evict oldest live entries regardless of age
        if (live != null && !live.isEmpty() && (used - freed) > hardBudget
                && count < STANDALONE_MAX_EVICT_PER_STEP && current == pool && !fangtangManaged) {
            live.sort((a, b) -> Long.compare(a.touch, b.touch));
            long hardStart = System.nanoTime();
            for (int i = 0; i < live.size() && (used - freed) > hardBudget
                    && count < STANDALONE_MAX_EVICT_PER_STEP; i++) {
                if (i > 0 && System.nanoTime() - hardStart >= STANDALONE_STEP_BUDGET_NS) {
                    break;
                }
                if (current != pool || fangtangManaged) {
                    break;
                }
                long b = live.get(i).detachForce();
                if (b > 0L) {
                    freed += b;
                    count++;
                }
            }
        }

        if (count > 0) {
            standaloneEvictions += count;
            standaloneFreedBytes += freed;
        }
        return freed;
    }

    private static final class Batch {
        final long created;
        final ArrayList<WeakReference<Slot<?>>> cold = new ArrayList<>();
        volatile long[] totals;
        int next;

        Batch(long now) {
            this.created = now;
        }
    }

    static long[] snapshot() {
        VanillaColdCache pool = current;
        if (pool == null) return new long[4];
        long now = System.nanoTime();
        Batch b = pool.batch;
        if (b == null || now - b.created >= BATCH_TTL_NS || now < b.created) {
            b = new Batch(now);
            long used = 0L;
            long reclaim = 0L;
            long entries = 0L;
            for (int i = 0; i < LIMIT; i++) {
                WeakReference<Slot<?>> ref = pool.index.get(i);
                if (ref == null) continue;
                Slot<?> slot = ref.get();
                if (slot == null) continue;
                long stamp = slot.touch;
                if (stamp == DEAD) continue;
                used += slot.bytes;
                entries++;
                if (now - stamp >= COLD_NS) {
                    b.cold.add(ref);
                    reclaim += slot.bytes;
                }
            }
            b.totals = new long[]{used, reclaim, entries, b.cold.size()};
            pool.batch = b;
        }
        return b.totals;
    }

    static long evict(long targetBytes, long budgetNs) {
        VanillaColdCache pool = current;
        Batch b = pool == null ? null : pool.batch;
        if (b == null || targetBytes <= 0L || budgetNs <= 0L) return 0L;
        long start = System.nanoTime();
        long halfBudget = Math.max(1L, budgetNs >>> 1);
        long freed = 0L;
        int count = 0;
        while (b.next < b.cold.size() && freed < targetBytes && count < MAX_EVICT_PER_STEP) {
            long now = System.nanoTime();
            if (now - start >= halfBudget || current != pool || pool.batch != b) break;
            Slot<?> slot = b.cold.get(b.next++).get();
            if (slot == null) continue;
            long bytes = slot.detach(now, targetBytes - freed);
            if (bytes > 0L) {
                freed += bytes;
                count++;
            }
        }
        if (freed > 0L) {
            long[] t = b.totals;
            b.totals = new long[]{t[0] - freed, t[1] - freed, t[2] - count, t[3] - count};
        }
        return freed;
    }
}
