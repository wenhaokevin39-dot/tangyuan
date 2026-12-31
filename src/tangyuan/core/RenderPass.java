package tangyuan.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

/** One render-thread producer. Workers never touch material keys or submit GL. */
public final class RenderPass<K, B> {
    public static final int NO_OVERLAY = 655360;
    /** STRICT merges adjacent keys only. OPAQUE requires order-independent draws. */
    public enum Order { STRICT, MATERIAL, OPAQUE }
    private final Order order;
    private final boolean transformNormals;
    private final PartPool pool;

    /** Single-threaded reusable Part & Batch pool for synchronous resident passes. */
    public static final class PartPool {
        private static final int MAX_POOLED = 16384;
        private static final int MAX_POOLED_BATCHES = 128;
        private static final int MAX_POOLED_LISTS = 512;
        private static final int INITIAL_BONE_FLOATS = 4096;
        private Part[] slots = new Part[256];
        private int count;
        private int highWater;
        private Batch<?>[] batchSlots = new Batch<?>[32];
        private int batchCount;
        private int batchHighWater;
        private final ArrayList<ArrayList<Part>> listPool = new ArrayList<>(64);
        private float[] boneStorage = new float[INITIAL_BONE_FLOATS];
        private int boneCursor;

        ArrayList<Part> borrowList() {
            int n = listPool.size();
            return (n > 0) ? listPool.remove(n - 1) : new ArrayList<>(4);
        }

        void releaseList(ArrayList<Part> list) {
            list.clear();
            if (listPool.size() < MAX_POOLED_LISTS) {
                listPool.add(list);
            }
        }

        @SuppressWarnings("unchecked")
        <K> Batch<K> borrowBatch(K key) {
            if (batchCount >= MAX_POOLED_BATCHES) {
                return new Batch<>(key, this);
            }
            if (batchCount >= batchSlots.length) {
                int next = Math.min(MAX_POOLED_BATCHES, batchSlots.length << 1);
                batchSlots = Arrays.copyOf(batchSlots, next);
            }
            Batch<K> b = (Batch<K>) batchSlots[batchCount];
            if (b == null) {
                b = new Batch<>(key, this);
                batchSlots[batchCount] = b;
            } else {
                b.init(key, this);
            }
            batchCount++;
            if (batchCount > batchHighWater) batchHighWater = batchCount;
            return b;
        }

        int appendBones(float[] src, int boneCount) {
            int needed = boneCount * 16;
            if (boneCursor + needed > boneStorage.length) {
                int cap = boneStorage.length;
                while (cap < boneCursor + needed) {
                    cap <<= 1;
                }
                boneStorage = Arrays.copyOf(boneStorage, cap);
            }
            int offset = boneCursor;
            System.arraycopy(src, 0, boneStorage, offset, needed);
            boneCursor += needed;
            return offset;
        }

        Part borrow(Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light, int overlay) {
            return borrow(mesh, pose, r, g, b, a, light, overlay, 0.0f, 0.0f);
        }

        Part borrow(Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light, int overlay, float uOffset, float vOffset) {
            if (count >= MAX_POOLED) {
                return new Part(mesh, new Matrix4f(pose), r, g, b, a, light, overlay, uOffset, vOffset);
            }
            if (count >= slots.length) {
                int next = Math.min(MAX_POOLED, slots.length << 1);
                slots = Arrays.copyOf(slots, next);
            }
            Part p = slots[count];
            if (p == null) {
                p = new Part(mesh, new Matrix4f(pose), r, g, b, a, light, overlay, uOffset, vOffset);
                slots[count] = p;
            } else {
                p.reset(mesh, pose, r, g, b, a, light, overlay, uOffset, vOffset);
            }
            count++;
            if (count > highWater) highWater = count;
            return p;
        }

        Part borrowRigged(Mesh mesh, Matrix4f pose, float[] srcBones, int boneCount, float r, float g, float b, float a, int light, int overlay) {
            if (count >= MAX_POOLED) {
                Part p = new Part(mesh, new Matrix4f(pose), r, g, b, a, light, overlay);
                p.boneStorage = Arrays.copyOf(srcBones, boneCount * 16);
                p.boneFloatOffset = 0;
                p.boneCount = boneCount;
                return p;
            }
            int off = appendBones(srcBones, boneCount);
            if (count >= slots.length) {
                int next = Math.min(MAX_POOLED, slots.length << 1);
                slots = Arrays.copyOf(slots, next);
            }
            Part p = slots[count];
            if (p == null) {
                p = new Part(mesh, new Matrix4f(pose), r, g, b, a, light, overlay);
                p.boneStorage = boneStorage;
                p.boneFloatOffset = off;
                p.boneCount = boneCount;
                slots[count] = p;
            } else {
                p.resetRigged(mesh, pose, boneStorage, off, boneCount, r, g, b, a, light, overlay);
            }
            count++;
            if (count > highWater) highWater = count;
            return p;
        }

        public void reset() {
            for (int i = 0; i < highWater; i++) {
                Part p = slots[i];
                if (p != null) p.releaseRefs();
            }
            count = 0;
            highWater = 0;
            for (int i = 0; i < batchHighWater; i++) {
                Batch<?> b = batchSlots[i];
                if (b != null) b.releaseRefs(this);
            }
            batchCount = 0;
            batchHighWater = 0;
            boneCursor = 0;
        }

