package tangyuan.hud;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.NamedGuiOverlay;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.ASMEventHandler;
import net.minecraftforge.eventbus.EventBus;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.EventListenerHelper;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventExceptionHandler;
import net.minecraftforge.eventbus.api.IEventListener;
import net.minecraftforge.fml.loading.FMLLoader;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import tangyuan.Tangyuan;

/**
 * Strictly conservative bytecode-verified fast dispatcher for Forge's
 * RenderGuiOverlayEvent.Pre and RenderGuiOverlayEvent.Post.
 *
 * Parses each ASMEventHandler's entry guard before any side effect. Only proven
 * dead production checks, opposite-subclass checks, and pure overlay whitelists
 * are filtered per NamedGuiOverlay; anything else stays WILDCARD.
 */
public final class OverlayEventFastDispatcher {
    private static final String VANILLA_OVERLAY_OWNER = "net/minecraftforge/client/gui/overlay/VanillaGuiOverlay";
    private static final String NAMED_OVERLAY_OWNER = "net/minecraftforge/client/gui/overlay/NamedGuiOverlay";
    private static final String OVERLAY_EVENT_OWNER = "net/minecraftforge/client/event/RenderGuiOverlayEvent";
    private static final String OVERLAY_PRE_OWNER = "net/minecraftforge/client/event/RenderGuiOverlayEvent$Pre";
    private static final String OVERLAY_POST_OWNER = "net/minecraftforge/client/event/RenderGuiOverlayEvent$Post";
    private static final String RL_OWNER = "net/minecraft/resources/ResourceLocation";
    private static final String FML_LOADER_OWNER = "net/minecraftforge/fml/loading/FMLLoader";

    public enum FilterKind {
        WILDCARD,
        NONE,
        WHITELIST
    }

    public static final class FilterResult {
        public static final FilterResult WILDCARD = new FilterResult(FilterKind.WILDCARD, Set.of(), Set.of());
        public static final FilterResult NONE = new FilterResult(FilterKind.NONE, Set.of(), Set.of());

        public final FilterKind kind;
        public final Set<ResourceLocation> allowedIds;
        public final Set<String> allowedPaths;

        private FilterResult(FilterKind kind, Set<ResourceLocation> ids, Set<String> paths) {
            this.kind = kind;
            this.allowedIds = ids;
            this.allowedPaths = paths;
        }

        public static FilterResult whitelist(Set<ResourceLocation> ids, Set<String> paths) {
            if ((ids == null || ids.isEmpty()) && (paths == null || paths.isEmpty())) {
                return NONE;
            }
            Set<ResourceLocation> idCopy = (ids == null || ids.isEmpty()) ? Set.of() : Collections.unmodifiableSet(new HashSet<>(ids));
            Set<String> pathCopy = (paths == null || paths.isEmpty()) ? Set.of() : Collections.unmodifiableSet(new HashSet<>(paths));
            return new FilterResult(FilterKind.WHITELIST, idCopy, pathCopy);
        }

        public boolean matches(NamedGuiOverlay overlay) {
            if (kind == FilterKind.WILDCARD) return true;
            if (kind == FilterKind.NONE || overlay == null) return false;
            ResourceLocation id = overlay.id();
            if (id == null) return false;
            if (!allowedIds.isEmpty() && allowedIds.contains(id)) return true;
            return !allowedPaths.isEmpty() && allowedPaths.contains(id.m_135815_());
        }
    }

    private static final class CachedOverlayList {
        final IEventListener[] listeners;
        final int nonPhaseCount;

        CachedOverlayList(IEventListener[] listeners, int nonPhaseCount) {
            this.listeners = listeners;
            this.nonPhaseCount = nonPhaseCount;
        }
    }

    private static final class DispatchTable {
        final IEventListener[] sourceArray;
        final FilterResult[] filters;
        final int totalNonPhase;
        final int filteredCount;
        final int wildcardCount;
        final IdentityHashMap<NamedGuiOverlay, CachedOverlayList> byOverlay = new IdentityHashMap<>(32);

        DispatchTable(IEventListener[] sourceArray, FilterResult[] filters, int totalNonPhase, int filteredCount, int wildcardCount) {
            this.sourceArray = sourceArray;
            this.filters = filters;
            this.totalNonPhase = totalNonPhase;
            this.filteredCount = filteredCount;
            this.wildcardCount = wildcardCount;
        }

