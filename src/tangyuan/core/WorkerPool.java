package tangyuan.core;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

public final class WorkerPool implements java.util.concurrent.Executor, AutoCloseable {
    private static final long SPIN_NANOS = 300_000L; // 300 us: stay hot across a frame's part burst

    private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final WorkerSlot[] slots;
    private volatile boolean shutdown;

    public WorkerPool(int n) {
        if(n<=0)throw new IllegalArgumentException("workers");
        slots = new WorkerSlot[n];
        for (int i = 0; i < n; i++) {
            WorkerSlot s = new WorkerSlot();
            Thread t = new Thread(() -> loop(s), "Tangyuan-Worker-" + i);
            t.setDaemon(true);
            s.thread = t;
            slots[i] = s;
            t.start();
        }
    }

    public void execute(Runnable r) {
        if (shutdown) throw new java.util.concurrent.RejectedExecutionException("closed");
        queue.offer(r);
        // wake at most one parked worker; plain read first to skip CAS when awake
        for (WorkerSlot s : slots) {
            if (s.parked.get() && s.parked.compareAndSet(true, false)) {
                LockSupport.unpark(s.thread);
                break;
            }
        }
    }

    public void close() {
        shutdown = true;
        for (WorkerSlot s : slots) {
            LockSupport.unpark(s.thread);
        }
    }

    private void loop(WorkerSlot slot) {
        while (true) {
            Runnable r = queue.poll();
            if (r == null) {
                long deadline = System.nanoTime() + SPIN_NANOS;
                int n = 0;
                while ((r = queue.poll()) == null) {
                    if ((++n & 63) == 0 && System.nanoTime() >= deadline) {
                        break;
                    }
                    Thread.onSpinWait();
                }
                if (r == null) {
                    slot.parked.set(true);
                    r = queue.poll();
                    if (r == null) {
                        if (shutdown) {
                            slot.parked.set(false);
                            return;
                        }
                        LockSupport.parkNanos(50_000_000L);
                        slot.parked.set(false);
                        continue;
                    }
                    slot.parked.set(false);
                }
            }
            try {
                r.run();
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
    }

    private static final class WorkerSlot {
        Thread thread;
        final AtomicBoolean parked = new AtomicBoolean();
    }
}