        public void clear() {
            Arrays.fill(slots, null);
            count = 0;
            highWater = 0;
            Arrays.fill(batchSlots, null);
            batchCount = 0;
            batchHighWater = 0;
            listPool.clear();
            boneCursor = 0;
            if (boneStorage.length > INITIAL_BONE_FLOATS) {
                boneStorage = new float[INITIAL_BONE_FLOATS];
            }
        }
    }

    public interface Backend<K, B> {
        B pack(List<Part> parts, int vertices);
        void draw(K key, B buffer, int vertices, Stats metrics);
        void release(B buffer);
        default void beginResidentFlush() {}
        default void endResidentFlush() {}
        default int residentGroupKey(K key) { return 0; }
        default int preferredResidentGroupKey() { return 0; }
        default boolean tryResident(K key, List<Part> visible, Stats stats) { return false; }
        default boolean tryResident(K key, List<Part> visible, boolean transformNormals, Stats stats) {
            return tryResident(key, visible, stats);
        }
        default boolean tryResidentRigged(K key, List<Part> visible, boolean transformNormals, Stats stats) {
            return false;
        }
        default boolean tryResidentKinetic(K key, List<KineticSubmission> items, boolean transformNormals, Stats stats) {
            return false;
        }
    }

    /** Single GPU-evaluated parametric kinetic group submission (API 1.2). */
    public static final class KineticSubmission {
        public Mesh mesh;
        public KineticGroupData group;
        public final Matrix4f baseOriginMat = new Matrix4f();
        public final Matrix4f frustumViewProj = new Matrix4f();
        public boolean hasFrustum;
        public float ox, oy, oz;
        public float cullRadius;
        public float renderTicks, renderSeconds;
        public boolean useLight;
        public int bakedLight;
        public boolean useOverlay;
        public int noOverlay;
        public boolean isShadow;
        public float shadowMaxDist;
        public short irisEntityId, irisBlockEntityId, irisItemId;
    }

    public static final class Stats {
        public long parts, drawn, culled, vertices, draws, uploaded, waitNs, submitNs, timeouts, rebuilt, errors;
        public long geometryUploads, geometryBytes, instanceBytes, commandBytes, commands, hits, loads, cpuDraws, gpuDraws, instances;
        public long retained, used, unchanged;
        public long binaryDraws, shaderRejects, stateRejects, capacityRejects, rebuildNs, drawNs, taken;
        public long fastBindHits, fullApplyCalls;
        public Throwable firstError;
        private void error(Throwable t) { errors++; if (firstError == null) firstError = t; }
    }

    public static final class Part {
        private static final java.util.concurrent.atomic.AtomicIntegerFieldUpdater<Part> STATE =
            java.util.concurrent.atomic.AtomicIntegerFieldUpdater.newUpdater(Part.class, "state");
        private static final int NEW = 0, RUNNING = 1, READY = 2, FAILED = 3;
        private volatile int state;
        public Mesh mesh;
        public float r, g, b, a;
        public float uOffset, vOffset;
        public int light;
        public int overlay;
        public short irisEntityId;
        public short irisBlockEntityId;
        public short irisItemId;
        public float[] boneStorage;
        public int boneFloatOffset;
        public int boneCount;
        private final Matrix4f pose;
        private float[] pos;
        private float[] norms;

        Part(Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light) {
            this(mesh, pose, r, g, b, a, light, NO_OVERLAY, 0.0f, 0.0f);
        }

        Part(Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light, int overlay) {
            this(mesh, pose, r, g, b, a, light, overlay, 0.0f, 0.0f);
        }

        Part(Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light, int overlay, float uOffset, float vOffset) {
            this.mesh = mesh; this.pose = pose; this.r = r; this.g = g; this.b = b; this.a = a;
            this.light = light; this.overlay = overlay;
            this.uOffset = uOffset; this.vOffset = vOffset;
        }

        void reset(Mesh mesh, Matrix4f srcPose, float r, float g, float b, float a, int light, int overlay) {
            reset(mesh, srcPose, r, g, b, a, light, overlay, 0.0f, 0.0f);
        }

        void reset(Mesh mesh, Matrix4f srcPose, float r, float g, float b, float a, int light, int overlay, float uOffset, float vOffset) {
            this.mesh = mesh; this.pose.set(srcPose); this.r = r; this.g = g; this.b = b; this.a = a;
            this.light = light; this.overlay = overlay;
            this.uOffset = uOffset; this.vOffset = vOffset;
            this.irisEntityId = 0; this.irisBlockEntityId = 0; this.irisItemId = 0;
            this.boneStorage = null; this.boneFloatOffset = 0; this.boneCount = 0;
            this.pos = null; this.norms = null; this.state = NEW;
        }

