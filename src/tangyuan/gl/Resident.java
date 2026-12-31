package tangyuan.gl;

import java.nio.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.lwjgl.system.MemoryUtil;
import tangyuan.core.*;
import tangyuan.core.RenderPass.*;
import static org.lwjgl.opengl.GL43C.*;

/** Render-thread GL 4.3 backend. Geometry is append-only until a whole-arena orphan.
 * Instance offsets use baseInstance with divisor 1, including on GL 4.3.
 * Supports both rigid meshes (VERT=28, INSTANCE=76) and rigid-bone-palette skinned meshes
 * (RIGGED_VERT=28, RIGGED_INSTANCE=80, SSBO binding 7). */
public final class Resident implements ResourceBudget {
    private static final int VERT = 28, INSTANCE = 76, INSTANCE_UINTS = 19, CMD = 16, CULL_META = 32;
    private static final int HIZ_MIN_ITEMS = 64;
    private static final long HIZ_MIN_VERT_BYTES = 32768L * VERT;
    private static final int RIGGED_VERT = 28, RIGGED_INSTANCE = 80, BONE_SSBO_BINDING = 7;
    private static final int INITIAL_INST_SLOTS = 27594; // ~2 MiB / 76 B
    private static final int INITIAL_CMD_BYTES = 256 * 1024;
    private static final int INITIAL_RIGGED_INST_SLOTS = 26214; // ~2 MiB / 80 B
    private static final int INITIAL_RIGGED_CMD_BYTES = 256 * 1024;
    private static final int INITIAL_BONE_BYTES = 4 * 1024 * 1024;
    private static final AtomicInteger NEXT_ARENA_GEN = new AtomicInteger(1);
    private final Map<Long, Variant> programs = new HashMap<>();
    private final Set<Mesh> missingSeen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Consumer<String> warn, info;
    private final Variant.Stages stages;

    // Staging arena (zero-compile-dependency OffHeapArena pool with BufferUtils fallback)
    private final StagingArena staging = new StagingArena();

    // Rigid GL buffers
    private int vao, vaoFloatUv1, arena, instances, indirect, capacity, used, arenaGen;
    private int cullSrcInstances, cullMeta, cullSrcInstCapSlots, cullMetaCapSlots;
    private int instCapSlots, instCursorSlots;
    private int cmdCapBytes, cmdCursorBytes;
    private final GeometryBatch uploads = new GeometryBatch();
    private final StagingArena.Slot geometrySlot = staging.newSlot();
    private final StagingArena.Slot attributesSlot = staging.newSlot();
    private final StagingArena.Slot commandsSlot = staging.newSlot();
    private final StagingArena.Slot cullMetaSlot = staging.newSlot();

    // Rigged GL buffers (lazily initialized on first drawRigged)
    private int riggedVao, riggedVaoFloatUv1, riggedArena, riggedInstances, riggedIndirect, boneSsbo;
    private int riggedCapacity, riggedUsed, riggedArenaGen;
    private int riggedInstCapSlots, riggedInstCursorSlots;
    private int riggedCmdCapBytes, riggedCmdCursorBytes;
    private int boneCapBytes, boneCursorBytes, ssboOffsetAlignment;
    private final StagingArena.Slot riggedGeometrySlot = staging.newSlot();
    private final StagingArena.Slot riggedAttributesSlot = staging.newSlot();
    private final StagingArena.Slot riggedCommandsSlot = staging.newSlot();
    private final StagingArena.Slot boneSlot = staging.newSlot();

    Resident(Consumer<String> warn, Consumer<String> info, Variant.Stages stages) {
        this.warn = warn; this.info = info; this.stages = stages;
    }

    public Domain domain() { return Domain.GPU; }
    public long retainedBytes() { return (long) capacity + (long) riggedCapacity; }
    public long usedBytes() { return (long) used + (long) riggedUsed; }

    public long stagingBytes() {
        return staging.stagingBytes();
    }

    public boolean isStagingManaged() {
        return staging.isManaged();
    }

    public void releaseFrameStaging() {
        staging.releaseFrame();
    }

    public long vramBytes() {
        return (long) capacity
                + (long) instCapSlots * INSTANCE
                + (long) cullSrcInstCapSlots * INSTANCE
                + (long) cullMetaCapSlots * CULL_META
                + (long) cmdCapBytes
                + (long) riggedCapacity
                + (long) riggedInstCapSlots * RIGGED_INSTANCE
                + (long) riggedCmdCapBytes
                + (long) boneCapBytes;
    }

    public int variantCount() {
        return programs.size();
    }

    public long trimTo(long bytes) {
        long old = retainedBytes();
        if (old > bytes || bytes <= 0) close();
        return old - retainedBytes();
    }

    private void closeRigidBuffers() {
        if (vao != 0) {
            glDeleteVertexArrays(vao);
            if (vaoFloatUv1 != 0) glDeleteVertexArrays(vaoFloatUv1);
            glDeleteBuffers(arena);
            glDeleteBuffers(instances);
            glDeleteBuffers(indirect);
        }
        if (cullSrcInstances != 0) glDeleteBuffers(cullSrcInstances);
        if (cullMeta != 0) glDeleteBuffers(cullMeta);
        vao = vaoFloatUv1 = arena = instances = indirect = capacity = used = arenaGen = 0;
        cullSrcInstances = cullMeta = cullSrcInstCapSlots = cullMetaCapSlots = 0;
        instCapSlots = instCursorSlots = cmdCapBytes = cmdCursorBytes = 0;
        geometrySlot.clearAll();
        attributesSlot.clearAll();
        commandsSlot.clearAll();
        cullMetaSlot.clearAll();
    }

