package tangyuan.profile;

import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.block.entity.BlockEntity;
import tangyuan.core.RenderPass;

/** Render-thread only. The writer receives immutable data and no world references. */
public final class SlowCalls {
    private static final long LIMIT_NS = 2_000_000;
    private static final int CAP = 4096;
    private static final List<String> calls = new ArrayList<>(), passes = new ArrayList<>();
    private static int depth, dropped, passDropped, unpaired, detailErrors;
    static int frame;
    private static Slot[] stack = new Slot[16];

    private static final class Slot {
        TimingStack.Entry entry;
        Object target, renderer;
        long allocated, itemStart, itemNs;
        int itemDepth;
        String model;
        final String[] names = new String[8];
        final int[] counts = new int[8];
        int used, overflow;
        String breakdown() {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < used; i++) {
                if (i > 0) out.append('|');
                out.append(names[i]).append('=').append(counts[i]);
            }
            if (overflow > 0) out.append("|other=").append(overflow);
            return out.toString();
        }
        void clear() {
            target = renderer = null;
            entry = null;
            model = "";
            itemDepth = 0;
            itemNs = 0;
            Arrays.fill(names, 0, used, null);
            used = overflow = 0;
        }
    }

    static void reset() {
        clearStack();
        calls.clear();
        passes.clear();
        dropped = passDropped = unpaired = detailErrors = 0;
    }

    static void clearStack() {
        unpaired += depth;
        while (depth > 0) stack[--depth].clear();
    }

    static void push(TimingStack.Entry entry, Object target, Object renderer) {
        if (depth == stack.length) stack = Arrays.copyOf(stack, depth * 2);
        Slot s = stack[depth];
        if (s == null) stack[depth] = s = new Slot();
        depth++;
        s.entry = entry;
        s.target = target;
        s.renderer = renderer;
        s.allocated = HudProfiler.currentThreadAllocatedBytes();
    }

    // Only time the outer ItemRenderer call(s) within a displayed item.
    public static void itemBegin(Object model) {
        if (!RenderProfiler.isSampling() || !RenderSystem.isOnRenderThread() || depth == 0) return;
        Slot s = stack[depth - 1];
        if (s.target instanceof ItemFrame && s.itemDepth++ == 0) {
            s.model = model == null ? "" : model.getClass().getName();
            s.itemStart = System.nanoTime();
        }
    }

    public static void itemEnd() {
        if (!RenderProfiler.isSampling() || !RenderSystem.isOnRenderThread() || depth == 0) return;
        Slot s = stack[depth - 1];
        if (s.itemDepth > 0 && --s.itemDepth == 0) s.itemNs += System.nanoTime() - s.itemStart;
    }

    static void pop(long ns, long self) {
        Slot s = stack[--depth];
        try {
            if (s.itemDepth != 0) unpaired++;
            if (ns < LIMIT_NS) return;
            if (calls.size() >= CAP) { dropped++; return; }
            long end = HudProfiler.currentThreadAllocatedBytes();
            long alloc = s.allocated > 0 && end >= s.allocated ? end - s.allocated : -1;
            String kind = "entity", renderer = s.entry.rendererClass, item = "", gun = "", entityId = "";
            double x, y, z;
            if (s.target instanceof BlockEntity be) {
                kind = "ber";
                var pos = be.m_58899_();
                x = pos.m_123341_(); y = pos.m_123342_(); z = pos.m_123343_();
                if (s.renderer != null) renderer = s.renderer.getClass().getName();
            } else {
                Entity e = (Entity) s.target;
                x = e.m_20185_(); y = e.m_20186_(); z = e.m_20189_();
                entityId = Integer.toString(e.m_19879_());
                if (e instanceof ItemFrame display) {
                    var st = display.m_31822_();
                    if (!st.m_41619_()) {
                        item = BuiltInRegistries.f_257033_.m_7981_(st.m_41720_()).toString();
                        var tag = st.m_41783_();
                        if (tag != null) gun = tag.m_128461_("GunId");
                    }
                }
            }
            calls.add(frame + "," + kind + "," + csv(s.entry.id) + "," + csv(renderer) + "," +
                    entityId + "," + x + "," + y + "," + z + "," + ns + "," + self + "," + alloc +
                    "," + csv(item) + "," + csv(gun) + "," + csv(s.model) + "," +
                    (s.itemDepth == 0 ? s.itemNs : -1) + "," + csv(s.breakdown()));
        } catch (RuntimeException | LinkageError ex) {
            detailErrors++;
        } finally {
            s.clear();
        }
    }

    // Count direct submissions only. Nested dispatch has a separate slot.
    public static void submitted(String name) {
        if (!RenderProfiler.isSampling() || depth == 0) return;
        Slot s = stack[depth - 1];
        for (int i = 0; i < s.used; i++) {
            if (s.names[i] == name) { s.counts[i]++; return; }
        }
        if (s.used == s.names.length) { s.overflow++; return; }
        s.names[s.used] = name;
        s.counts[s.used++] = 1;
    }

    // Flushes can batch multiple entities and run after dispatch. Never charge them to one item.
    public static void pipeline(String name, RenderPass.Stats s) {
        if (!RenderProfiler.isSampling() || (s.submitNs < LIMIT_NS && s.loads < 64)) return;
        if (passes.size() >= CAP) { passDropped++; return; }
        passes.add(frame + "," + csv(name) + "," + s.parts + "," + s.hits + "," + s.loads +
                "," + s.geometryBytes + "," + s.submitNs + "," + s.drawNs + "," + s.waitNs + "," + s.geometryUploads);
    }

    private static String csv(String value) {
        if (value == null) return "";
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    public record Report(List<String> calls, List<String> passes, int dropped, int passDropped,
                         int unpaired, int detailErrors) {
        public String summary() {
            return "[Slow render calls]\nthresholdNs=" + LIMIT_NS + " calls=" + calls.size() +
                    " dropped=" + dropped + " passes=" + passes.size() + " passDropped=" + passDropped +
                    " unpaired=" + unpaired + " detailErrors=" + detailErrors + "\n\n";
        }

        public void write(Path dir) throws IOException {
            Files.writeString(dir.resolve("tangyuan-slow.csv"),
                    "frame,kind,id,renderer_class,entity_id,x,y,z,total_ns,self_ns,alloc_bytes,item_id,gun_id,model_class,item_render_ns,direct_parts_by_pipeline\n"
                    + String.join("\n", calls));
            Files.writeString(dir.resolve("tangyuan-passes.csv"),
                    "frame,pipeline,parts,hits,loads,geometry_bytes,submit_ns,draw_ns,wait_ns,geometry_uploads\n"
                    + String.join("\n", passes));
        }
    }

    static Report snapshot() {
        return new Report(List.copyOf(calls), List.copyOf(passes), dropped, passDropped, unpaired, detailErrors);
    }
}