        void resetRigged(Mesh mesh, Matrix4f srcPose, float[] boneStorage, int boneFloatOffset, int boneCount,
                         float r, float g, float b, float a, int light, int overlay) {
            this.mesh = mesh; this.pose.set(srcPose); this.r = r; this.g = g; this.b = b; this.a = a;
            this.light = light; this.overlay = overlay;
            this.uOffset = 0.0f; this.vOffset = 0.0f;
            this.irisEntityId = 0; this.irisBlockEntityId = 0; this.irisItemId = 0;
            this.boneStorage = boneStorage; this.boneFloatOffset = boneFloatOffset; this.boneCount = boneCount;
            this.pos = null; this.norms = null; this.state = NEW;
        }

        void releaseRefs() {
            this.mesh = null; this.boneStorage = null; this.boneFloatOffset = 0; this.boneCount = 0;
            this.uOffset = 0.0f; this.vOffset = 0.0f;
            this.irisEntityId = 0; this.irisBlockEntityId = 0; this.irisItemId = 0;
            this.pos = null; this.norms = null; this.state = NEW;
        }

        public float[] positions() { return pos; }
        public float[] normals() { return norms; }

        private boolean transformOnce(FrustumIntersection frustum, boolean transformNormals) {
            if (!STATE.compareAndSet(this, NEW, RUNNING)) return false;
            try {
                if (mesh.isRigged()) {
                    pos = mesh.transformRigged(pose, boneStorage, boneFloatOffset, boneCount);
                    if (transformNormals) {
                        norms = mesh.transformRiggedNormals(pose, boneStorage, boneFloatOffset, boneCount);
                    }
                } else {
                    pos = mesh.transform(pose, frustum);
                    if (pos != null && transformNormals) norms = mesh.transformNormals(pose);
                }
                state = READY;
                return true;
            } finally { if (state != READY) state = FAILED; }
        }

        public void writeMatrix(java.nio.ByteBuffer target, int offset) { pose.get(offset, target); }
        public void writeMatrixToAddress(long addr) { pose.getToAddress(addr); }
        public void copyPose(Matrix4f dst) { dst.set(pose); }
    }

    private final Executor executor;
    private final Backend<K, B> backend;
    private final FrustumIntersection frustum;
    private final Map<K, Batch<K>> byMaterial = new HashMap<>();
    private final ArrayList<Batch<K>> batches = new ArrayList<>();
    private K lastKey;
    private Batch<K> lastBatch;

    private Batch<K> batch(K key) {
        if (order == Order.STRICT) {
            Batch<K> tail = batches.isEmpty() ? null : batches.get(batches.size() - 1);
            if (tail != null && Objects.equals(key, tail.key)) return tail;
        } else {
            if (key == lastKey && lastBatch != null) return lastBatch;
            Batch<K> existing = byMaterial.get(key);
            if (existing != null) { lastKey = key; lastBatch = existing; return existing; }
        }
        Batch<K> fresh = (pool != null) ? pool.borrowBatch(key) : new Batch<>(key, null);
        batches.add(fresh);
        if (order != Order.STRICT) { byMaterial.put(key, fresh); lastKey = key; lastBatch = fresh; }
        return fresh;
    }

    private CountDownLatch latch;
    private boolean closed;
    private final boolean resident;
    private int culled;
    private Part lastSubmittedPart;
    private KineticSubmission lastKineticSubmission;

    public void stampLastIrisIds(int entityId, int blockEntityId, int itemId) {
        Part p = lastSubmittedPart;
        if (p != null) {
            p.irisEntityId = (short) entityId;
            p.irisBlockEntityId = (short) blockEntityId;
            p.irisItemId = (short) itemId;
            return;
        }
        KineticSubmission ks = lastKineticSubmission;
        if (ks != null) {
            ks.irisEntityId = (short) entityId;
            ks.irisBlockEntityId = (short) blockEntityId;
            ks.irisItemId = (short) itemId;
        }
    }

    public RenderPass(Executor executor, Backend<K, B> backend, Matrix4f projection, boolean cull) {
        this(executor, backend, projection, cull, false);
    }

    public RenderPass(Executor executor, Backend<K, B> backend, Matrix4f projection, boolean cull, boolean resident) {
        this(executor, backend, projection, cull, resident, Order.MATERIAL);
    }

    public RenderPass(Executor executor, Backend<K, B> backend, Matrix4f projection, boolean cull, boolean resident, Order order) {
        this(executor, backend, projection, cull, resident, order, false);
    }

    public RenderPass(Executor executor, Backend<K, B> backend, Matrix4f projection, boolean cull, boolean resident, Order order, boolean transformNormals) {
        this(executor, backend, projection, cull, resident, order, transformNormals, null);
    }

    public RenderPass(Executor executor, Backend<K, B> backend, Matrix4f projection, boolean cull, boolean resident, Order order, boolean transformNormals, PartPool pool) {
        this.order = Objects.requireNonNull(order);
        this.resident = resident;
        this.transformNormals = transformNormals;
        this.pool = resident ? pool : null;
        this.executor = executor; this.backend = backend;
        frustum = cull ? new FrustumIntersection(projection) : null;
    }

    public void submit(K material, Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light) {
        submit(material, mesh, pose, r, g, b, a, light, NO_OVERLAY);
    }

    public void submit(K material, Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light, int overlay) {
        submit(material, mesh, pose, r, g, b, a, light, overlay, 0.0f, 0.0f);
    }