        CachedOverlayList getForOverlay(NamedGuiOverlay overlay) {
            CachedOverlayList cached = byOverlay.get(overlay);
            if (cached != null) return cached;
            List<IEventListener> out = new ArrayList<>(sourceArray.length);
            int nonPhase = 0;
            for (int i = 0; i < sourceArray.length; i++) {
                IEventListener l = sourceArray[i];
                if (l instanceof EventPriority) {
                    if (trackPhases) {
                        out.add(l);
                    }
                    continue;
                }
                if (filters[i].matches(overlay)) {
                    out.add(l);
                    nonPhase++;
                }
            }
            // Strip empty phase markers if trackPhases is true
            IEventListener[] arr;
            if (nonPhase == 0) {
                arr = EMPTY_LISTENERS;
            } else {
                arr = out.toArray(new IEventListener[0]);
            }
            cached = new CachedOverlayList(arr, nonPhase);
            byOverlay.put(overlay, cached);
            return cached;
        }
    }

    private static final IEventListener[] EMPTY_LISTENERS = new IEventListener[0];

    private static boolean busReflected;
    private static int busId;
    private static boolean trackPhases;
    private static Field shutdownField;
    private static IEventExceptionHandler exceptionHandler;
    private static volatile boolean latched;

    private static DispatchTable preTable;
    private static DispatchTable postTable;

    // Telemetry counters
    private static volatile long winPreTotal;
    private static volatile long winPreFiltered;
    private static volatile long winPreWildcards;
    private static volatile long winPostTotal;
    private static volatile long winPostFiltered;
    private static volatile long winPostWildcards;
    private static volatile long winListenerSkips;
    private static volatile long winEventSkips;
    private static volatile long winErrors;

    private OverlayEventFastDispatcher() {
    }

    public static boolean isLatched() {
        return latched;
    }

    public static void invalidate() {
        preTable = null;
        postTable = null;
    }

    public static void beginWindow() {
        winListenerSkips = 0L;
        winEventSkips = 0L;
        winErrors = 0L;
        DispatchTable pre = preTable;
        if (pre != null) {
            winPreTotal = pre.totalNonPhase;
            winPreFiltered = pre.filteredCount;
            winPreWildcards = pre.wildcardCount;
        } else {
            winPreTotal = 0L;
            winPreFiltered = 0L;
            winPreWildcards = 0L;
        }
        DispatchTable post = postTable;
        if (post != null) {
            winPostTotal = post.totalNonPhase;
            winPostFiltered = post.filteredCount;
            winPostWildcards = post.wildcardCount;
        } else {
            winPostTotal = 0L;
            winPostFiltered = 0L;
            winPostWildcards = 0L;
        }
    }

    public static void resetCountersAndLatch() {
        latched = false;
        invalidate();
        beginWindow();
    }

    public record Snapshot(
            long preTotal,
            long preFiltered,
            long preWildcards,
            long postTotal,
            long postFiltered,
            long postWildcards,
            long listenerSkips,
            long eventSkips,
            long errors
    ) {
    }

    public static Snapshot snapshot() {
        DispatchTable pre = preTable;
        DispatchTable post = postTable;
        return new Snapshot(
                pre != null ? pre.totalNonPhase : winPreTotal,
                pre != null ? pre.filteredCount : winPreFiltered,
                pre != null ? pre.wildcardCount : winPreWildcards,
                post != null ? post.totalNonPhase : winPostTotal,
                post != null ? post.filteredCount : winPostFiltered,
                post != null ? post.wildcardCount : winPostWildcards,
                winListenerSkips,
                winEventSkips,
                winErrors
        );
    }

    private static boolean ensureBusReflect() {
        if (busReflected) return !latched;
        try {
            Object bus = MinecraftForge.EVENT_BUS;
            Class<?> eb = EventBus.class;
            Field fBusId = eb.getDeclaredField("busID");
            fBusId.setAccessible(true);
            busId = fBusId.getInt(bus);

            Field fTrack = eb.getDeclaredField("trackPhases");
            fTrack.setAccessible(true);
            trackPhases = fTrack.getBoolean(bus);

            shutdownField = eb.getDeclaredField("shutdown");
            shutdownField.setAccessible(true);

            Field fEx = eb.getDeclaredField("exceptionHandler");
            fEx.setAccessible(true);
            exceptionHandler = (IEventExceptionHandler) fEx.get(bus);

            busReflected = true;
            return true;
        } catch (Throwable t) {
            latched = true;
            winErrors++;
            Tangyuan.LOG.warn("[Tangyuan] OverlayEventFastDispatcher failed EventBus reflection; disabled", t);
            return false;
        }
    }

