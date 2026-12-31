package tangyuan.gl;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import org.lwjgl.BufferUtils;

/**
 * Zero-compile-dependency native staging buffer pool backed by Fangtang's {@code OffHeapArena}.
 * All Fangtang calls are resolved once via {@link MethodHandle}; when Fangtang is absent,
 * unbound, stale, or denies an allocation (budget / sysAvail safety floor), slots fall back
 * seamlessly to {@link BufferUtils#createByteBuffer(int)}.
 * <p>
 * Render-thread only. Every leased {@link ByteBuffer} is guaranteed to be in
 * {@link ByteOrder#nativeOrder()}.
 */
public final class StagingArena implements AutoCloseable {
    public static final String ARENA_ID = "tangyuan:streaming_staging";
    public static final long MAX_BYTES = 32L * 1024L * 1024L;

    private static final String OWNER_MOD_ID = "tangyuan";
    private static final int MIN_FALLBACK_BYTES = 4096;
    private static final int FALLBACK_SHRINK_THRESHOLD_BYTES = 2 * 1024 * 1024;
    private static final int FALLBACK_SHRINK_IDLE_FRAMES = 600;

    private static final boolean AVAILABLE;
    private static final MethodHandle OPEN_ARENA;
    private static final MethodHandle CURRENT_WORLD_GEN;
    private static final MethodHandle ARENA_ACQUIRE;
    private static final MethodHandle ARENA_IS_STALE;
    private static final MethodHandle ARENA_IS_CLOSED;
    private static final MethodHandle ARENA_BOUND_WORLD_GEN;
    private static final MethodHandle ARENA_ACTIVE_BYTES;
    private static final MethodHandle ARENA_POOLED_IDLE_BYTES;
    private static final MethodHandle ARENA_CLOSE;
    private static final MethodHandle SLICE_BUFFER;
    private static final MethodHandle SLICE_CLOSE;