    public void submit(K material, Mesh mesh, Matrix4f pose, float r, float g, float b, float a, int light, int overlay, float uOffset, float vOffset) {
        if (closed) throw new IllegalStateException("closed pass");
        if (resident && !mesh.visible(pose, frustum)) { culled++; lastSubmittedPart = null; lastKineticSubmission = null; return; }
        Batch<K> batch = batch(material);
        Part p = (pool != null)
            ? pool.borrow(mesh, pose, r, g, b, a, light, overlay, uOffset, vOffset)
            : new Part(mesh, new Matrix4f(pose), r, g, b, a, light, overlay, uOffset, vOffset);
        lastSubmittedPart = p;
        lastKineticSubmission = null;
        if (resident && order == Order.OPAQUE) {
            batch.addOpaque(p);
            return;
        }
        batch.items.add(p);
        if (resident) return;
        batch.pending.incrementAndGet();
        dispatch(() -> {
            try { if (!batch.claimed) p.transformOnce(frustum, transformNormals); }
            catch (Throwable t) { batch.failure = t; }
            finally { batchDone(batch); }
        });
    }

    public void submitRigged(K material, Mesh mesh, Matrix4f pose, float[] boneMatrices, int boneCount,
                             float r, float g, float b, float a, int light, int overlay) {
        if (closed) throw new IllegalStateException("closed pass");
        if (mesh == null || !mesh.isRigged()) {
            throw new IllegalArgumentException("submitRigged requires a rigged Mesh");
        }
        if (boneMatrices == null || boneCount < mesh.boneCount || boneMatrices.length < boneCount * 16) {
            throw new IllegalArgumentException("boneMatrices length insufficient for boneCount=" + boneCount);
        }
        if (mesh.vertexCount == 0) { lastSubmittedPart = null; lastKineticSubmission = null; return; }
        Batch<K> batch = batch(material);
        Part p;
        if (pool != null) {
            p = pool.borrowRigged(mesh, pose, boneMatrices, boneCount, r, g, b, a, light, overlay);
        } else {
            p = new Part(mesh, new Matrix4f(pose), r, g, b, a, light, overlay);
            p.boneStorage = Arrays.copyOf(boneMatrices, boneCount * 16);
            p.boneFloatOffset = 0;
            p.boneCount = boneCount;
        }
        lastSubmittedPart = p;
        lastKineticSubmission = null;
        if (resident) {
            if (order == Order.OPAQUE) {
                batch.addRiggedOpaque(p);
            } else {
                batch.riggedItems.add(p);
            }
            return;
        }
        batch.items.add(p);
        batch.pending.incrementAndGet();
        dispatch(() -> {
            try { if (!batch.claimed) p.transformOnce(frustum, transformNormals); }
            catch (Throwable t) { batch.failure = t; }
            finally { batchDone(batch); }
        });
    }

    public void submitKinetic(
            K material,
            Mesh mesh,
            KineticGroupData group,
            Matrix4f baseOriginMat,
            Matrix4f frustumViewProj,
            float ox, float oy, float oz,
            float cullRadius,
            float renderTicks, float renderSeconds,
            boolean useLight, int bakedLight,
            boolean useOverlay, int noOverlay,
            boolean isShadow, float shadowMaxDist
    ) {
        if (closed) throw new IllegalStateException("closed pass");
        if (!resident || mesh == null || group == null || group.instanceCount() <= 0) {
            lastSubmittedPart = null;
            lastKineticSubmission = null;
            return;
        }
        Batch<K> batch = batch(material);
        KineticSubmission ks = new KineticSubmission();
        ks.mesh = mesh;
        ks.group = group;
        ks.baseOriginMat.set(baseOriginMat);
        if (frustumViewProj != null) {
            ks.frustumViewProj.set(frustumViewProj);
            ks.hasFrustum = true;
        } else {
            ks.hasFrustum = false;
        }
        ks.ox = ox;
        ks.oy = oy;
        ks.oz = oz;
        ks.cullRadius = cullRadius;
        ks.renderTicks = renderTicks;
        ks.renderSeconds = renderSeconds;
        ks.useLight = useLight;
        ks.bakedLight = bakedLight;
        ks.useOverlay = useOverlay;
        ks.noOverlay = noOverlay;
        ks.isShadow = isShadow;
        ks.shadowMaxDist = shadowMaxDist;
        batch.kineticItems.add(ks);
        lastSubmittedPart = null;
        lastKineticSubmission = ks;
    }

    private void dispatch(Runnable work) {
        try { executor.execute(work); }
        catch (RejectedExecutionException ex) { work.run(); }
    }

    private final class Packed {
        B buffer;
        int drawn, vertices;
        void release() { if (buffer != null) backend.release(buffer); }
    }

    private Packed pack(List<Part> items) {
        Packed out = new Packed();
        for (Part p : items) if (p.pos != null) {
            out.drawn++;
            out.vertices = Math.addExact(out.vertices, p.mesh.vertexCount);
        }
        if (out.vertices > 0) out.buffer = Objects.requireNonNull(backend.pack(items, out.vertices));
        return out;
    }

