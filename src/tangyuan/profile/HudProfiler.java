package tangyuan.profile;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraftforge.client.gui.overlay.NamedGuiOverlay;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBusInvokeDispatcher;
import net.minecraftforge.eventbus.api.IEventListener;

/**
 * Zero-overhead-when-idle profiler for ForgeGui overlays and RenderGuiEvent listeners.
 * Active strictly inside Mooncake sampling windows (RenderProfiler.isSampling()).
 * Uses IdentityHashMap caches and lock-free render-thread hot paths;
 * cross-thread visibility at window end is established by TangyuanSession.sealedFrames.
 */
public final class HudProfiler {
    private static final int MAX_DEPTH = 32;

    private static final Object LOCK = new Object();
    private static final Map<String, Entry> ALL_ENTRIES = new HashMap<>(128);
    private static final IdentityHashMap<NamedGuiOverlay, Entry> PRE_OVERLAYS = new IdentityHashMap<>(32);
    private static final IdentityHashMap<NamedGuiOverlay, Entry> RENDER_OVERLAYS = new IdentityHashMap<>(32);
    private static final IdentityHashMap<NamedGuiOverlay, Entry> POST_OVERLAYS = new IdentityHashMap<>(32);
    private static final IdentityHashMap<IEventListener, Entry> GUI_PRE_LISTENERS = new IdentityHashMap<>(64);
    private static final IdentityHashMap<IEventListener, Entry> GUI_POST_LISTENERS = new IdentityHashMap<>(64);

    public static final IEventBusInvokeDispatcher DISPATCHER_GUI_PRE =
            (listener, event) ->
                    dispatchListener(GUI_PRE_LISTENERS, "pre_listener:", "event_pre_listener", listener, event);

    public static final IEventBusInvokeDispatcher DISPATCHER_GUI_POST =
            (listener, event) ->
                    dispatchListener(GUI_POST_LISTENERS, "post_listener:", "event_post_listener", listener, event);

    private static final Entry[] STACK_ENTRY = new Entry[MAX_DEPTH];
    private static final long[] STACK_NS = new long[MAX_DEPTH];
    private static final long[] STACK_ALLOC = new long[MAX_DEPTH];
    private static int depth;
    private static volatile int resolvedBusId = -1;

    private static final com.sun.management.ThreadMXBean ALLOC_BEAN;

    static {
        com.sun.management.ThreadMXBean bean = null;
        try {
            java.lang.management.ThreadMXBean tmb = ManagementFactory.getThreadMXBean();
            if (tmb instanceof com.sun.management.ThreadMXBean sun && sun.isThreadAllocatedMemorySupported()) {
                bean = sun;
            }
        } catch (Throwable ignored) {
        }
        ALLOC_BEAN = bean;
    }

    public static final class Entry {
        public final String id;
        public final String kind;
        public long calls;
        public long totalNs;
        public long maxNs;
        public long allocBytes;

        Entry(String id, String kind) {
            this.id = id;
            this.kind = kind;
        }

        Entry copy() {
            Entry c = new Entry(id, kind);
            c.calls = calls;
            c.totalNs = totalNs;
            c.maxNs = maxNs;
            c.allocBytes = allocBytes;
            return c;
        }
    }

    public record Snapshot(List<Entry> entries) {
    }

    private HudProfiler() {
    }

    private static void dispatchListener(
            IdentityHashMap<IEventListener, Entry> cache,
            String prefix,
            String kind,
            IEventListener listener,
            Event event
    ) {
        if (listener instanceof EventPriority) {
            listener.invoke(event);
            return;
        }
        enterListener(cache, prefix, kind, listener);
        try {
            listener.invoke(event);
        } finally {
            exit();
        }
    }

    private static void enterListener(
            IdentityHashMap<IEventListener, Entry> cache,
            String prefix,
            String kind,
            IEventListener listener
    ) {
        if (!RenderProfiler.isSampling() || depth >= MAX_DEPTH || listener == null) return;
        Entry entry = cache.get(listener);
        if (entry == null) {
            String key = prefix + formatListenerId(listener);
            entry = new Entry(key, kind);
            cache.put(listener, entry);
            synchronized (LOCK) {
                ALL_ENTRIES.put(key, entry);
            }
        }
        push(entry);
    }

    private static String formatListenerId(IEventListener listener) {
        String s = listener.toString();
        if (s == null || s.isEmpty()) {
            return listener.getClass().getName();
        }
        if (s.startsWith("ASM: ")) {
            s = s.substring(5);
        }
        // Collapse verbose JVM method descriptors "(L...;)V" -> "()"
        int open = s.indexOf('(');
        if (open >= 0) {
            int close = s.indexOf(')', open);
            if (close > open) {
                s = s.substring(0, open) + "()" + s.substring(close + 1);
            }
        }
        if (s.length() > 120) {
            s = s.substring(0, 120);
        }
        return s.trim();
    }