    private static boolean isBusShutdown() {
        try {
            return shutdownField != null && shutdownField.getBoolean(MinecraftForge.EVENT_BUS);
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean postPre(ForgeGui gui, NamedGuiOverlay overlay, GuiGraphics gg) {
        if (!ensureBusReflect() || isBusShutdown()) return false;
        try {
            IEventListener[] raw = EventListenerHelper.getListenerList(RenderGuiOverlayEvent.Pre.class).getListeners(busId);
            DispatchTable table = preTable;
            if (table == null || table.sourceArray != raw) {
                table = buildTable(raw, true);
                preTable = table;
                winPreTotal = table.totalNonPhase;
                winPreFiltered = table.filteredCount;
                winPreWildcards = table.wildcardCount;
            }
            CachedOverlayList cached = table.getForOverlay(overlay);
            winListenerSkips += (table.totalNonPhase - cached.nonPhaseCount);
            if (cached.nonPhaseCount == 0) {
                winEventSkips++;
                return false;
            }
            Minecraft mc = Minecraft.m_91087_();
            RenderGuiOverlayEvent.Pre event = new RenderGuiOverlayEvent.Pre(mc.m_91268_(), gg, mc.m_91296_(), overlay);
            dispatch(event, cached.listeners);
            return event.isCanceled();
        } catch (Throwable t) {
            winErrors++;
            latched = true;
            Tangyuan.LOG.warn("[Tangyuan] OverlayEventFastDispatcher Pre latched off", t);
            Minecraft mc = Minecraft.m_91087_();
            return MinecraftForge.EVENT_BUS.post(new RenderGuiOverlayEvent.Pre(mc.m_91268_(), gg, mc.m_91296_(), overlay));
        }
    }

    public static void postPost(ForgeGui gui, NamedGuiOverlay overlay, GuiGraphics gg) {
        if (!ensureBusReflect() || isBusShutdown()) return;
        try {
            IEventListener[] raw = EventListenerHelper.getListenerList(RenderGuiOverlayEvent.Post.class).getListeners(busId);
            DispatchTable table = postTable;
            if (table == null || table.sourceArray != raw) {
                table = buildTable(raw, false);
                postTable = table;
                winPostTotal = table.totalNonPhase;
                winPostFiltered = table.filteredCount;
                winPostWildcards = table.wildcardCount;
            }
            CachedOverlayList cached = table.getForOverlay(overlay);
            winListenerSkips += (table.totalNonPhase - cached.nonPhaseCount);
            if (cached.nonPhaseCount == 0) {
                winEventSkips++;
                return;
            }
            Minecraft mc = Minecraft.m_91087_();
            RenderGuiOverlayEvent.Post event = new RenderGuiOverlayEvent.Post(mc.m_91268_(), gg, mc.m_91296_(), overlay);
            dispatch(event, cached.listeners);
        } catch (Throwable t) {
            winErrors++;
            latched = true;
            Tangyuan.LOG.warn("[Tangyuan] OverlayEventFastDispatcher Post latched off", t);
            Minecraft mc = Minecraft.m_91087_();
            MinecraftForge.EVENT_BUS.post(new RenderGuiOverlayEvent.Post(mc.m_91268_(), gg, mc.m_91296_(), overlay));
        }
    }

    private static void dispatch(Event event, IEventListener[] list) {
        for (int i = 0; i < list.length; i++) {
            IEventListener l = list[i];
            if (l instanceof EventPriority ep) {
                if (trackPhases) {
                    event.setPhase(ep);
                }
                continue;
            }
            try {
                l.invoke(event);
            } catch (Throwable t) {
                if (exceptionHandler != null) {
                    exceptionHandler.handleException(MinecraftForge.EVENT_BUS, event, list, i, t);
                } else {
                    throw t;
                }
            }
        }
    }

    private static DispatchTable buildTable(IEventListener[] raw, boolean isPre) {
        FilterResult[] filters = new FilterResult[raw.length];
        int totalNonPhase = 0;
        int filtered = 0;
        int wildcards = 0;
        for (int i = 0; i < raw.length; i++) {
            IEventListener l = raw[i];
            if (l instanceof EventPriority) {
                filters[i] = FilterResult.WILDCARD;
                continue;
            }
            totalNonPhase++;
            FilterResult res = analyzeListener(l, isPre);
            filters[i] = res;
            if (res.kind == FilterKind.WILDCARD) {
                wildcards++;
            } else {
                filtered++;
            }
        }
        return new DispatchTable(raw, filters, totalNonPhase, filtered, wildcards);
    }

    private static FilterResult analyzeListener(IEventListener listener, boolean isPre) {
        if (!(listener instanceof ASMEventHandler)) {
            return FilterResult.WILDCARD;
        }
        try {
            String desc = listener.toString();
            if (desc == null || !desc.startsWith("ASM: ")) {
                return FilterResult.WILDCARD;
            }
            // Format: "ASM: class foo.Bar methodName(L...;)V" or "ASM: foo.Bar@hex methodName(L...;)V"
            String body = desc.substring(5).trim();
            String className;
            String methodPart;
            if (body.startsWith("class ")) {
                String rest = body.substring(6).trim();
                int sp = rest.indexOf(' ');
                if (sp <= 0) return FilterResult.WILDCARD;
                className = rest.substring(0, sp).trim();
                methodPart = rest.substring(sp + 1).trim();
            } else {
                int sp = body.indexOf(' ');
                if (sp <= 0) return FilterResult.WILDCARD;
                String objStr = body.substring(0, sp).trim();
                int at = objStr.indexOf('@');
                className = at > 0 ? objStr.substring(0, at) : objStr;
                methodPart = body.substring(sp + 1).trim();
            }
            int paren = methodPart.indexOf('(');
            if (paren <= 0) return FilterResult.WILDCARD;
            String methodName = methodPart.substring(0, paren);
            String methodDesc = methodPart.substring(paren);

            Class<?> owner = loadClass(listener.getClass().getClassLoader(), className);
            if (owner == null) return FilterResult.WILDCARD;

            String internal = owner.getName().replace('.', '/');
            ClassLoader cl = owner.getClassLoader();
            if (cl == null) cl = OverlayEventFastDispatcher.class.getClassLoader();
            try (InputStream is = cl.getResourceAsStream(internal + ".class")) {
                if (is == null) return FilterResult.WILDCARD;
                ClassNode cn = new ClassNode();
                new ClassReader(is).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (MethodNode mn : cn.methods) {
                    if (mn.name.equals(methodName) && mn.desc.equals(methodDesc)) {
                        return analyzeOverlayFilter(owner, mn, isPre, FMLLoader.isProduction());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return FilterResult.WILDCARD;
    }

    private static Class<?> loadClass(ClassLoader preferred, String name) {
        ClassLoader[] loaders = new ClassLoader[] {
                preferred,
                Thread.currentThread().getContextClassLoader(),
                ForgeGui.class.getClassLoader(),
                OverlayEventFastDispatcher.class.getClassLoader()
        };
        for (ClassLoader cl : loaders) {
            if (cl == null) continue;
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    // --- Symbolic entry-guard analyzer (also directly unit-tested by OverlayFilterCheck) ---

    private enum SymKind {
        THIS,
        EVENT,
        OVERLAY,
        OVERLAY_ID,
        OVERLAY_PATH,
        CONST,
        MATCH_TRUE,   // top is true iff overlay matches whitelist
        PROD_FLAG,    // FMLLoader.isProduction()
        IS_EVENT_PRE, // event instanceof Pre
        IS_EVENT_POST,// event instanceof Post
        UNKNOWN
    }

    private static final class Sym {
        static final Sym THIS = new Sym(SymKind.THIS, null, null, null);
        static final Sym EVENT = new Sym(SymKind.EVENT, null, null, null);
        static final Sym OVERLAY = new Sym(SymKind.OVERLAY, null, null, null);
        static final Sym OVERLAY_ID = new Sym(SymKind.OVERLAY_ID, null, null, null);
        static final Sym OVERLAY_PATH = new Sym(SymKind.OVERLAY_PATH, null, null, null);
        static final Sym PROD_FLAG = new Sym(SymKind.PROD_FLAG, null, null, null);
        static final Sym IS_PRE = new Sym(SymKind.IS_EVENT_PRE, null, null, null);
        static final Sym IS_POST = new Sym(SymKind.IS_EVENT_POST, null, null, null);
        static final Sym UNKNOWN = new Sym(SymKind.UNKNOWN, null, null, null);

        final SymKind kind;
        final Object value;
        final ResourceLocation matchId;
        final String matchPath;

        private Sym(SymKind kind, Object value, ResourceLocation matchId, String matchPath) {
            this.kind = kind;
            this.value = value;
            this.matchId = matchId;
            this.matchPath = matchPath;
        }

        static Sym constant(Object v) {
            return new Sym(SymKind.CONST, v, null, null);
        }

        static Sym matchId(ResourceLocation id) {
            return new Sym(SymKind.MATCH_TRUE, null, id, null);
        }

        static Sym matchPath(String path) {
            return new Sym(SymKind.MATCH_TRUE, null, null, path);
        }
    }

    private static AbstractInsnNode nextReal(AbstractInsnNode n) {
        while (n != null && (n instanceof LabelNode || n instanceof LineNumberNode || n instanceof FrameNode)) {
            n = n.getNext();
        }
        return n;
    }

    private static boolean leadsDirectlyToReturn(LabelNode target) {
        AbstractInsnNode n = nextReal(target);
        return n != null && n.getOpcode() == Opcodes.RETURN;
    }

    public static FilterResult analyzeOverlayFilter(Class<?> owner, MethodNode mn, boolean isPre, boolean isProduction) {
        if (mn == null || mn.instructions == null || mn.instructions.size() == 0) {
            return FilterResult.WILDCARD;
        }
        boolean isStatic = (mn.access & Opcodes.ACC_STATIC) != 0;
        int maxLocals = Math.max(4, mn.maxLocals);
        Sym[] locals = new Sym[maxLocals];
        for (int i = 0; i < maxLocals; i++) locals[i] = Sym.UNKNOWN;
        if (isStatic) {
            locals[0] = Sym.EVENT;
        } else {
            locals[0] = Sym.THIS;
            if (maxLocals > 1) locals[1] = Sym.EVENT;
        }

        Sym[] stack = new Sym[32];
        int sp = 0;

        // Pending OR-chain matches that jump to a shared body label right after a RETURN
        List<Sym> orMatches = new ArrayList<>();
        LabelNode orBodyLabel = null;

        Set<ResourceLocation> allowedIds = new HashSet<>();
        Set<String> allowedPaths = new HashSet<>();
        boolean hasWhitelist = false;

        AbstractInsnNode insn = nextReal(mn.instructions.getFirst());
        int steps = 0;
        while (insn != null && steps < 96) {
            steps++;
            int op = insn.getOpcode();

            if (op == Opcodes.RETURN) {
                // Reached an unconditional return! If we had an OR-chain whose branches all jumped
                // to a single body label immediately after this RETURN, that's a proven whitelist!
                if (!orMatches.isEmpty() && orBodyLabel != null) {
                    for (Sym m : orMatches) {
                        if (m.matchId != null) allowedIds.add(m.matchId);
                        if (m.matchPath != null) allowedPaths.add(m.matchPath);
                        hasWhitelist = true;
                    }
                    return FilterResult.whitelist(allowedIds, allowedPaths);
                }
                return hasWhitelist ? FilterResult.whitelist(allowedIds, allowedPaths) : FilterResult.WILDCARD;
            }

            if (op == Opcodes.ALOAD || op == Opcodes.ILOAD) {
                int idx = ((VarInsnNode) insn).var;
                if (sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                stack[sp++] = (idx >= 0 && idx < locals.length) ? locals[idx] : Sym.UNKNOWN;
            } else if (op == Opcodes.ASTORE || op == Opcodes.ISTORE) {
                if (sp < 1) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                int idx = ((VarInsnNode) insn).var;
                Sym v = stack[--sp];
                if (idx >= 0 && idx < locals.length) locals[idx] = v;
            } else if (op == Opcodes.DUP) {
                if (sp < 1 || sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                stack[sp] = stack[sp - 1];
                sp++;
            } else if (op == Opcodes.POP) {
                if (sp < 1) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                sp--;
            } else if (op == Opcodes.ICONST_0) {
                if (sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                stack[sp++] = Sym.constant(Boolean.FALSE);
            } else if (op == Opcodes.ICONST_1) {
                if (sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                stack[sp++] = Sym.constant(Boolean.TRUE);
            } else if (op == Opcodes.LDC) {
                if (sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                Object cst = ((LdcInsnNode) insn).cst;
                stack[sp++] = Sym.constant(cst);
            } else if (op == Opcodes.GETSTATIC) {
                FieldInsnNode fin = (FieldInsnNode) insn;
                if (sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                Sym resolved = resolveStaticField(owner, fin.owner, fin.name, fin.desc);
                stack[sp++] = resolved;
            } else if (op == Opcodes.INSTANCEOF) {
                if (sp < 1) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                Sym top = stack[--sp];
                String desc = ((TypeInsnNode) insn).desc;
                if (top.kind == SymKind.EVENT && OVERLAY_PRE_OWNER.equals(desc)) {
                    stack[sp++] = Sym.IS_PRE;
                } else if (top.kind == SymKind.EVENT && OVERLAY_POST_OWNER.equals(desc)) {
                    stack[sp++] = Sym.IS_POST;
                } else {
                    stack[sp++] = Sym.UNKNOWN;
                }
            } else if (op == Opcodes.INVOKEVIRTUAL || op == Opcodes.INVOKEINTERFACE || op == Opcodes.INVOKESTATIC) {
                MethodInsnNode min = (MethodInsnNode) insn;
                Sym res = evalInvoke(min, stack, sp);
                if (res == null) {
                    // Unknown/potentially side-effecting call: stop analyzing and return what we proved.
                    return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                }
                int argCount = org.objectweb.asm.Type.getArgumentTypes(min.desc).length;
                int popCount = (op == Opcodes.INVOKESTATIC) ? argCount : (argCount + 1);
                if (sp < popCount) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                sp -= popCount;
                if (org.objectweb.asm.Type.getReturnType(min.desc) != org.objectweb.asm.Type.VOID_TYPE) {
                    if (sp >= stack.length) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                    stack[sp++] = res;
                }
            } else if (op == Opcodes.IFEQ || op == Opcodes.IFNE) {
                if (sp < 1) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                Sym cond = stack[--sp];
                LabelNode target = ((JumpInsnNode) insn).label;
                boolean targetIsReturn = leadsDirectlyToReturn(target);

                // Dead production check: FMLLoader.isProduction()
                if (cond.kind == SymKind.PROD_FLAG) {
                    if (op == Opcodes.IFEQ && targetIsReturn && !isProduction) {
                        return FilterResult.NONE;
                    }
                    if (op == Opcodes.IFNE && targetIsReturn && isProduction) {
                        return FilterResult.NONE;
                    }
                    if (op == Opcodes.IFNE && !isProduction) {
                        insn = nextReal(target);
                        continue;
                    }
                    if (op == Opcodes.IFEQ && isProduction) {
                        insn = nextReal(target);
                        continue;
                    }
                    // Continue along fall-through
                    insn = nextReal(insn.getNext());
                    continue;
                }

                // Opposite event subclass check
                if (cond.kind == SymKind.IS_EVENT_POST && isPre) {
                    if (op == Opcodes.IFEQ && targetIsReturn) return FilterResult.NONE;
                    return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                }
                if (cond.kind == SymKind.IS_EVENT_PRE && !isPre) {
                    if (op == Opcodes.IFEQ && targetIsReturn) return FilterResult.NONE;
                    return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                }

                // Pure overlay whitelist match
                if (cond.kind == SymKind.MATCH_TRUE) {
                    if (op == Opcodes.IFEQ && targetIsReturn) {
                        // if (!match) return; (or final clause of OR-chain: if (A) goto body; if (!B) goto ret; body:)
                        if (!orMatches.isEmpty()) {
                            if (orBodyLabel == null || nextReal(insn.getNext()) != nextReal(orBodyLabel)) {
                                return FilterResult.WILDCARD;
                            }
                            for (Sym m : orMatches) {
                                if (m.matchId != null) allowedIds.add(m.matchId);
                                if (m.matchPath != null) allowedPaths.add(m.matchPath);
                            }
                        }
                        if (cond.matchId != null) allowedIds.add(cond.matchId);
                        if (cond.matchPath != null) allowedPaths.add(cond.matchPath);
                        hasWhitelist = true;
                        return FilterResult.whitelist(allowedIds, allowedPaths);
                    }
                    if (op == Opcodes.IFNE && targetIsReturn) {
                        // Blacklist: if (match) return;
                        return FilterResult.WILDCARD;
                    }
                    if (op == Opcodes.IFNE && !targetIsReturn) {
                        // Chained OR: if (match) goto bodyLabel;
                        if (orBodyLabel == null) {
                            orBodyLabel = target;
                            orMatches.add(cond);
                        } else if (orBodyLabel == target) {
                            orMatches.add(cond);
                        } else {
                            return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                        }
                        insn = nextReal(insn.getNext());
                        continue;
                    }
                    if (op == Opcodes.IFEQ && !targetIsReturn) {
                        // Might be: if (!match) goto nextCheck; body; ... or single if (match) { body } return;
                        // Conservative: if we see a single IFEQ targeting a RETURN label that wasn't caught, we already handled it.
                        return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                    }
                }
                return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
            } else if (op == Opcodes.IF_ACMPEQ || op == Opcodes.IF_ACMPNE) {
                if (sp < 2) return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                Sym b = stack[--sp];
                Sym a = stack[--sp];
                Sym match = matchOverlayEquality(a, b);
                if (match == null) {
                    return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                }
                LabelNode target = ((JumpInsnNode) insn).label;
                boolean targetIsReturn = leadsDirectlyToReturn(target);
                if (op == Opcodes.IF_ACMPNE && targetIsReturn) {
                    // if (overlay != CONST) return; (or final clause of OR-chain)
                    if (!orMatches.isEmpty()) {
                        if (orBodyLabel == null || nextReal(insn.getNext()) != nextReal(orBodyLabel)) {
                            return FilterResult.WILDCARD;
                        }
                        for (Sym m : orMatches) {
                            if (m.matchId != null) allowedIds.add(m.matchId);
                            if (m.matchPath != null) allowedPaths.add(m.matchPath);
                        }
                    }
                    if (match.matchId != null) allowedIds.add(match.matchId);
                    if (match.matchPath != null) allowedPaths.add(match.matchPath);
                    hasWhitelist = true;
                    return FilterResult.whitelist(allowedIds, allowedPaths);
                }
                if (op == Opcodes.IF_ACMPEQ && targetIsReturn) {
                    // Blacklist: if (overlay == CONST) return;
                    return FilterResult.WILDCARD;
                }
                if (op == Opcodes.IF_ACMPEQ && !targetIsReturn) {
                    // Chained OR: if (overlay == A) goto body; if (overlay == B) goto body; return;
                    if (orBodyLabel == null) {
                        orBodyLabel = target;
                        orMatches.add(match);
                    } else if (orBodyLabel == target) {
                        orMatches.add(match);
                    } else {
                        return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                    }
                    insn = nextReal(insn.getNext());
                    continue;
                }
                return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
            } else if (op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC
                    || op == Opcodes.AASTORE || op == Opcodes.IASTORE || op == Opcodes.LASTORE
                    || op == Opcodes.FASTORE || op == Opcodes.DASTORE || op == Opcodes.BASTORE
                    || op == Opcodes.CASTORE || op == Opcodes.SASTORE
                    || op == Opcodes.NEW || op == Opcodes.NEWARRAY || op == Opcodes.ANEWARRAY
                    || op == Opcodes.MULTIANEWARRAY || op == Opcodes.ATHROW
                    || op == Opcodes.MONITORENTER || op == Opcodes.MONITOREXIT) {
                // Side effect before filter proven -> conservatively WILDCARD
                return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
            } else {
                // Any other opcode (e.g. CHECKCAST, GOTO, etc.)
                if (op == Opcodes.CHECKCAST) {
                    // Ignore safe cast
                } else {
                    return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
                }
            }

            insn = nextReal(insn.getNext());
        }
        return finalizeResult(hasWhitelist, allowedIds, allowedPaths);
    }

    private static FilterResult finalizeResult(boolean hasWhitelist, Set<ResourceLocation> ids, Set<String> paths) {
        return hasWhitelist ? FilterResult.whitelist(ids, paths) : FilterResult.WILDCARD;
    }

    private static Sym resolveStaticField(Class<?> currentOwner, String fieldOwner, String fieldName, String fieldDesc) {
        if (VANILLA_OVERLAY_OWNER.equals(fieldOwner) && fieldDesc.equals("L" + VANILLA_OVERLAY_OWNER + ";")) {
            try {
                VanillaGuiOverlay v = VanillaGuiOverlay.valueOf(fieldName);
                return Sym.constant(v);
            } catch (Throwable ignored) {
                return Sym.UNKNOWN;
            }
        }
        if (fieldDesc.equals("L" + RL_OWNER + ";")) {
            String ownerName = fieldOwner.replace('/', '.');
            Class<?> cls = (currentOwner != null && ownerName.equals(currentOwner.getName()))
                    ? currentOwner
                    : loadClass(currentOwner != null ? currentOwner.getClassLoader() : null, ownerName);
            if (cls != null) {
                try {
                    Field f = cls.getDeclaredField(fieldName);
                    int mods = f.getModifiers();
                    if (Modifier.isStatic(mods) && Modifier.isFinal(mods)) {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v instanceof ResourceLocation rl) {
                            return Sym.constant(rl);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return Sym.UNKNOWN;
    }

    private static Sym evalInvoke(MethodInsnNode min, Sym[] stack, int sp) {
        String owner = min.owner;
        String name = min.name;
        String desc = min.desc;

        if (FML_LOADER_OWNER.equals(owner) && "isProduction".equals(name) && "()Z".equals(desc)) {
            return Sym.PROD_FLAG;
        }
        if ((OVERLAY_EVENT_OWNER.equals(owner) || OVERLAY_PRE_OWNER.equals(owner) || OVERLAY_POST_OWNER.equals(owner))
                && "getOverlay".equals(name) && "()Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;".equals(desc)) {
            if (sp >= 1 && stack[sp - 1].kind == SymKind.EVENT) return Sym.OVERLAY;
            return null;
        }
        if (NAMED_OVERLAY_OWNER.equals(owner) && "id".equals(name) && "()Lnet/minecraft/resources/ResourceLocation;".equals(desc)) {
            if (sp >= 1 && stack[sp - 1].kind == SymKind.OVERLAY) return Sym.OVERLAY_ID;
            return null;
        }
        if (VANILLA_OVERLAY_OWNER.equals(owner) && "type".equals(name) && "()Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;".equals(desc)) {
            if (sp >= 1 && stack[sp - 1].kind == SymKind.CONST && stack[sp - 1].value instanceof VanillaGuiOverlay v) {
                return Sym.constant(v.type() != null ? v.type() : v);
            }
            return null;
        }
        if (VANILLA_OVERLAY_OWNER.equals(owner) && "id".equals(name) && "()Lnet/minecraft/resources/ResourceLocation;".equals(desc)) {
            if (sp >= 1 && stack[sp - 1].kind == SymKind.CONST && stack[sp - 1].value instanceof VanillaGuiOverlay v) {
                return Sym.constant(v.id());
            }
            return null;
        }
        if (RL_OWNER.equals(owner) && ("m_135815_".equals(name) || "getPath".equals(name)) && "()Ljava/lang/String;".equals(desc)) {
            if (sp >= 1 && stack[sp - 1].kind == SymKind.OVERLAY_ID) return Sym.OVERLAY_PATH;
            return null;
        }
        if ("equals".equals(name) && "(Ljava/lang/Object;)Z".equals(desc)
                && ("java/lang/Object".equals(owner) || RL_OWNER.equals(owner) || "java/lang/String".equals(owner) || NAMED_OVERLAY_OWNER.equals(owner))) {
            if (sp >= 2) {
                Sym match = matchOverlayEquality(stack[sp - 2], stack[sp - 1]);
                if (match != null) return match;
            }
            return null;
        }
        return null;
    }

    private static Sym matchOverlayEquality(Sym a, Sym b) {
        Sym m = matchDirected(a, b);
        return m != null ? m : matchDirected(b, a);
    }

    private static Sym matchDirected(Sym sym, Sym cst) {
        if (cst.kind != SymKind.CONST || cst.value == null) return null;
        if (sym.kind == SymKind.OVERLAY && cst.value instanceof NamedGuiOverlay ngo) {
            return Sym.matchId(ngo.id());
        }
        if (sym.kind == SymKind.OVERLAY && cst.value instanceof VanillaGuiOverlay v) {
            return Sym.matchId(v.id());
        }
        if (sym.kind == SymKind.OVERLAY_ID && cst.value instanceof ResourceLocation rl) {
            return Sym.matchId(rl);
        }
        if (sym.kind == SymKind.OVERLAY_PATH && cst.value instanceof String s) {
            return Sym.matchPath(s);
        }
        return null;
    }
}