    private void closeRiggedBuffers() {
        if (riggedVao != 0) {
            glDeleteVertexArrays(riggedVao);
            if (riggedVaoFloatUv1 != 0) glDeleteVertexArrays(riggedVaoFloatUv1);
            glDeleteBuffers(riggedArena);
            glDeleteBuffers(riggedInstances);
            glDeleteBuffers(riggedIndirect);
            glDeleteBuffers(boneSsbo);
        }
        riggedVao = riggedVaoFloatUv1 = riggedArena = riggedInstances = riggedIndirect = boneSsbo = 0;
        riggedCapacity = riggedUsed = riggedArenaGen = 0;
        riggedInstCapSlots = riggedInstCursorSlots = riggedCmdCapBytes = riggedCmdCursorBytes = 0;
        boneCapBytes = boneCursorBytes = ssboOffsetAlignment = 0;
        riggedGeometrySlot.clearAll();
        riggedAttributesSlot.clearAll();
        riggedCommandsSlot.clearAll();
        boneSlot.clearAll();
    }

    public void close() {
        for (Variant v : programs.values()) if (v != null) v.close();
        programs.clear();
        missingSeen.clear();
        KineticGpuDispatcher.close();
        closeRigidBuffers();
        closeRiggedBuffers();
        staging.close();
    }

    private static int alignUp(int value, int align) {
        int rem = value % align;
        return rem == 0 ? value : (value + (align - rem));
    }

    private static int nextPow2AtLeast(int minVal) {
        int v = Math.max(1, minVal - 1);
        int h = Integer.highestOneBit(v);
        int p = h << 1;
        return p > 0 ? p : minVal;
    }

    private static void attr(int loc, int size, int type, boolean norm, int stride, int offset, boolean inst) {
        glEnableVertexAttribArray(loc);
        if (type == GL_SHORT) glVertexAttribIPointer(loc, size, type, stride, offset);
        else glVertexAttribPointer(loc, size, type, norm, stride, offset);
        if (inst) glVertexAttribDivisor(loc, 1);
    }

    private void bindVaoAttributes(boolean floatUv1) {
        glBindBuffer(GL_ARRAY_BUFFER, arena);
        attr(0, 3, GL_FLOAT, false, VERT, 0, false);
        attr(2, 2, GL_FLOAT, false, VERT, 12, false);
        attr(5, 3, GL_BYTE, true, VERT, 20, false);
        attr(10, 4, GL_UNSIGNED_BYTE, true, VERT, 24, false);
        glEnableVertexAttribArray(11);
        glVertexAttribIPointer(11, 1, GL_UNSIGNED_BYTE, VERT, 23);
        glVertexAttribDivisor(11, 0);
        glBindBuffer(GL_ARRAY_BUFFER, instances);
        attr(1, 4, GL_UNSIGNED_BYTE, true, INSTANCE, 64, true);
        if (floatUv1) {
            glEnableVertexAttribArray(3);
            glVertexAttribPointer(3, 2, GL_SHORT, false, INSTANCE, 68);
            glVertexAttribDivisor(3, 1);
        } else {
            attr(3, 2, GL_SHORT, false, INSTANCE, 68, true);
        }
        attr(4, 2, GL_SHORT, false, INSTANCE, 72, true);
        for (int i = 0; i < 4; i++) attr(6 + i, 4, GL_FLOAT, false, INSTANCE, i * 16, true);
    }

    private void bindRiggedVaoAttributes(boolean floatUv1) {
        glBindBuffer(GL_ARRAY_BUFFER, riggedArena);
        attr(0, 3, GL_FLOAT, false, RIGGED_VERT, 0, false);
        attr(2, 2, GL_FLOAT, false, RIGGED_VERT, 12, false);
        attr(5, 3, GL_BYTE, true, RIGGED_VERT, 20, false);
        glEnableVertexAttribArray(10);
        glVertexAttribIPointer(10, 1, GL_INT, RIGGED_VERT, 24);
        glVertexAttribDivisor(10, 0);

        glBindBuffer(GL_ARRAY_BUFFER, riggedInstances);
        for (int i = 0; i < 4; i++) attr(6 + i, 4, GL_FLOAT, false, RIGGED_INSTANCE, i * 16, true);
        attr(1, 4, GL_UNSIGNED_BYTE, true, RIGGED_INSTANCE, 64, true);
        if (floatUv1) {
            glEnableVertexAttribArray(3);
            glVertexAttribPointer(3, 2, GL_SHORT, false, RIGGED_INSTANCE, 68);
            glVertexAttribDivisor(3, 1);
        } else {
            attr(3, 2, GL_SHORT, false, RIGGED_INSTANCE, 68, true);
        }
        attr(4, 2, GL_SHORT, false, RIGGED_INSTANCE, 72, true);
        glEnableVertexAttribArray(11);
        glVertexAttribIPointer(11, 1, GL_INT, RIGGED_INSTANCE, 76);
        glVertexAttribDivisor(11, 1);
    }