    private static int resolveForgeBusId() {
        int id = resolvedBusId;
        if (id >= 0) return id;
        try {
            Field f = EventBus.class.getDeclaredField("busID");
            f.setAccessible(true);
            id = f.getInt(MinecraftForge.EVENT_BUS);
        } catch (Throwable t) {
            id = 0;
        }
        resolvedBusId = id;
        return id;
    }

    static long currentThreadAllocatedBytes() {
        if (ALLOC_BEAN == null) return 0L;
        return ALLOC_BEAN.getCurrentThreadAllocatedBytes();
    }

    public static void beginWindow() {
        synchronized (LOCK) {
            ALL_ENTRIES.clear();
            PRE_OVERLAYS.clear();
            RENDER_OVERLAYS.clear();
            POST_OVERLAYS.clear();
            GUI_PRE_LISTENERS.clear();
            GUI_POST_LISTENERS.clear();
            depth = 0;
        }
    }

    public static void onFrameOpen() {
        depth = 0;
    }

    public static void onFrameSeal() {
        depth = 0;
    }

    public static void endHudFrame() {
        depth = 0;
    }

    public static void endWindow() {
        depth = 0;
    }

    public static void enterOverlayPre(NamedGuiOverlay overlay) {
        if (!RenderProfiler.isSampling() || depth >= MAX_DEPTH || overlay == null) return;
        push(lookupOverlay(overlay, PRE_OVERLAYS, "pre:", "overlay_pre"));
    }

    public static void enterOverlayRender(NamedGuiOverlay overlay) {
        if (!RenderProfiler.isSampling() || depth >= MAX_DEPTH || overlay == null) return;
        push(lookupOverlay(overlay, RENDER_OVERLAYS, "overlay:", "overlay"));
    }

    public static void enterOverlayPost(NamedGuiOverlay overlay) {
        if (!RenderProfiler.isSampling() || depth >= MAX_DEPTH || overlay == null) return;
        push(lookupOverlay(overlay, POST_OVERLAYS, "post:", "overlay_post"));
    }

    private static Entry lookupOverlay(
            NamedGuiOverlay overlay,
            IdentityHashMap<NamedGuiOverlay, Entry> map,
            String prefix,
            String kind
    ) {
        Entry entry = map.get(overlay);
        if (entry == null) {
            String key = prefix + overlay.id();
            entry = new Entry(key, kind);
            map.put(overlay, entry);
            synchronized (LOCK) {
                ALL_ENTRIES.put(key, entry);
            }
        }
        return entry;
    }

    public static void enter(String key, String kind) {
        if (!RenderProfiler.isSampling() || depth >= MAX_DEPTH) return;
        Entry entry = ALL_ENTRIES.get(key);
        if (entry == null) {
            entry = new Entry(key, kind);
            synchronized (LOCK) {
                ALL_ENTRIES.put(key, entry);
            }
        }
        push(entry);
    }

    private static void push(Entry entry) {
        STACK_ENTRY[depth] = entry;
        STACK_NS[depth] = System.nanoTime();
        STACK_ALLOC[depth] = currentThreadAllocatedBytes();
        depth++;
    }

    public static void exit() {
        if (depth <= 0) return;
        depth--;
        Entry entry = STACK_ENTRY[depth];
        STACK_ENTRY[depth] = null;
        if (entry == null) return;
        long dt = System.nanoTime() - STACK_NS[depth];
        long da = currentThreadAllocatedBytes() - STACK_ALLOC[depth];
        if (dt < 0L) dt = 0L;
        if (da < 0L) da = 0L;
        entry.calls++;
        entry.totalNs += dt;
        if (dt > entry.maxNs) entry.maxNs = dt;
        entry.allocBytes += da;
    }

    public static Snapshot snapshot() {
        List<Entry> copy;
        synchronized (LOCK) {
            copy = new ArrayList<>(ALL_ENTRIES.size());
            for (Entry e : ALL_ENTRIES.values()) {
                copy.add(e.copy());
            }
        }
        copy.sort((a, b) -> {
            int cmp = Long.compare(b.totalNs, a.totalNs);
            return cmp != 0 ? cmp : Long.compare(b.calls, a.calls);
        });
        return new Snapshot(copy);
    }

    public static List<String> describeEventListeners(Class<?> eventClass) {
        List<String> out = new ArrayList<>();
        if (eventClass == null) return out;
        try {
            Class<?> helper = Class.forName("net.minecraftforge.eventbus.api.EventListenerHelper");
            Method getList = helper.getMethod("getListenerList", Class.class);
            Object list = getList.invoke(null, eventClass);
            if (list == null) return out;
            Method getListeners = list.getClass().getMethod("getListeners", int.class);
            Object arr = getListeners.invoke(list, resolveForgeBusId());
            if (arr instanceof Object[] listeners) {
                for (Object l : listeners) {
                    if (l != null && !"net.minecraftforge.eventbus.api.EventPriority".equals(l.getClass().getName())) {
                        out.add(l.toString());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }
}