    private void batchDone(Batch<K> batch) {
        if (batch.pending.decrementAndGet() != 0) return;
        if (batch.claimed) { latch.countDown(); return; }
        dispatch(() -> {
            try {
                synchronized (batch) { if (batch.claimed || batch.failure != null) return; }
                Packed ready = pack(batch.items);
                synchronized (batch) { if (!batch.claimed) { batch.result = ready; return; } }
                ready.release();
            } catch (Throwable t) { batch.failure = t; }
            finally { latch.countDown(); }
        });
    }

    @SuppressWarnings("unchecked")
    private Packed claimBatch(Batch<K> batch) {
        synchronized (batch) {
            batch.claimed = true;
            return (Packed) batch.result;
        }
    }

    private Packed rebuildBatch(Batch<K> batch, Stats s) {
        // Claim queued work first. Ready outputs are immutable after volatile publication.
        for (Part p : batch.items) if (p.state == Part.NEW && p.transformOnce(frustum, transformNormals)) s.taken++;
        List<Part> copy = null;
        for (int i = 0; i < batch.items.size(); i++) {
            Part p = batch.items.get(i);
            if (p.state == Part.READY) continue;
            // A running job may still publish. Isolate just that part, never
            // wait on an unbounded worker or read a half-written array.
            if (copy == null) copy = new ArrayList<>(batch.items);
            Part q = new Part(p.mesh, p.pose, p.r, p.g, p.b, p.a, p.light, p.overlay, p.uOffset, p.vOffset);
            q.boneStorage = p.boneStorage;
            q.boneFloatOffset = p.boneFloatOffset;
            q.boneCount = p.boneCount;
            q.transformOnce(frustum, transformNormals);
            copy.set(i, q);
        }
        return pack(copy == null ? batch.items : copy);
    }

    private static final class Batch<K> {
        K key;
        PartPool ownerPool;
        Batch(K key, PartPool ownerPool) { this.key = key; this.ownerPool = ownerPool; }
        // The initial ticket is held by the producer until the pass is sealed.
        final AtomicInteger pending = new AtomicInteger(1);
        final List<Part> items = new ArrayList<>();
        final List<Part> riggedItems = new ArrayList<>();
        final List<KineticSubmission> kineticItems = new ArrayList<>();
        private static final int LINEAR_BUCKETS = 16;
        private Mesh[] bucketMesh;
        private ArrayList<Part>[] bucketItems;
        private int linearCount;
        private IdentityHashMap<Mesh, ArrayList<Part>> overflowBuckets;
        private ArrayList<ArrayList<Part>> overflowOrder;

        private Mesh[] riggedBucketMesh;
        private ArrayList<Part>[] riggedBucketItems;
        private int riggedLinearCount;
        private IdentityHashMap<Mesh, ArrayList<Part>> riggedOverflowBuckets;
        private ArrayList<ArrayList<Part>> riggedOverflowOrder;

        volatile Throwable failure;
        volatile boolean claimed;
        Object result;

        void init(K key, PartPool ownerPool) {
            this.key = key;
            this.ownerPool = ownerPool;
            this.pending.set(1);
            this.failure = null;
            this.claimed = false;
            this.result = null;
        }

        void releaseRefs(PartPool pool) {
            this.key = null;
            this.ownerPool = null;
            this.failure = null;
            this.claimed = false;
            this.result = null;
            this.pending.set(1);
            this.items.clear();
            this.riggedItems.clear();
            this.kineticItems.clear();
            for (int i = 0; i < linearCount; i++) {
                bucketMesh[i] = null;
                ArrayList<Part> list = bucketItems[i];
                if (list != null) {
                    pool.releaseList(list);
                    bucketItems[i] = null;
                }
            }
            linearCount = 0;
            if (overflowOrder != null) {
                for (int i = 0, n = overflowOrder.size(); i < n; i++) {
                    pool.releaseList(overflowOrder.get(i));
                }
                overflowOrder.clear();
            }
            if (overflowBuckets != null) overflowBuckets.clear();
            for (int i = 0; i < riggedLinearCount; i++) {
                riggedBucketMesh[i] = null;
                ArrayList<Part> list = riggedBucketItems[i];
                if (list != null) {
                    pool.releaseList(list);
                    riggedBucketItems[i] = null;
                }
            }
            riggedLinearCount = 0;
            if (riggedOverflowOrder != null) {
                for (int i = 0, n = riggedOverflowOrder.size(); i < n; i++) {
                    pool.releaseList(riggedOverflowOrder.get(i));
                }
                riggedOverflowOrder.clear();
            }
            if (riggedOverflowBuckets != null) riggedOverflowBuckets.clear();
        }

        private ArrayList<Part> newBucketList() {
            return (ownerPool != null) ? ownerPool.borrowList() : new ArrayList<>(4);
        }

        @SuppressWarnings("unchecked")
        void addOpaque(Part p) {
            Mesh m = p.mesh;
            if (bucketMesh == null) {
                bucketMesh = new Mesh[LINEAR_BUCKETS];
                bucketItems = new ArrayList[LINEAR_BUCKETS];
            }
            for (int i = 0; i < linearCount; i++) {
                if (bucketMesh[i] == m) { bucketItems[i].add(p); return; }
            }
            if (linearCount < LINEAR_BUCKETS) {
                ArrayList<Part> list = newBucketList();
                list.add(p);
                bucketMesh[linearCount] = m;
                bucketItems[linearCount] = list;
                linearCount++;
                return;
            }
            if (overflowBuckets == null) {
                overflowBuckets = new IdentityHashMap<>(16);
                overflowOrder = new ArrayList<>(16);
            }
            ArrayList<Part> list = overflowBuckets.get(m);
            if (list == null) {
                list = newBucketList();
                overflowBuckets.put(m, list);
                overflowOrder.add(list);
            }
            list.add(p);
        }