    static {
        boolean ok = false;
        MethodHandle openArena = null;
        MethodHandle currentWorldGen = null;
        MethodHandle arenaAcquire = null;
        MethodHandle arenaIsStale = null;
        MethodHandle arenaIsClosed = null;
        MethodHandle arenaBoundWorldGen = null;
        MethodHandle arenaActiveBytes = null;
        MethodHandle arenaPooledIdleBytes = null;
        MethodHandle arenaClose = null;
        MethodHandle sliceBuffer = null;
        MethodHandle sliceClose = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> apiClass = Class.forName("fangtang.api.FangtangApi");
            Class<?> arenaClass = Class.forName("fangtang.api.OffHeapArena");
            Class<?> sliceClass = Class.forName("fangtang.api.OffHeapArena$Slice");

            openArena = lookup.findStatic(
                    apiClass,
                    "openArena",
                    MethodType.methodType(arenaClass, String.class, String.class, long.class, boolean.class)
            ).asType(MethodType.methodType(Object.class, String.class, String.class, long.class, boolean.class));

            currentWorldGen = lookup.findStatic(
                    apiClass,
                    "currentWorldGen",
                    MethodType.methodType(int.class)
            );

            arenaAcquire = lookup.findVirtual(
                    arenaClass,
                    "acquire",
                    MethodType.methodType(sliceClass, int.class)
            ).asType(MethodType.methodType(Object.class, Object.class, int.class));

            arenaIsStale = lookup.findVirtual(
                    arenaClass,
                    "isStale",
                    MethodType.methodType(boolean.class)
            ).asType(MethodType.methodType(boolean.class, Object.class));

            arenaIsClosed = lookup.findVirtual(
                    arenaClass,
                    "isClosed",
                    MethodType.methodType(boolean.class)
            ).asType(MethodType.methodType(boolean.class, Object.class));

            arenaBoundWorldGen = lookup.findVirtual(
                    arenaClass,
                    "boundWorldGen",
                    MethodType.methodType(int.class)
            ).asType(MethodType.methodType(int.class, Object.class));

            arenaActiveBytes = lookup.findVirtual(
                    arenaClass,
                    "activeBytes",
                    MethodType.methodType(long.class)
            ).asType(MethodType.methodType(long.class, Object.class));

            arenaPooledIdleBytes = lookup.findVirtual(
                    arenaClass,
                    "pooledIdleBytes",
                    MethodType.methodType(long.class)
            ).asType(MethodType.methodType(long.class, Object.class));

            arenaClose = lookup.findVirtual(
                    arenaClass,
                    "close",
                    MethodType.methodType(void.class)
            ).asType(MethodType.methodType(void.class, Object.class));

            sliceBuffer = lookup.findVirtual(
                    sliceClass,
                    "buffer",
                    MethodType.methodType(ByteBuffer.class)
            ).asType(MethodType.methodType(ByteBuffer.class, Object.class));

            sliceClose = lookup.findVirtual(
                    sliceClass,
                    "close",
                    MethodType.methodType(void.class)
            ).asType(MethodType.methodType(void.class, Object.class));

            ok = true;
        } catch (Throwable ignored) {
            ok = false;
            openArena = null;
            currentWorldGen = null;
            arenaAcquire = null;
            arenaIsStale = null;
            arenaIsClosed = null;
            arenaBoundWorldGen = null;
            arenaActiveBytes = null;
            arenaPooledIdleBytes = null;
            arenaClose = null;
            sliceBuffer = null;
            sliceClose = null;
        }
        AVAILABLE = ok;
        OPEN_ARENA = openArena;
        CURRENT_WORLD_GEN = currentWorldGen;
        ARENA_ACQUIRE = arenaAcquire;
        ARENA_IS_STALE = arenaIsStale;
        ARENA_IS_CLOSED = arenaIsClosed;
        ARENA_BOUND_WORLD_GEN = arenaBoundWorldGen;
        ARENA_ACTIVE_BYTES = arenaActiveBytes;
        ARENA_POOLED_IDLE_BYTES = arenaPooledIdleBytes;
        ARENA_CLOSE = arenaClose;
        SLICE_BUFFER = sliceBuffer;
        SLICE_CLOSE = sliceClose;
    }

    private Object arena;
    private final ArrayList<Slot> slots = new ArrayList<>(8);

    public static boolean isBridgeAvailable() {
        return AVAILABLE;
    }

    public Slot newSlot() {
        Slot slot = new Slot();
        slots.add(slot);
        return slot;
    }

    public void releaseFrame() {
        for (int i = 0, n = slots.size(); i < n; i++) {
            slots.get(i).releaseSlice();
        }
    }

    @Override
    public void close() {
        for (int i = 0, n = slots.size(); i < n; i++) {
            slots.get(i).clearAll();
        }
        Object cur = arena;
        arena = null;
        if (cur != null) {
            closeArenaQuietly(cur);
        }
    }

    public boolean isManaged() {
        Object cur = arena;
        return AVAILABLE && cur != null && !isClosed(cur);
    }

    public long stagingBytes() {
        long total = 0L;
        for (int i = 0, n = slots.size(); i < n; i++) {
            total += slots.get(i).fallbackBytes();
        }
        Object cur = arena;
        if (AVAILABLE && cur != null && !isClosed(cur)) {
            total += arenaActiveBytes(cur) + arenaPooledIdleBytes(cur);
        }
        return total;
    }

    private void releaseAllArenaSlices() {
        for (int i = 0, n = slots.size(); i < n; i++) {
            slots.get(i).releaseSlice();
        }
    }

    private Object ensureArena() {
        if (!AVAILABLE) return null;
        Object cur = arena;
        if (cur != null) {
            boolean stale = isStale(cur);
            boolean closed = isClosed(cur);
            int bound = boundWorldGen(cur);
            int worldGen = currentWorldGen();
            if (!stale && !closed && !(bound == 0 && worldGen > 0)) {
                return cur;
            }
            releaseAllArenaSlices();
            arena = null;
            if (!closed) {
                closeArenaQuietly(cur);
            }
        }
        Object opened = openArenaQuietly(ARENA_ID, OWNER_MOD_ID, MAX_BYTES, true);
        if (opened == null) return null;
        arena = opened;
        return opened;
    }

    private Object acquireSlice(int minBytes) {
        Object cur = ensureArena();
        if (cur == null) return null;
        try {
            return ARENA_ACQUIRE.invokeExact(cur, minBytes);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int nextPow2AtLeast(int minVal) {
        int v = Math.max(1, minVal - 1);
        int h = Integer.highestOneBit(v);
        int p = h << 1;
        return p > 0 ? p : minVal;
    }

    private static Object openArenaQuietly(String id, String ownerModId, long maxBytes, boolean worldScoped) {
        if (!AVAILABLE) return null;
        try {
            return OPEN_ARENA.invokeExact(id, ownerModId, maxBytes, worldScoped);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int currentWorldGen() {
        if (!AVAILABLE) return 0;
        try {
            return (int) CURRENT_WORLD_GEN.invokeExact();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isStale(Object a) {
        try {
            return (boolean) ARENA_IS_STALE.invokeExact(a);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isClosed(Object a) {
        try {
            return (boolean) ARENA_IS_CLOSED.invokeExact(a);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static int boundWorldGen(Object a) {
        try {
            return (int) ARENA_BOUND_WORLD_GEN.invokeExact(a);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static long arenaActiveBytes(Object a) {
        try {
            return (long) ARENA_ACTIVE_BYTES.invokeExact(a);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static long arenaPooledIdleBytes(Object a) {
        try {
            return (long) ARENA_POOLED_IDLE_BYTES.invokeExact(a);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void closeArenaQuietly(Object a) {
        try {
            ARENA_CLOSE.invokeExact(a);
        } catch (Throwable ignored) {
        }
    }

    private static ByteBuffer sliceBuffer(Object slice) {
        try {
            return (ByteBuffer) SLICE_BUFFER.invokeExact(slice);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void closeSliceQuietly(Object slice) {
        try {
            SLICE_CLOSE.invokeExact(slice);
        } catch (Throwable ignored) {
        }
    }

    public final class Slot {
        private Object slice;
        private ByteBuffer buf;
        private boolean arenaOwned;
        private int framePeakBytes;
        private int lowUseFrames;

        private Slot() {
        }

        public ByteBuffer reserve(int minBytes) {
            if (minBytes <= 0) minBytes = 1;
            if (minBytes > framePeakBytes) framePeakBytes = minBytes;
            ByteBuffer current = this.buf;
            if (current != null && current.capacity() >= minBytes) {
                current.clear();
                return current;
            }
            if (arenaOwned) {
                releaseSlice();
            }
            Object nextSlice = acquireSlice(minBytes);
            if (nextSlice != null) {
                ByteBuffer bb = sliceBuffer(nextSlice);
                if (bb != null) {
                    // OffHeapArena allocates ByteBuffer.allocateDirect() in BIG_ENDIAN;
                    // LWJGL/OpenGL uploads require native byte order.
                    bb.order(ByteOrder.nativeOrder());
                    bb.clear();
                    this.slice = nextSlice;
                    this.buf = bb;
                    this.arenaOwned = true;
                    return bb;
                }
                closeSliceQuietly(nextSlice);
            }
            if (!arenaOwned && this.buf != null && this.buf.capacity() >= minBytes) {
                this.buf.clear();
                return this.buf;
            }
            int alloc = Math.max(MIN_FALLBACK_BYTES, nextPow2AtLeast(minBytes));
            ByteBuffer fallback = BufferUtils.createByteBuffer(alloc);
            this.slice = null;
            this.buf = fallback;
            this.arenaOwned = false;
            fallback.clear();
            return fallback;
        }

        public void releaseSlice() {
            if (arenaOwned && slice != null) {
                Object s = slice;
                slice = null;
                buf = null;
                arenaOwned = false;
                closeSliceQuietly(s);
                lowUseFrames = 0;
            } else if (!arenaOwned && buf != null) {
                int cap = buf.capacity();
                if (cap > FALLBACK_SHRINK_THRESHOLD_BYTES && framePeakBytes <= (cap >>> 2)) {
                    lowUseFrames++;
                    if (lowUseFrames >= FALLBACK_SHRINK_IDLE_FRAMES) {
                        buf = null;
                        lowUseFrames = 0;
                    }
                } else {
                    lowUseFrames = 0;
                }
            } else {
                lowUseFrames = 0;
            }
            framePeakBytes = 0;
        }

        public void clearAll() {
            releaseSlice();
            buf = null;
            framePeakBytes = 0;
            lowUseFrames = 0;
        }

        long fallbackBytes() {
            return (!arenaOwned && buf != null) ? buf.capacity() : 0L;
        }
    }
}