    private void init(int bytes) {
        arena = glGenBuffers();
        instances = glGenBuffers();
        indirect = glGenBuffers();
        try {
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            glBufferData(GL_ARRAY_BUFFER, bytes, GL_STATIC_DRAW);
            if (glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) != bytes)
                throw new IllegalStateException("geometry allocation failed");
            capacity = bytes;
            arenaGen = NEXT_ARENA_GEN.getAndIncrement();
            instCapSlots = INITIAL_INST_SLOTS;
            instCursorSlots = 0;
            glBindBuffer(GL_ARRAY_BUFFER, instances);
            glBufferData(GL_ARRAY_BUFFER, (long) instCapSlots * INSTANCE, GL_STREAM_DRAW);
            cmdCapBytes = INITIAL_CMD_BYTES;
            cmdCursorBytes = 0;
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            glBufferData(GL_DRAW_INDIRECT_BUFFER, cmdCapBytes, GL_STREAM_DRAW);
            vao = glGenVertexArrays();
            glBindVertexArray(vao);
            bindVaoAttributes(false);
            vaoFloatUv1 = glGenVertexArrays();
            glBindVertexArray(vaoFloatUv1);
            bindVaoAttributes(true);
        } finally {
            glBindVertexArray(0);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
        }
    }

    private void initRigged(int bytes) {
        riggedArena = glGenBuffers();
        riggedInstances = glGenBuffers();
        riggedIndirect = glGenBuffers();
        boneSsbo = glGenBuffers();
        int align = glGetInteger(GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT);
        ssboOffsetAlignment = Math.max(64, align > 0 ? align : 256);
        try {
            glBindBuffer(GL_ARRAY_BUFFER, riggedArena);
            glBufferData(GL_ARRAY_BUFFER, bytes, GL_STATIC_DRAW);
            if (glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) != bytes)
                throw new IllegalStateException("rigged geometry allocation failed");
            riggedCapacity = bytes;
            riggedArenaGen = NEXT_ARENA_GEN.getAndIncrement();
            riggedInstCapSlots = INITIAL_RIGGED_INST_SLOTS;
            riggedInstCursorSlots = 0;
            glBindBuffer(GL_ARRAY_BUFFER, riggedInstances);
            glBufferData(GL_ARRAY_BUFFER, (long) riggedInstCapSlots * RIGGED_INSTANCE, GL_STREAM_DRAW);
            riggedCmdCapBytes = INITIAL_RIGGED_CMD_BYTES;
            riggedCmdCursorBytes = 0;
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, riggedIndirect);
            glBufferData(GL_DRAW_INDIRECT_BUFFER, riggedCmdCapBytes, GL_STREAM_DRAW);
            boneCapBytes = INITIAL_BONE_BYTES;
            boneCursorBytes = 0;
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, boneSsbo);
            glBufferData(GL_SHADER_STORAGE_BUFFER, boneCapBytes, GL_STREAM_DRAW);
            riggedVao = glGenVertexArrays();
            glBindVertexArray(riggedVao);
            bindRiggedVaoAttributes(false);
            riggedVaoFloatUv1 = glGenVertexArrays();
            glBindVertexArray(riggedVaoFloatUv1);
            bindRiggedVaoAttributes(true);
        } finally {
            glBindVertexArray(0);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
    }

    private static byte normal(float v) { return (byte) (Math.max(-1f, Math.min(1f, v)) * 127f); }

    private int store(Mesh mesh, Stats s) {
        if (mesh.glArenaGen == arenaGen) { s.hits++; return mesh.glFirstVertex; }
        int vc = mesh.vertexCount;
        int bytes = VERT * vc;
        ByteBuffer geometry = uploads.append(geometrySlot, used, bytes, s);
        for (int i = 0; i < vc; i++) {
            int j = i * 8;
            geometry.putFloat(mesh.attribute(j + 5)).putFloat(mesh.attribute(j + 6)).putFloat(mesh.attribute(j + 7))
                .putFloat(mesh.attribute(j + 3)).putFloat(mesh.attribute(j + 4))
                .put(normal(mesh.attribute(j))).put(normal(mesh.attribute(j + 1))).put(normal(mesh.attribute(j + 2))).put(mesh.vertexLightByte(i))
                .putInt(mesh.vertexColor(i));
        }
        int first = used / VERT;
        mesh.glArenaGen = arenaGen;
        mesh.glFirstVertex = first;
        used += bytes; s.geometryBytes += bytes; s.uploaded += bytes; s.loads++;
        return first;
    }

    private int storeRigged(Mesh mesh, Stats s) {
        if (mesh.glArenaGen == riggedArenaGen) { s.hits++; return mesh.glFirstVertex; }
        int vc = mesh.vertexCount;
        int bytes = RIGGED_VERT * vc;
        ByteBuffer riggedGeometry = uploads.append(riggedGeometrySlot, riggedUsed, bytes, s);
        for (int i = 0; i < vc; i++) {
            int j = i * 8;
            riggedGeometry.putFloat(mesh.attribute(j + 5)).putFloat(mesh.attribute(j + 6)).putFloat(mesh.attribute(j + 7))
                .putFloat(mesh.attribute(j + 3)).putFloat(mesh.attribute(j + 4))
                .put(normal(mesh.attribute(j))).put(normal(mesh.attribute(j + 1))).put(normal(mesh.attribute(j + 2))).put((byte) 0)
                .putInt(mesh.boneId(i));
        }
        int first = riggedUsed / RIGGED_VERT;
        mesh.glArenaGen = riggedArenaGen;
        mesh.glFirstVertex = first;
        riggedUsed += bytes; s.geometryBytes += bytes; s.uploaded += bytes; s.loads++;
        return first;
    }

    private static long programKey(int source, boolean transformNormal, boolean rigged) {
        return ((long) source << 2) | (transformNormal ? 1L : 0L) | (rigged ? 2L : 0L);
    }

    Variant variantFor(int source, boolean transformNormal) {
        return programs.get(programKey(source, transformNormal, false));
    }

    Variant variantFor(int source, boolean transformNormal, boolean rigged) {
        return programs.get(programKey(source, transformNormal, rigged));
    }

    Variant fastVariant(int source, boolean transformNormal) {
        return fastVariant(source, transformNormal, false);
    }

    Variant fastVariant(int source, boolean transformNormal, boolean rigged) {
        Variant v = programs.get(programKey(source, transformNormal, rigged));
        return (v != null && v.fastBindable()) ? v : null;
    }

    private Variant resolveVariant(int source, boolean transformNormal, boolean rigged, Stats s) {
        long key = programKey(source, transformNormal, rigged);
        if (!programs.containsKey(key)) {
            int count = glGetProgrami(source, GL_ATTACHED_SHADERS);
            try {
                Variant created = new Variant(source, stages, transformNormal, rigged);
                programs.put(key, created);
                info.accept("[Tangyuan] variant ready program=" + source + " attached=" + count +
                    " transformNormal=" + transformNormal + " rigged=" + rigged +
                    " floatUv1=" + created.floatUv1 +
                    " source=" + (created.borrowed ? "ShaderInstance" : "attached"));
            } catch (RuntimeException ex) {
                programs.put(key, null);
                warn.accept("[Tangyuan] CPU fallback program=" + source + " attached=" + count +
                    " transformNormal=" + transformNormal + " rigged=" + rigged + " reason=" + ex);
            }
        }
        Variant v = programs.get(key);
        if (v == null) s.shaderRejects++;
        return v;
    }

    int currentArenaGen() { return arenaGen; }
    int currentRiggedArenaGen() { return riggedArenaGen; }

    public boolean draw(int source, List<Part> items, int overlay, int bytes, Stats s) {
        return drawInternal(source, items, false, false, overlay, bytes, null, false, null, 0L, s);
    }

    public boolean draw(int source, List<Part> items, boolean transformNormal, int bytes, Stats s) {
        return drawInternal(source, items, transformNormal, true, 0, bytes, null, false, null, 0L, s);
    }

    public boolean draw(int source, List<Part> items, boolean transformNormal, int bytes, Variant.UniformSource uniforms, Stats s) {
        return drawInternal(source, items, transformNormal, true, 0, bytes, uniforms, false, null, 0L, s);
    }

    public boolean draw(int source, List<Part> items, boolean transformNormal, int bytes, Variant.UniformSource uniforms, boolean trustCallerState, Stats s) {
        return drawInternal(source, items, transformNormal, true, 0, bytes, uniforms, trustCallerState, null, 0L, s);
    }

    public boolean draw(int source, List<Part> items, boolean transformNormal, int bytes, Variant.UniformSource uniforms, boolean trustCallerState, org.joml.Matrix4f proj, Stats s) {
        return drawInternal(source, items, transformNormal, true, 0, bytes, uniforms, trustCallerState, proj, 0L, s);
    }

    public boolean draw(int source, List<Part> items, boolean transformNormal, int bytes, Variant.UniformSource uniforms, boolean trustCallerState, org.joml.Matrix4f proj, long flushEpoch, Stats s) {
        return drawInternal(source, items, transformNormal, true, 0, bytes, uniforms, trustCallerState, proj, flushEpoch, s);
    }

    private boolean drawInternal(int source, List<Part> items, boolean transformNormal, boolean usePartOverlay, int fallbackOverlay, int bytes, Variant.UniformSource uniforms, boolean trustCallerState, org.joml.Matrix4f proj, long flushEpoch, Stats s) {
        if (items.isEmpty() || bytes <= 0 || items.size() > 65536) { s.capacityRejects++; return false; }
        if (capacity != 0 && capacity != bytes) closeRigidBuffers();
        if (source == 0 || (!trustCallerState && glGetInteger(GL_CURRENT_PROGRAM) != source)) { s.stateRejects++; return false; }
        Variant v = resolveVariant(source, transformNormal, false, s);
        if (v == null) return false;
        long required = 0;
        for (int i = 0; i < items.size(); i++) required += (long) items.get(i).mesh.vertexCount * VERT;
        if (required > bytes) { s.capacityRejects++; return false; }
        boolean useHiZ = HiZPyramid.isReady() && proj != null
                && (items.size() >= HIZ_MIN_ITEMS || required >= HIZ_MIN_VERT_BYTES);
        int prevVAO = trustCallerState ? 0 : glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int prevArray = trustCallerState ? 0 : glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int prevCmd = trustCallerState ? 0 : glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevSsbo = (useHiZ && !trustCallerState) ? glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING) : 0;
        int prevProgram = source;
        try {
            if (vao == 0) init(bytes);
            glBindVertexArray(v.floatUv1 ? vaoFloatUv1 : vao);
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            if (used + required > capacity) {
                long missing = 0;
                missingSeen.clear();
                for (int i = 0; i < items.size(); i++) {
                    Mesh mesh = items.get(i).mesh;
                    if (mesh.glArenaGen != arenaGen && missingSeen.add(mesh)) missing += (long) mesh.vertexCount * VERT;
                }
                missingSeen.clear();
                if (used + missing > capacity) {
                    glBufferData(GL_ARRAY_BUFFER, capacity, GL_STATIC_DRAW);
                    arenaGen = NEXT_ARENA_GEN.getAndIncrement();
                    used = 0;
                }
            }
            int itemCount = items.size();
            boolean instOrphaned = false;
            if (itemCount > instCapSlots) {
                while (instCapSlots < itemCount) instCapSlots <<= 1;
                glBindBuffer(GL_ARRAY_BUFFER, instances);
                glBufferData(GL_ARRAY_BUFFER, (long) instCapSlots * INSTANCE, GL_STREAM_DRAW);
                instCursorSlots = 0;
                instOrphaned = true;
            } else if (instCursorSlots + itemCount > instCapSlots) {
                glBindBuffer(GL_ARRAY_BUFFER, instances);
                glBufferData(GL_ARRAY_BUFFER, (long) instCapSlots * INSTANCE, GL_STREAM_DRAW);
                instCursorSlots = 0;
                instOrphaned = true;
            }
            int baseInstSlot = instCursorSlots;

            if (useHiZ) {
                if (cullSrcInstances == 0) cullSrcInstances = glGenBuffers();
                if (instOrphaned || cullSrcInstCapSlots != instCapSlots) {
                    glBindBuffer(GL_SHADER_STORAGE_BUFFER, cullSrcInstances);
                    glBufferData(GL_SHADER_STORAGE_BUFFER, (long) instCapSlots * INSTANCE, GL_STREAM_DRAW);
                    cullSrcInstCapSlots = instCapSlots;
                }
                if (cullMeta == 0) cullMeta = glGenBuffers();
                if (instOrphaned || cullMetaCapSlots != instCapSlots) {
                    glBindBuffer(GL_SHADER_STORAGE_BUFFER, cullMeta);
                    glBufferData(GL_SHADER_STORAGE_BUFFER, (long) instCapSlots * CULL_META, GL_STREAM_DRAW);
                    cullMetaCapSlots = instCapSlots;
                }
            }

            ByteBuffer attributes = attributesSlot.reserve(itemCount * INSTANCE);
            ByteBuffer commands = commandsSlot.reserve(itemCount * CMD);
            ByteBuffer cullMetaBuf = useHiZ ? cullMetaSlot.reserve(itemCount * CULL_META) : null;
            long attrPtr = MemoryUtil.memAddress(attributes);
            long cmdPtr = MemoryUtil.memAddress(commands);
            long metaPtr = useHiZ ? MemoryUtil.memAddress(cullMetaBuf) : 0L;
            int last = -1, count = 0;
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            uploads.begin(required);
            try {
                for (int i = 0; i < itemCount; i++) {
                    Part p = items.get(i);
                    Mesh mesh = p.mesh;
                    int first = store(mesh, s);
                    p.writeMatrixToAddress(attrPtr);
                    MemoryUtil.memPutFloat(attrPtr + 12L, p.uOffset);
                    MemoryUtil.memPutFloat(attrPtr + 28L, p.vOffset);
                    int rgba = ((int) (p.r * 255f) & 0xFF)
                        | (((int) (p.g * 255f) & 0xFF) << 8)
                        | (((int) (p.b * 255f) & 0xFF) << 16)
                        | (((int) (p.a * 255f) & 0xFF) << 24);
                    MemoryUtil.memPutInt(attrPtr + 64L, rgba);
                    MemoryUtil.memPutInt(attrPtr + 68L, usePartOverlay ? p.overlay : fallbackOverlay);
                    MemoryUtil.memPutInt(attrPtr + 72L, p.light);
                    attrPtr += INSTANCE;
                    if (last == first) {
                        if (!useHiZ) {
                            long instCountAddr = cmdPtr - 12L;
                            MemoryUtil.memPutInt(instCountAddr, MemoryUtil.memGetInt(instCountAddr) + 1);
                        }
                    } else {
                        MemoryUtil.memPutInt(cmdPtr, mesh.vertexCount);
                        MemoryUtil.memPutInt(cmdPtr + 4L, useHiZ ? 0 : 1);
                        MemoryUtil.memPutInt(cmdPtr + 8L, first);
                        MemoryUtil.memPutInt(cmdPtr + 12L, baseInstSlot + i);
                        cmdPtr += CMD;
                        count++; last = first;
                    }
                    if (useHiZ) {
                        MemoryUtil.memPutFloat(metaPtr, mesh.minX);
                        MemoryUtil.memPutFloat(metaPtr + 4L, mesh.minY);
                        MemoryUtil.memPutFloat(metaPtr + 8L, mesh.minZ);
                        MemoryUtil.memPutInt(metaPtr + 12L, count - 1);
                        MemoryUtil.memPutFloat(metaPtr + 16L, mesh.maxX);
                        MemoryUtil.memPutFloat(metaPtr + 20L, mesh.maxY);
                        MemoryUtil.memPutFloat(metaPtr + 24L, mesh.maxZ);
                        MemoryUtil.memPutInt(metaPtr + 28L, 0);
                        metaPtr += CULL_META;
                    }
                }
                uploads.flush(s);
            } catch (RuntimeException | Error failure) {
                // A mesh may have been stamped before its page reached GL.
                arenaGen = NEXT_ARENA_GEN.getAndIncrement();
                used = 0;
                throw failure;
            }
            attributes.position(itemCount * INSTANCE).flip();
            int cmdBytes = count * CMD;
            commands.position(cmdBytes).flip();
            if (useHiZ) {
                cullMetaBuf.position(itemCount * CULL_META).flip();
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, cullSrcInstances);
                glBufferSubData(GL_SHADER_STORAGE_BUFFER, (long) baseInstSlot * INSTANCE, attributes);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, cullMeta);
                glBufferSubData(GL_SHADER_STORAGE_BUFFER, (long) baseInstSlot * CULL_META, cullMetaBuf);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
            } else {
                glBindBuffer(GL_ARRAY_BUFFER, instances);
                glBufferSubData(GL_ARRAY_BUFFER, (long) baseInstSlot * INSTANCE, attributes);
            }
            instCursorSlots = baseInstSlot + itemCount;

            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            if (cmdBytes > cmdCapBytes) {
                cmdCapBytes = nextPow2AtLeast(cmdBytes);
                glBufferData(GL_DRAW_INDIRECT_BUFFER, cmdCapBytes, GL_STREAM_DRAW);
                cmdCursorBytes = 0;
            } else if (cmdCursorBytes + cmdBytes > cmdCapBytes) {
                glBufferData(GL_DRAW_INDIRECT_BUFFER, cmdCapBytes, GL_STREAM_DRAW);
                cmdCursorBytes = 0;
            }
            int cmdOffset = cmdCursorBytes;
            glBufferSubData(GL_DRAW_INDIRECT_BUFFER, cmdOffset, commands);
            cmdCursorBytes = cmdOffset + cmdBytes;

            if (useHiZ) {
                boolean culled = HiZPyramid.cullRigidIndirect(
                        cullSrcInstances, instances, indirect, cullMeta,
                        itemCount, baseInstSlot, cmdOffset / CMD, proj, trustCallerState
                );
                if (!culled) {
                    glBindBuffer(GL_ARRAY_BUFFER, instances);
                    glBufferSubData(GL_ARRAY_BUFFER, (long) baseInstSlot * INSTANCE, attributes);
                    long cPtr = MemoryUtil.memAddress(commands);
                    int prevFirst = -1;
                    long activeCountAddr = 0L;
                    for (int i = 0; i < itemCount; i++) {
                        int first = items.get(i).mesh.glFirstVertex;
                        if (first == prevFirst) {
                            MemoryUtil.memPutInt(activeCountAddr, MemoryUtil.memGetInt(activeCountAddr) + 1);
                        } else {
                            activeCountAddr = cPtr + 4L;
                            MemoryUtil.memPutInt(activeCountAddr, 1);
                            cPtr += CMD;
                            prevFirst = first;
                        }
                    }
                    glBufferSubData(GL_DRAW_INDIRECT_BUFFER, cmdOffset, commands);
                }
            }

            v.bind(uniforms, flushEpoch);
            glMultiDrawArraysIndirect(GL_TRIANGLES, cmdOffset, count, CMD);
            if (v.borrowed) s.binaryDraws++;
            s.draws++; s.gpuDraws++; s.instances += itemCount; s.commands += count;
            s.instanceBytes += attributes.remaining(); s.commandBytes += commands.remaining();
            s.uploaded += attributes.remaining() + commands.remaining() + (useHiZ ? cullMetaBuf.remaining() : 0);
            return true;
        } finally {
            if (trustCallerState) {
                glBindBuffer(GL_ARRAY_BUFFER, 0);
                glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
            } else {
                glUseProgram(prevProgram); glBindVertexArray(prevVAO);
                glBindBuffer(GL_ARRAY_BUFFER, prevArray); glBindBuffer(GL_DRAW_INDIRECT_BUFFER, prevCmd);
            }
        }
    }

    public boolean drawRigged(int source, List<Part> items, boolean transformNormal, int bytes,
                              Variant.UniformSource uniforms, boolean trustCallerState, Stats s) {
        return drawRigged(source, items, transformNormal, bytes, uniforms, trustCallerState, 0L, s);
    }

    public boolean drawKinetic(int source, List<KineticSubmission> items, boolean transformNormal, int bytes,
                               Variant.UniformSource uniforms, boolean trustCallerState, long flushEpoch, Stats s) {
        if (items.isEmpty() || bytes <= 0) { s.capacityRejects++; return false; }
        if (capacity != 0 && capacity != bytes) closeRigidBuffers();
        if (source == 0 || (!trustCallerState && glGetInteger(GL_CURRENT_PROGRAM) != source)) { s.stateRejects++; return false; }
        Variant v = resolveVariant(source, transformNormal, false, s);
        if (v == null || !KineticGpuDispatcher.ensureProgram()) return false;
        int itemCount = items.size();
        long required = 0L;
        int totalInstances = 0;
        for (int i = 0; i < itemCount; i++) {
            KineticSubmission ks = items.get(i);
            required += (long) ks.mesh.vertexCount * VERT;
            totalInstances += ks.group.instanceCount();
        }
        if (totalInstances <= 0) return true;
        if (required > bytes) { s.capacityRejects++; return false; }
        int prevVAO = trustCallerState ? 0 : glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int prevArray = trustCallerState ? 0 : glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int prevCmd = trustCallerState ? 0 : glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int prevSsbo0 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        int prevSsbo1 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 1);
        int prevSsbo2 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 2);
        int prevProgram = source;
        try {
            if (vao == 0) init(bytes);
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            if (used + required > capacity) {
                long missing = 0;
                missingSeen.clear();
                for (int i = 0; i < itemCount; i++) {
                    Mesh mesh = items.get(i).mesh;
                    if (mesh.glArenaGen != arenaGen && missingSeen.add(mesh)) missing += (long) mesh.vertexCount * VERT;
                }
                missingSeen.clear();
                if (used + missing > capacity) {
                    glBufferData(GL_ARRAY_BUFFER, capacity, GL_STATIC_DRAW);
                    arenaGen = NEXT_ARENA_GEN.getAndIncrement();
                    used = 0;
                }
            }
            if (totalInstances > instCapSlots) {
                while (instCapSlots < totalInstances) instCapSlots <<= 1;
                glBindBuffer(GL_ARRAY_BUFFER, instances);
                glBufferData(GL_ARRAY_BUFFER, (long) instCapSlots * INSTANCE, GL_STREAM_DRAW);
                instCursorSlots = 0;
            } else if (instCursorSlots + totalInstances > instCapSlots) {
                glBindBuffer(GL_ARRAY_BUFFER, instances);
                glBufferData(GL_ARRAY_BUFFER, (long) instCapSlots * INSTANCE, GL_STREAM_DRAW);
                instCursorSlots = 0;
            }
            int baseInstSlot = instCursorSlots;

            int cmdBytes = itemCount * CMD;
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            if (cmdBytes > cmdCapBytes) {
                cmdCapBytes = nextPow2AtLeast(cmdBytes);
                glBufferData(GL_DRAW_INDIRECT_BUFFER, cmdCapBytes, GL_STREAM_DRAW);
                cmdCursorBytes = 0;
            } else if (cmdCursorBytes + cmdBytes > cmdCapBytes) {
                glBufferData(GL_DRAW_INDIRECT_BUFFER, cmdCapBytes, GL_STREAM_DRAW);
                cmdCursorBytes = 0;
            }
            int cmdOffset = cmdCursorBytes;
            int baseCmdIdx = cmdOffset / CMD;

            ByteBuffer commands = commandsSlot.reserve(cmdBytes);
            long cmdPtr = MemoryUtil.memAddress(commands);
            int curInstSlot = baseInstSlot;
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            uploads.begin(required);
            try {
                for (int i = 0; i < itemCount; i++) {
                    KineticSubmission ks = items.get(i);
                    int first = store(ks.mesh, s);
                    MemoryUtil.memPutInt(cmdPtr, ks.mesh.vertexCount);
                    MemoryUtil.memPutInt(cmdPtr + 4L, 0);
                    MemoryUtil.memPutInt(cmdPtr + 8L, first);
                    MemoryUtil.memPutInt(cmdPtr + 12L, curInstSlot);
                    cmdPtr += CMD;
                    curInstSlot += ks.group.instanceCount();
                }
                uploads.flush(s);
            } catch (RuntimeException | Error failure) {
                arenaGen = NEXT_ARENA_GEN.getAndIncrement();
                used = 0;
                throw failure;
            }
            commands.position(cmdBytes).flip();
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            glBufferSubData(GL_DRAW_INDIRECT_BUFFER, cmdOffset, commands);
            cmdCursorBytes = cmdOffset + cmdBytes;
            instCursorSlots = baseInstSlot + totalInstances;

            KineticGpuDispatcher.sweepClosed();
            curInstSlot = baseInstSlot;
            for (int i = 0; i < itemCount; i++) {
                KineticSubmission ks = items.get(i);
                int srcSsbo = KineticGpuDispatcher.uploadAndBindGroup(ks.group, s);
                KineticGpuDispatcher.dispatchItem(ks, srcSsbo, instances, indirect, curInstSlot, baseCmdIdx + i, INSTANCE_UINTS);
                curInstSlot += ks.group.instanceCount();
            }
            KineticGpuDispatcher.barrier();

            glBindVertexArray(v.floatUv1 ? vaoFloatUv1 : vao);
            v.bind(uniforms, flushEpoch);
            glMultiDrawArraysIndirect(GL_TRIANGLES, cmdOffset, itemCount, CMD);
            if (v.borrowed) s.binaryDraws++;
            s.draws++; s.gpuDraws++; s.instances += totalInstances; s.commands += itemCount;
            s.commandBytes += cmdBytes;
            s.uploaded += cmdBytes;
            return true;
        } finally {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, prevSsbo0);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, prevSsbo1);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, prevSsbo2);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
            if (trustCallerState) {
                glBindBuffer(GL_ARRAY_BUFFER, 0);
                glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
            } else {
                glUseProgram(prevProgram); glBindVertexArray(prevVAO);
                glBindBuffer(GL_ARRAY_BUFFER, prevArray); glBindBuffer(GL_DRAW_INDIRECT_BUFFER, prevCmd);
            }
        }
    }

    public boolean drawRigged(int source, List<Part> items, boolean transformNormal, int bytes,
                              Variant.UniformSource uniforms, boolean trustCallerState, long flushEpoch, Stats s) {
        if (items.isEmpty() || bytes <= 0 || items.size() > 65536) { s.capacityRejects++; return false; }
        if (riggedCapacity != 0 && riggedCapacity != bytes) closeRiggedBuffers();
        if (source == 0 || (!trustCallerState && glGetInteger(GL_CURRENT_PROGRAM) != source)) { s.stateRejects++; return false; }
        Variant v = resolveVariant(source, transformNormal, true, s);
        if (v == null) return false;
        long required = 0;
        long totalBoneMats = 0;
        for (int i = 0; i < items.size(); i++) {
            Part p = items.get(i);
            required += (long) p.mesh.vertexCount * RIGGED_VERT;
            totalBoneMats += p.boneCount;
        }
        if (required > bytes || totalBoneMats <= 0 || totalBoneMats > (Integer.MAX_VALUE / 64)) {
            s.capacityRejects++;
            return false;
        }
        int prevVAO = trustCallerState ? 0 : glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int prevArray = trustCallerState ? 0 : glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int prevCmd = trustCallerState ? 0 : glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevSsbo = trustCallerState ? 0 : glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int prevSsbo7 = trustCallerState ? 0 : glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, BONE_SSBO_BINDING);
        int prevProgram = source;
        try {
            if (riggedVao == 0) initRigged(bytes);
            glBindVertexArray(v.floatUv1 ? riggedVaoFloatUv1 : riggedVao);
            glBindBuffer(GL_ARRAY_BUFFER, riggedArena);
            if (riggedUsed + required > riggedCapacity) {
                long missing = 0;
                missingSeen.clear();
                for (int i = 0; i < items.size(); i++) {
                    Mesh mesh = items.get(i).mesh;
                    if (mesh.glArenaGen != riggedArenaGen && missingSeen.add(mesh)) {
                        missing += (long) mesh.vertexCount * RIGGED_VERT;
                    }
                }
                missingSeen.clear();
                if (riggedUsed + missing > riggedCapacity) {
                    glBufferData(GL_ARRAY_BUFFER, riggedCapacity, GL_STATIC_DRAW);
                    riggedArenaGen = NEXT_ARENA_GEN.getAndIncrement();
                    riggedUsed = 0;
                }
            }
            int itemCount = items.size();
            if (itemCount > riggedInstCapSlots) {
                while (riggedInstCapSlots < itemCount) riggedInstCapSlots <<= 1;
                glBindBuffer(GL_ARRAY_BUFFER, riggedInstances);
                glBufferData(GL_ARRAY_BUFFER, (long) riggedInstCapSlots * RIGGED_INSTANCE, GL_STREAM_DRAW);
                riggedInstCursorSlots = 0;
            } else if (riggedInstCursorSlots + itemCount > riggedInstCapSlots) {
                glBindBuffer(GL_ARRAY_BUFFER, riggedInstances);
                glBufferData(GL_ARRAY_BUFFER, (long) riggedInstCapSlots * RIGGED_INSTANCE, GL_STREAM_DRAW);
                riggedInstCursorSlots = 0;
            }
            int baseInstSlot = riggedInstCursorSlots;

            int boneBytes = (int) totalBoneMats * 64;
            ByteBuffer boneBuffer = boneSlot.reserve(boneBytes);
            FloatBuffer boneFloats = boneBuffer.asFloatBuffer();
            ByteBuffer riggedAttributes = riggedAttributesSlot.reserve(itemCount * RIGGED_INSTANCE);
            ByteBuffer riggedCommands = riggedCommandsSlot.reserve(itemCount * CMD);

            long attrPtr = MemoryUtil.memAddress(riggedAttributes);
            long cmdPtr = MemoryUtil.memAddress(riggedCommands);
            int boneMatBase = 0;
            int last = -1, count = 0;

            glBindBuffer(GL_ARRAY_BUFFER, riggedArena);
            uploads.begin(required);
            try {
                for (int i = 0; i < itemCount; i++) {
                    Part p = items.get(i);
                    int first = storeRigged(p.mesh, s);
                    p.writeMatrixToAddress(attrPtr);
                    MemoryUtil.memPutFloat(attrPtr + 12L, p.uOffset);
                    MemoryUtil.memPutFloat(attrPtr + 28L, p.vOffset);
                    int rgba = ((int) (p.r * 255f) & 0xFF)
                        | (((int) (p.g * 255f) & 0xFF) << 8)
                        | (((int) (p.b * 255f) & 0xFF) << 16)
                        | (((int) (p.a * 255f) & 0xFF) << 24);
                    MemoryUtil.memPutInt(attrPtr + 64L, rgba);
                    MemoryUtil.memPutInt(attrPtr + 68L, p.overlay);
                    MemoryUtil.memPutInt(attrPtr + 72L, p.light);
                    MemoryUtil.memPutInt(attrPtr + 76L, boneMatBase);
                    attrPtr += RIGGED_INSTANCE;

                    boneFloats.put(p.boneStorage, p.boneFloatOffset, p.boneCount * 16);
                    boneMatBase += p.boneCount;

                    if (last == first) {
                        long instCountAddr = cmdPtr - 12L;
                        MemoryUtil.memPutInt(instCountAddr, MemoryUtil.memGetInt(instCountAddr) + 1);
                    } else {
                        MemoryUtil.memPutInt(cmdPtr, p.mesh.vertexCount);
                        MemoryUtil.memPutInt(cmdPtr + 4L, 1);
                        MemoryUtil.memPutInt(cmdPtr + 8L, first);
                        MemoryUtil.memPutInt(cmdPtr + 12L, baseInstSlot + i);
                        cmdPtr += CMD;
                        count++; last = first;
                    }
                }
                uploads.flush(s);
            } catch (RuntimeException | Error failure) {
                // A mesh may have been stamped before its page reached GL.
                riggedArenaGen = NEXT_ARENA_GEN.getAndIncrement();
                riggedUsed = 0;
                throw failure;
            }
            boneBuffer.position(boneBytes).flip();
            riggedAttributes.position(itemCount * RIGGED_INSTANCE).flip();
            int cmdBytes = count * CMD;
            riggedCommands.position(cmdBytes).flip();

            glBindBuffer(GL_SHADER_STORAGE_BUFFER, boneSsbo);
            int alignedOff = alignUp(boneCursorBytes, ssboOffsetAlignment);
            if (boneBytes > boneCapBytes) {
                boneCapBytes = alignUp(nextPow2AtLeast(boneBytes), ssboOffsetAlignment);
                glBufferData(GL_SHADER_STORAGE_BUFFER, boneCapBytes, GL_STREAM_DRAW);
                alignedOff = 0;
            } else if (alignedOff + boneBytes > boneCapBytes) {
                glBufferData(GL_SHADER_STORAGE_BUFFER, boneCapBytes, GL_STREAM_DRAW);
                alignedOff = 0;
            }
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, alignedOff, boneBuffer);
            boneCursorBytes = alignedOff + boneBytes;
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER, BONE_SSBO_BINDING, boneSsbo, alignedOff, boneBytes);

            glBindBuffer(GL_ARRAY_BUFFER, riggedInstances);
            glBufferSubData(GL_ARRAY_BUFFER, (long) baseInstSlot * RIGGED_INSTANCE, riggedAttributes);
            riggedInstCursorSlots = baseInstSlot + itemCount;

            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, riggedIndirect);
            if (cmdBytes > riggedCmdCapBytes) {
                riggedCmdCapBytes = nextPow2AtLeast(cmdBytes);
                glBufferData(GL_DRAW_INDIRECT_BUFFER, riggedCmdCapBytes, GL_STREAM_DRAW);
                riggedCmdCursorBytes = 0;
            } else if (riggedCmdCursorBytes + cmdBytes > riggedCmdCapBytes) {
                glBufferData(GL_DRAW_INDIRECT_BUFFER, riggedCmdCapBytes, GL_STREAM_DRAW);
                riggedCmdCursorBytes = 0;
            }
            int cmdOffset = riggedCmdCursorBytes;
            glBufferSubData(GL_DRAW_INDIRECT_BUFFER, cmdOffset, riggedCommands);
            riggedCmdCursorBytes = cmdOffset + cmdBytes;

            v.bind(uniforms, flushEpoch);
            glMultiDrawArraysIndirect(GL_TRIANGLES, cmdOffset, count, CMD);
            if (v.borrowed) s.binaryDraws++;
            s.draws++; s.gpuDraws++; s.instances += itemCount; s.commands += count;
            s.instanceBytes += riggedAttributes.remaining(); s.commandBytes += riggedCommands.remaining();
            s.uploaded += riggedAttributes.remaining() + riggedCommands.remaining() + boneBuffer.remaining();
            return true;
        } finally {
            if (trustCallerState) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BONE_SSBO_BINDING, 0);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
                glBindBuffer(GL_ARRAY_BUFFER, 0);
                glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
            } else {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BONE_SSBO_BINDING, prevSsbo7);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
                glUseProgram(prevProgram); glBindVertexArray(prevVAO);
                glBindBuffer(GL_ARRAY_BUFFER, prevArray); glBindBuffer(GL_DRAW_INDIRECT_BUFFER, prevCmd);
            }
        }
    }
}