        @SuppressWarnings("unchecked")
        void addRiggedOpaque(Part p) {
            Mesh m = p.mesh;
            if (riggedBucketMesh == null) {
                riggedBucketMesh = new Mesh[LINEAR_BUCKETS];
                riggedBucketItems = new ArrayList[LINEAR_BUCKETS];
            }
            for (int i = 0; i < riggedLinearCount; i++) {
                if (riggedBucketMesh[i] == m) { riggedBucketItems[i].add(p); return; }
            }
            if (riggedLinearCount < LINEAR_BUCKETS) {
                ArrayList<Part> list = newBucketList();
                list.add(p);
                riggedBucketMesh[riggedLinearCount] = m;
                riggedBucketItems[riggedLinearCount] = list;
                riggedLinearCount++;
                return;
            }
            if (riggedOverflowBuckets == null) {
                riggedOverflowBuckets = new IdentityHashMap<>(16);
                riggedOverflowOrder = new ArrayList<>(16);
            }
            ArrayList<Part> list = riggedOverflowBuckets.get(m);
            if (list == null) {
                list = newBucketList();
                riggedOverflowBuckets.put(m, list);
                riggedOverflowOrder.add(list);
            }
            list.add(p);
        }

        List<Part> flattenOpaque() {
            if (linearCount == 0) return items;
            items.clear();
            for (int i = 0; i < linearCount; i++) items.addAll(bucketItems[i]);
            if (overflowOrder != null) {
                for (int i = 0; i < overflowOrder.size(); i++) items.addAll(overflowOrder.get(i));
            }
            return items;
        }

        List<Part> flattenRiggedOpaque() {
            if (riggedLinearCount == 0) return riggedItems;
            riggedItems.clear();
            for (int i = 0; i < riggedLinearCount; i++) riggedItems.addAll(riggedBucketItems[i]);
            if (riggedOverflowOrder != null) {
                for (int i = 0; i < riggedOverflowOrder.size(); i++) riggedItems.addAll(riggedOverflowOrder.get(i));
            }
            return riggedItems;
        }
    }

    private void draw(K key, Packed out, Stats s) {
        long start = System.nanoTime();
        try { backend.draw(key, out.buffer, out.vertices, s); }
        finally { s.drawNs += System.nanoTime() - start; }
    }

    private static boolean comesBefore(int keyA, int keyB, int preferred) {
        if (keyA == keyB) return false;
        if (preferred != 0) {
            if (keyA == preferred) return true;
            if (keyB == preferred) return false;
        }
        return keyA < keyB;
    }

    private void groupOpaqueBatchesByBackendKey() {
        int n = batches.size();
        int preferred = backend.preferredResidentGroupKey();
        // Zero-allocation O(N) fast check when all keys match or are already sorted
        boolean sorted = true;
        int prevKey = backend.residentGroupKey(batches.get(0).key);
        for (int i = 1; i < n; i++) {
            int k = backend.residentGroupKey(batches.get(i).key);
            if (comesBefore(k, prevKey, preferred)) {
                sorted = false;
                break;
            }
            prevKey = k;
        }
        if (sorted) return;
        // Stable in-place insertion sort (N is small: typically 2-48 material batches per layer)
        for (int i = 1; i < n; i++) {
            Batch<K> cur = batches.get(i);
            int curKey = backend.residentGroupKey(cur.key);
            int j = i - 1;
            while (j >= 0 && comesBefore(curKey, backend.residentGroupKey(batches.get(j).key), preferred)) {
                batches.set(j + 1, batches.get(j));
                j--;
            }
            batches.set(j + 1, cur);
        }
    }

