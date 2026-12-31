package fangtang.core;

import fangtang.api.FangtangApi;
import fangtang.api.ManagedResource;
import fangtang.core.Model.PressureLevel;
import java.lang.ref.Reference;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import tangyuan.core.Mesh;
import tangyuan.vanilla.VanillaColdCache;

/**
 * Integration test exercising Tangyuan's VanillaColdCache against Fangtang 0.3.2
 * without starting Minecraft or touching OpenGL.
 */
public final class TangyuanColdIntegration {
    private static Mesh sampleMesh() {
        float[] verts = new float[24];
        verts[1] = 1f;
        verts[9] = 1f;
        verts[17] = 1f;
        verts[10] = 1f;
        verts[19] = 1f;
        return Mesh.build(verts);
    }

    public static void main(String[] args) {
        ResourceRegistry registry = new ResourceRegistry(null);
        FangtangApi.Backend backend = (FangtangApi.Backend) Proxy.newProxyInstance(
                FangtangApi.class.getClassLoader(),
                new Class<?>[]{FangtangApi.Backend.class},
                (proxy, method, values) -> {
                    if ("register".equals(method.getName())) {
                        return registry.register((ManagedResource) values[0]);
                    }
                    throw new AssertionError("Unexpected backend call: " + method);
                }
        );

        // 1. Pre-bind staging (Fangtang 0.3.2 buffers registration until bind)
        assert VanillaColdCache.connect() : "pre-bind connect should stage and return true";
        assert VanillaColdCache.active() : "VanillaColdCache should activate immediately on staged registration";
        assert FangtangApi.pendingResourceCount() == 1 : "expected 1 pending resource before bind";
        assert registry.size() == 0;

        Mesh mesh = sampleMesh();
        long size = mesh.bytes();
        long now = System.nanoTime();
        long cold = now - 61_000_000_000L;
        var stagedSlot = VanillaColdCache.track(mesh, size, cold);
        assert stagedSlot != null : "tracking must work while pre-bind staged";

        // 2. Bind backend -> staged registration flushes once without duplicates
        FangtangApi.bind(backend);
        try {
            assert FangtangApi.pendingResourceCount() == 0 : "pending queue should flush on bind";
            assert registry.size() == 1 : "expected exactly 1 registered resource";
            assert VanillaColdCache.connect() : "idempotent connect should return true";
            assert registry.size() == 1 : "no duplicate registration allowed";

            var candidate = registry.candidate("tangyuan:baked_model_cache");
            assert candidate != null : "candidate tangyuan:baked_model_cache must exist";
            assert candidate.snapshot().usedBytes() == size : "staged slot must be visible after bind";
            assert candidate.snapshot().reclaimableBytes() == size;

            // 3. Real Mesh tracking, reheat, invalidation, and ProgressiveEviction detach
            VanillaColdCache.reset();
            var worker = new ProgressiveEviction(registry, () -> 0L);
            now = System.nanoTime();
            cold = now - 61_000_000_000L;
            var active = VanillaColdCache.track(mesh, size, now);
            var renewed = VanillaColdCache.track(mesh, size, cold);
            var invalid = VanillaColdCache.track(mesh, size, cold);
            var victim = VanillaColdCache.track(mesh, size, cold);
            var ledger = registry.captureLedger(1, 1);
            assert ledger.registeredHeapBytes() == size * 4;
            assert ledger.totalReclaimableBytes() == size * 3;
            assert renewed.get(System.nanoTime()) == mesh;
            invalid.invalidate();
            worker.enable(true);
            worker.sample(worker.epoch(), PressureLevel.HIGH, ledger, 1);
            worker.frame(1, Runnable::run);
            assert worker.status().contains("successes=1 detachedBytes=" + size) : worker.status();
            assert victim.get(now) == null;
            assert active.get(now) == mesh && renewed.get(now) == mesh;
            assert mesh.vertexCount == 3 : "detached Mesh remains usable by existing draw queues";

            // 4. Single-step batch eviction capped at MAX_EVICT_PER_STEP = 16
            VanillaColdCache.reset();
            List<VanillaColdCache.Slot<Mesh>> batchSlots = new ArrayList<>(20);
            cold = System.nanoTime() - 61_000_000_000L;
            for (int i = 0; i < 20; i++) {
                var s = VanillaColdCache.track(sampleMesh(), size, cold);
                assert s != null;
                batchSlots.add(s);
            }
            var batchSnap = candidate.snapshot();
            assert batchSnap.entryCount() == 20 && batchSnap.reclaimableBytes() == size * 20;
            long step1 = candidate.evict(size * 25, 50_000_000L);
            assert step1 == size * 16 : "single evict step must cap at 16 entries, got " + step1;
            var midSnap = candidate.snapshot();
            assert midSnap.entryCount() == 4 && midSnap.reclaimableBytes() == size * 4;
            long step2 = candidate.evict(size * 25, 50_000_000L);
            assert step2 == size * 4 : "second evict step must finish remaining 4 entries, got " + step2;
            var afterSnap = candidate.snapshot();
            assert afterSnap.entryCount() == 0 && afterSnap.usedBytes() == 0 && afterSnap.reclaimableBytes() == 0;

            // 5. Remaining targetBytes cap truncation
            VanillaColdCache.reset();
            cold = System.nanoTime() - 61_000_000_000L;
            var c1 = VanillaColdCache.track(sampleMesh(), size, cold);
            var c2 = VanillaColdCache.track(sampleMesh(), size, cold);
            var c3 = VanillaColdCache.track(sampleMesh(), size, cold);
            assert candidate.snapshot().entryCount() == 3;
            long capped = candidate.evict(size * 2 + (size - 1), 50_000_000L);
            assert capped == size * 2 : "evict must not exceed targetBytes, got " + capped;
            assert candidate.snapshot().entryCount() == 1;
            assert candidate.evict(size - 1, 50_000_000L) == 0;
            assert candidate.snapshot().entryCount() == 1;
            Reference.reachabilityFence(c1);
            Reference.reachabilityFence(c2);
            Reference.reachabilityFence(c3);

            // 6. reset() invalidation
            VanillaColdCache.reset();
            cold = System.nanoTime() - 61_000_000_000L;
            var unloaded = VanillaColdCache.track(sampleMesh(), size, cold);
            assert candidate.snapshot().reclaimableBytes() == size;
            VanillaColdCache.reset();
            assert candidate.evict(size, 50_000_000L) == 0;
            assert candidate.snapshot().usedBytes() == 0;
            Reference.reachabilityFence(unloaded);

            // 7. Recovery after rebuild following reset()
            VanillaColdCache.reset();
            cold = System.nanoTime() - 61_000_000_000L;
            var rebuilt = VanillaColdCache.track(sampleMesh(), size, cold);
            assert candidate.snapshot().entryCount() == 1 && candidate.snapshot().reclaimableBytes() == size
                    : "rebuilt slot must be tracked and visible after reset";
            assert candidate.evict(size, 50_000_000L) == size : "rebuilt cold slot must be evictable";
            assert rebuilt.get(System.nanoTime()) == null : "detached rebuilt slot must return null";
            assert candidate.snapshot().usedBytes() == 0;

            System.out.println("[PASS] Tangyuan cold integration: pre-bind staging, real Mesh, 16-entry batch, target cap, worker, reset, rebuild");
        } finally {
            FangtangApi.unbind(backend);
        }
    }
}