    /**
     * Pure-Java CPU fallback expansion matching {@code KineticGpuDispatcher}'s GL 4.3 compute shader.
     * Used when a resident GPU backend rejects a kinetic batch so rotating/scrolling visuals never vanish.
     */
    static void expandKineticToParts(KineticSubmission ks, List<Part> out, boolean transformNormals) {
        if (ks == null || ks.mesh == null || ks.group == null || ks.group.instanceCount() <= 0) {
            return;
        }
        int count = ks.group.instanceCount();
        int[] w = ks.group.words();
        FrustumIntersection kFrustum = (ks.hasFrustum && !ks.isShadow) ? new FrustumIntersection(ks.frustumViewProj) : null;
        Quaternionf baseRot = new Quaternionf();
        Quaternionf qk = new Quaternionf();
        Quaternionf q = new Quaternionf();
        Matrix4f localPose = new Matrix4f();

        for (int idx = 0; idx < count; idx++) {
            int o = idx * KineticGroupData.WORDS_PER_INSTANCE;
            float posX = Float.intBitsToFloat(w[o]);
            float posY = Float.intBitsToFloat(w[o + 1]);
            float posZ = Float.intBitsToFloat(w[o + 2]);
            int mode = (int) (Float.intBitsToFloat(w[o + 3]) + 0.5f);
            if (mode == KineticGroupData.MODE_SKIP) {
                continue;
            }

            float pivotRelX = posX + 0.5f + ks.ox;
            float pivotRelY = posY + 0.5f + ks.oy;
            float pivotRelZ = posZ + 0.5f + ks.oz;
            if (ks.isShadow) {
                float allow = ks.shadowMaxDist + Math.max(0.0f, ks.cullRadius);
                if (pivotRelX * pivotRelX + pivotRelY * pivotRelY + pivotRelZ * pivotRelZ > allow * allow) {
                    continue;
                }
            } else if (kFrustum != null) {
                if (!kFrustum.testSphere(pivotRelX, pivotRelY, pivotRelZ, ks.cullRadius)) {
                    continue;
                }
            }

            int rgba = w[o + 16];
            int aByte = (rgba >>> 24) & 0xFF;
            if (aByte == 0) {
                continue;
            }
            float r = (rgba & 0xFF) / 255.0f;
            float g = ((rgba >>> 8) & 0xFF) / 255.0f;
            float b = ((rgba >>> 16) & 0xFF) / 255.0f;
            float a = aByte / 255.0f;

            baseRot.set(
                    Float.intBitsToFloat(w[o + 4]),
                    Float.intBitsToFloat(w[o + 5]),
                    Float.intBitsToFloat(w[o + 6]),
                    Float.intBitsToFloat(w[o + 7])
            );
            float p0x = Float.intBitsToFloat(w[o + 8]);
            float p0y = Float.intBitsToFloat(w[o + 9]);
            float p0z = Float.intBitsToFloat(w[o + 10]);
            float p0w = Float.intBitsToFloat(w[o + 11]);
            float p1x = Float.intBitsToFloat(w[o + 12]);
            float p1y = Float.intBitsToFloat(w[o + 13]);
            float p1z = Float.intBitsToFloat(w[o + 14]);
            float p1w = Float.intBitsToFloat(w[o + 15]);

            float uOff = 0.0f;
            float vOff = 0.0f;
            if (mode == KineticGroupData.MODE_ROTATING) {
                float lenSq = p0x * p0x + p0y * p0y + p0z * p0z;
                if (lenSq > 1e-8f) {
                    float inv = 1.0f / (float) Math.sqrt(lenSq);
                    float angleRad = (float) Math.toRadians(p0w + ks.renderSeconds * p1x);
                    qk.fromAxisAngleRad(p0x * inv, p0y * inv, p0z * inv, angleRad);
                    qk.mul(baseRot, q);
                } else {
                    q.set(baseRot);
                }
            } else {
                q.set(baseRot);
                float fu = p0x * ks.renderTicks + p0z;
                float fv = p0y * ks.renderTicks + p0w;
                uOff = p1x + (fu - (float) Math.floor(fu)) * p1z;
                vOff = p1y + (fv - (float) Math.floor(fv)) * p1w;
            }

            localPose.rotation(q);
            localPose.setTranslation(
                    (posX + 0.5f) - 0.5f * (localPose.m00() + localPose.m10() + localPose.m20()),
                    (posY + 0.5f) - 0.5f * (localPose.m01() + localPose.m11() + localPose.m21()),
                    (posZ + 0.5f) - 0.5f * (localPose.m02() + localPose.m12() + localPose.m22())
            );
            Matrix4f pose = new Matrix4f(ks.baseOriginMat).mul(localPose);

            int instLight = w[o + 17];
            int instOv = w[o + 18];
            int lightOut = ks.useLight
                    ? (Math.max(instLight & 0xFFFF, ks.bakedLight & 0xFFFF)
                            | (Math.max((instLight >>> 16) & 0xFFFF, (ks.bakedLight >>> 16) & 0xFFFF) << 16))
                    : 0x00F000F0;
            int ovOut = ks.useOverlay ? instOv : ks.noOverlay;

            Part p = new Part(ks.mesh, pose, r, g, b, a, lightOut, ovOut, uOff, vOff);
            p.irisEntityId = ks.irisEntityId;
            p.irisBlockEntityId = ks.irisBlockEntityId;
            p.irisItemId = ks.irisItemId;
            p.pos = ks.mesh.transform(pose, null);
            if (transformNormals) {
                p.norms = ks.mesh.transformNormals(pose);
            }
            out.add(p);
        }
    }

    private Stats finishResident() {
        long start = System.nanoTime();
        Stats s = new Stats();
        s.parts = s.culled = culled;
        backend.beginResidentFlush();
        try {
            if (order == Order.OPAQUE && batches.size() >= 2) {
                groupOpaqueBatchesByBackendKey();
            }
            for (Batch<K> batch : batches) {
                List<Part> items = (order == Order.OPAQUE) ? batch.flattenOpaque() : batch.items;
                if (!items.isEmpty()) {
                    s.parts += items.size();
                    try {
                        int vertices = 0;
                        for (Part p : items) vertices = Math.addExact(vertices, p.mesh.vertexCount);
                        long attempt = System.nanoTime();
                        boolean accepted;
                        try { accepted = backend.tryResident(batch.key, items, transformNormals, s); }
                        finally { s.drawNs += System.nanoTime() - attempt; }
                        if (!accepted) {
                            long fallback = System.nanoTime();
                            for (Part p : items) {
                                p.pos = p.mesh.transform(p.pose, null);
                                if (transformNormals) p.norms = p.mesh.transformNormals(p.pose);
                            }
                            Packed out = pack(items);
                            s.rebuildNs += System.nanoTime() - fallback;
                            try { draw(batch.key, out, s); }
                            finally { out.release(); }
                        }
                        s.vertices += vertices;
                        s.drawn += items.size();
                    } catch (Throwable t) { s.error(t); }
                }

                List<Part> rigged = (order == Order.OPAQUE) ? batch.flattenRiggedOpaque() : batch.riggedItems;
                if (!rigged.isEmpty()) {
                    s.parts += rigged.size();
                    try {
                        int vertices = 0;
                        for (Part p : rigged) vertices = Math.addExact(vertices, p.mesh.vertexCount);
                        long attempt = System.nanoTime();
                        boolean accepted;
                        try { accepted = backend.tryResidentRigged(batch.key, rigged, transformNormals, s); }
                        finally { s.drawNs += System.nanoTime() - attempt; }
                        if (!accepted) {
                            long fallback = System.nanoTime();
                            for (Part p : rigged) {
                                p.pos = p.mesh.transformRigged(p.pose, p.boneStorage, p.boneFloatOffset, p.boneCount);
                                if (transformNormals) {
                                    p.norms = p.mesh.transformRiggedNormals(p.pose, p.boneStorage, p.boneFloatOffset, p.boneCount);
                                }
                            }
                            Packed out = pack(rigged);
                            s.rebuildNs += System.nanoTime() - fallback;
                            try { draw(batch.key, out, s); }
                            finally { out.release(); }
                        }
                        s.vertices += vertices;
                        s.drawn += rigged.size();
                    } catch (Throwable t) { s.error(t); }
                }

                if (!batch.kineticItems.isEmpty()) {
                    long totalInst = 0L;
                    long totalVerts = 0L;
                    for (int i = 0; i < batch.kineticItems.size(); i++) {
                        KineticSubmission ks = batch.kineticItems.get(i);
                        long cnt = ks.group.instanceCount();
                        totalInst += cnt;
                        totalVerts += cnt * ks.mesh.vertexCount;
                    }
                    s.parts += totalInst;
                    try {
                        long attempt = System.nanoTime();
                        boolean accepted;
                        try { accepted = backend.tryResidentKinetic(batch.key, batch.kineticItems, transformNormals, s); }
                        finally { s.drawNs += System.nanoTime() - attempt; }
                        if (accepted) {
                            s.drawn += totalInst;
                            s.vertices += totalVerts;
                        } else {
                            long fallback = System.nanoTime();
                            List<Part> fallbackParts = new ArrayList<>((int) Math.min(totalInst, 1024L));
                            for (int i = 0; i < batch.kineticItems.size(); i++) {
                                expandKineticToParts(batch.kineticItems.get(i), fallbackParts, transformNormals);
                            }
                            s.rebuildNs += System.nanoTime() - fallback;
                            s.culled += Math.max(0L, totalInst - fallbackParts.size());
                            if (!fallbackParts.isEmpty()) {
                                Packed out = pack(fallbackParts);
                                try {
                                    draw(batch.key, out, s);
                                    s.drawn += out.drawn;
                                    s.vertices += out.vertices;
                                } finally {
                                    out.release();
                                }
                            }
                        }
                    } catch (Throwable t) { s.error(t); }
                }
            }
        } finally {
            backend.endResidentFlush();
        }
        s.submitNs = System.nanoTime() - start;
        return s;
    }

    public Stats finish(int timeoutMs) {
        if (closed) throw new IllegalStateException("closed pass");
        closed = true;
        if (resident) return finishResident();
        Stats stats = new Stats();
        latch = new CountDownLatch(batches.size());
        for (Batch<K> batch : batches) batchDone(batch);
        long start = System.nanoTime();
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) && latch.getCount() != 0)
                stats.timeouts++;
        } catch (InterruptedException t) { Thread.currentThread().interrupt(); stats.timeouts++; }
        stats.waitNs = System.nanoTime() - start;
        start = System.nanoTime();
        for (Batch<K> batch : batches) {
            stats.parts += batch.items.size();
            Packed ready = claimBatch(batch);
            try {
                if (ready == null) {
                    if (batch.failure != null) stats.error(batch.failure);
                    stats.rebuilt++;
                    long rebuildStart = System.nanoTime();
                    try { ready = rebuildBatch(batch, stats); }
                    finally { stats.rebuildNs += System.nanoTime() - rebuildStart; }
                }
                stats.culled += batch.items.size() - ready.drawn;
                if (ready.buffer != null) {
                    draw(batch.key, ready, stats);
                    stats.drawn += ready.drawn;
                    stats.vertices += ready.vertices;
                }
            } catch (Throwable t) { stats.error(t); }
            finally { if (ready != null) try { ready.release(); } catch (Throwable t) { stats.error(t); } }
        }
        stats.submitNs = System.nanoTime() - start;
        return stats;
    }
}
