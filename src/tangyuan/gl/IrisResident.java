package tangyuan.gl;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;
import tangyuan.core.Mesh;
import tangyuan.core.RenderPass;
import tangyuan.core.ResourceBudget;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Dedicated GL 4.3 hardware-instanced MDI geometry arena for Oculus / Iris shaderpacks.
 * Lazily allocated ONLY while a shaderpack is active and released when shaders are turned off,
 * keeping zero VRAM/CPU overhead for non-shader rendering.
 *
 * Rigid layout:
 * - Vertex (40B): pos(12) + uv0(8) + normal(4) + at_tangent(4) + mc_midTexCoord(8) + vertColor(4)
 * - Instance (84B): tyPose(64) + color(4) + uv1(4) + uv2(4) + iris_Entity(6) + pad(2)
 *
 * Rigged layout:
 * - Vertex (40B): rigid(36) + tyBoneId(4)
 * - Instance (88B): rigid(84) + tyBoneBase(4)
 * - Bone SSBO (binding 7): mat4[]
 */
final class IrisResident implements ResourceBudget {
    static final int VERT = 40;
    static final int INSTANCE = 84;
    static final int INSTANCE_UINTS = INSTANCE / 4; // 21 uints
    static final int RIGGED_VERT = 40;
    static final int RIGGED_INSTANCE = 88;
    private static final int CMD = 16;
    private static final int CULL_META = 32;
    private static final int HIZ_MIN_ITEMS = 8;
    private static final long HIZ_MIN_VERT_BYTES = 16384L;
    private static final int BONE_SSBO_BINDING = 7;

    private static final int INITIAL_INST_SLOTS = 24966; // ~2 MiB / 84 B
    private static final int INITIAL_CMD_BYTES = 256 * 1024;
    private static final int INITIAL_RIGGED_INST_SLOTS = 23831; // ~2 MiB / 88 B
    private static final int INITIAL_RIGGED_CMD_BYTES = 256 * 1024;
    private static final int INITIAL_BONE_BYTES = 4 * 1024 * 1024;

    private static final AtomicInteger NEXT_ARENA_GEN = new AtomicInteger(1);

    private final Map<Long, IrisVariant> programs = new HashMap<>();
    private final Set<Mesh> missingSeen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Consumer<String> warn, info;
    private final Variant.Stages stages;
    private final StagingArena staging = new StagingArena();

    // Rigid GL resources (8 VAOs indexed by (floatUv1 ? 1 : 0) | (floatUv2 ? 2 : 0) | (hasVertLight ? 4 : 0))
    private final int[] vaos = new int[8];
    private int arena, instances, indirect, capacity, used, arenaGen;
    private int instCapSlots, instCursorSlots;
    private int cmdCapBytes, cmdCursorBytes;
    private int cullSrcInstances, cullSrcInstCapSlots;
    private int cullMeta, cullMetaCapSlots;
    private final GeometryBatch uploads = new GeometryBatch();
    private final StagingArena.Slot geometrySlot = staging.newSlot();
    private final StagingArena.Slot attributesSlot = staging.newSlot();
    private final StagingArena.Slot commandsSlot = staging.newSlot();
    private final StagingArena.Slot cullMetaSlot = staging.newSlot();

    // Rigged GL resources (lazy)
    private final int[] riggedVaos = new int[4];
    private int riggedArena, riggedInstances, riggedIndirect, boneSsbo;
    private int riggedCapacity, riggedUsed, riggedArenaGen;
    private int riggedInstCapSlots, riggedInstCursorSlots;
    private int riggedCmdCapBytes, riggedCmdCursorBytes;
    private int boneCapBytes, boneCursorBytes, ssboOffsetAlignment;
    private final StagingArena.Slot riggedGeometrySlot = staging.newSlot();
    private final StagingArena.Slot riggedAttributesSlot = staging.newSlot();
    private final StagingArena.Slot riggedCommandsSlot = staging.newSlot();
    private final StagingArena.Slot boneSlot = staging.newSlot();

    IrisResident(Consumer<String> warn, Consumer<String> info, Variant.Stages stages) {
        this.warn = warn;
        this.info = info;
        this.stages = stages;
    }

    @Override
    public Domain domain() {
        return Domain.GPU;
    }

    @Override
    public long retainedBytes() {
        return (long) capacity + (long) riggedCapacity;
    }

    public long usedBytes() {
        return (long) used + (long) riggedUsed;
    }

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
                + (long) cmdCapBytes
                + (long) cullSrcInstCapSlots * INSTANCE
                + (long) cullMetaCapSlots * CULL_META
                + (long) riggedCapacity
                + (long) riggedInstCapSlots * RIGGED_INSTANCE
                + (long) riggedCmdCapBytes
                + (long) boneCapBytes;
    }

    public int variantCount() {
        int live = 0;
        for (IrisVariant v : programs.values()) {
            if (v != null) live++;
        }
        return live;
    }

    @Override
    public long trimTo(long bytes) {
        long old = retainedBytes();
        if (old > bytes || bytes <= 0) close();
        return old - retainedBytes();
    }

    private void closeRigidBuffers() {
        for (int i = 0; i < vaos.length; i++) {
            if (vaos[i] != 0) {
                glDeleteVertexArrays(vaos[i]);
                vaos[i] = 0;
            }
        }
        if (arena != 0) glDeleteBuffers(arena);
        if (instances != 0) glDeleteBuffers(instances);
        if (indirect != 0) glDeleteBuffers(indirect);
        if (cullSrcInstances != 0) glDeleteBuffers(cullSrcInstances);
        if (cullMeta != 0) glDeleteBuffers(cullMeta);
        arena = instances = indirect = capacity = used = arenaGen = 0;
        instCapSlots = instCursorSlots = cmdCapBytes = cmdCursorBytes = 0;
        cullSrcInstances = cullSrcInstCapSlots = cullMeta = cullMetaCapSlots = 0;
        geometrySlot.clearAll();
        attributesSlot.clearAll();
        commandsSlot.clearAll();
        cullMetaSlot.clearAll();
    }

    private void closeRiggedBuffers() {
        for (int i = 0; i < riggedVaos.length; i++) {
            if (riggedVaos[i] != 0) {
                glDeleteVertexArrays(riggedVaos[i]);
                riggedVaos[i] = 0;
            }
        }
        if (riggedArena != 0) glDeleteBuffers(riggedArena);
        if (riggedInstances != 0) glDeleteBuffers(riggedInstances);
        if (riggedIndirect != 0) glDeleteBuffers(riggedIndirect);
        if (boneSsbo != 0) glDeleteBuffers(boneSsbo);
        riggedArena = riggedInstances = riggedIndirect = boneSsbo = 0;
        riggedCapacity = riggedUsed = riggedArenaGen = 0;
        riggedInstCapSlots = riggedInstCursorSlots = riggedCmdCapBytes = riggedCmdCursorBytes = 0;
        boneCapBytes = boneCursorBytes = ssboOffsetAlignment = 0;
        riggedGeometrySlot.clearAll();
        riggedAttributesSlot.clearAll();
        riggedCommandsSlot.clearAll();
        boneSlot.clearAll();
    }

    public void close() {
        for (IrisVariant v : programs.values()) {
            if (v != null) v.close();
        }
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

    private static byte normalByte(float v) {
        return (byte) (Math.max(-1f, Math.min(1f, v)) * 127f);
    }

    private static void bindRigidVaoAttrs(int arenaBuf, int instBuf, boolean floatUv1, boolean floatUv2, boolean hasVertLight) {
        glBindBuffer(GL_ARRAY_BUFFER, arenaBuf);
        // 0: iris_Position (vec3)
        glEnableVertexAttribArray(IrisVariant.SLOT_POS);
        glVertexAttribPointer(IrisVariant.SLOT_POS, 3, GL_FLOAT, false, VERT, 0);
        // 2: iris_UV0 (vec2)
        glEnableVertexAttribArray(IrisVariant.SLOT_UV0);
        glVertexAttribPointer(IrisVariant.SLOT_UV0, 2, GL_FLOAT, false, VERT, 12);
        // 5: iris_Normal (vec3 normalized byte)
        glEnableVertexAttribArray(IrisVariant.SLOT_NORMAL);
        glVertexAttribPointer(IrisVariant.SLOT_NORMAL, 3, GL_BYTE, true, VERT, 20);
        // 10: at_tangent (vec4 normalized byte = NormI8)
        glEnableVertexAttribArray(IrisVariant.SLOT_TANGENT);
        glVertexAttribPointer(IrisVariant.SLOT_TANGENT, 4, GL_BYTE, true, VERT, 24);
        // 11: mc_midTexCoord (vec2 float; GL auto-pads zw=(0,1) for vec4 shader inputs)
        glEnableVertexAttribArray(IrisVariant.SLOT_MID_TEX);
        glVertexAttribPointer(IrisVariant.SLOT_MID_TEX, 2, GL_FLOAT, false, VERT, 28);
        // 13: tyVertLight (packed 8-bit lightmap in padding byte 23) OR disabled at_midBlock
        if (hasVertLight) {
            glEnableVertexAttribArray(IrisVariant.SLOT_VERT_LIGHT);
            glVertexAttribIPointer(IrisVariant.SLOT_VERT_LIGHT, 1, GL_UNSIGNED_BYTE, VERT, 23);
            glVertexAttribDivisor(IrisVariant.SLOT_VERT_LIGHT, 0);
        } else {
            glDisableVertexAttribArray(IrisVariant.SLOT_MID_BLOCK);
        }
        // 14: tyVertColor (vec4 normalized ubyte, rigid-only)
        glEnableVertexAttribArray(IrisVariant.SLOT_VERT_COLOR);
        glVertexAttribPointer(IrisVariant.SLOT_VERT_COLOR, 4, GL_UNSIGNED_BYTE, true, VERT, 36);
        glVertexAttribDivisor(IrisVariant.SLOT_VERT_COLOR, 0);

        glBindBuffer(GL_ARRAY_BUFFER, instBuf);
        // 6..9: tyPose (mat4)
        for (int i = 0; i < 4; i++) {
            int loc = IrisVariant.SLOT_POSE + i;
            glEnableVertexAttribArray(loc);
            glVertexAttribPointer(loc, 4, GL_FLOAT, false, INSTANCE, i * 16);
            glVertexAttribDivisor(loc, 1);
        }
        // 1: iris_Color (vec4 normalized ubyte)
        glEnableVertexAttribArray(IrisVariant.SLOT_COLOR);
        glVertexAttribPointer(IrisVariant.SLOT_COLOR, 4, GL_UNSIGNED_BYTE, true, INSTANCE, 64);
        glVertexAttribDivisor(IrisVariant.SLOT_COLOR, 1);
        // 3: iris_UV1 (ivec2 or vec2)
        glEnableVertexAttribArray(IrisVariant.SLOT_UV1);
        if (floatUv1) glVertexAttribPointer(IrisVariant.SLOT_UV1, 2, GL_SHORT, false, INSTANCE, 68);
        else glVertexAttribIPointer(IrisVariant.SLOT_UV1, 2, GL_SHORT, INSTANCE, 68);
        glVertexAttribDivisor(IrisVariant.SLOT_UV1, 1);
        // 4: iris_UV2 (ivec2 or vec2)
        glEnableVertexAttribArray(IrisVariant.SLOT_UV2);
        if (floatUv2) glVertexAttribPointer(IrisVariant.SLOT_UV2, 2, GL_SHORT, false, INSTANCE, 72);
        else glVertexAttribIPointer(IrisVariant.SLOT_UV2, 2, GL_SHORT, INSTANCE, 72);
        glVertexAttribDivisor(IrisVariant.SLOT_UV2, 1);
        // 12: iris_Entity (ivec3 unsigned short, matching IrisVertexFormats.ENTITY_ID_ELEMENT = USHORT x 3)
        glEnableVertexAttribArray(IrisVariant.SLOT_IRIS_ENTITY);
        glVertexAttribIPointer(IrisVariant.SLOT_IRIS_ENTITY, 3, GL_UNSIGNED_SHORT, INSTANCE, 76);
        glVertexAttribDivisor(IrisVariant.SLOT_IRIS_ENTITY, 1);
        // 15: mc_Entity disabled (reads constant 0)
        glDisableVertexAttribArray(IrisVariant.SLOT_MC_ENTITY);
    }

    private static void bindRiggedVaoAttrs(int arenaBuf, int instBuf, boolean floatUv1, boolean floatUv2) {
        glBindBuffer(GL_ARRAY_BUFFER, arenaBuf);
        glEnableVertexAttribArray(IrisVariant.SLOT_POS);
        glVertexAttribPointer(IrisVariant.SLOT_POS, 3, GL_FLOAT, false, RIGGED_VERT, 0);
        glEnableVertexAttribArray(IrisVariant.SLOT_UV0);
        glVertexAttribPointer(IrisVariant.SLOT_UV0, 2, GL_FLOAT, false, RIGGED_VERT, 12);
        glEnableVertexAttribArray(IrisVariant.SLOT_NORMAL);
        glVertexAttribPointer(IrisVariant.SLOT_NORMAL, 3, GL_BYTE, true, RIGGED_VERT, 20);
        glEnableVertexAttribArray(IrisVariant.SLOT_TANGENT);
        glVertexAttribPointer(IrisVariant.SLOT_TANGENT, 4, GL_BYTE, true, RIGGED_VERT, 24);
        glEnableVertexAttribArray(IrisVariant.SLOT_MID_TEX);
        glVertexAttribPointer(IrisVariant.SLOT_MID_TEX, 2, GL_FLOAT, false, RIGGED_VERT, 28);
        glEnableVertexAttribArray(IrisVariant.SLOT_BONE_ID);
        glVertexAttribIPointer(IrisVariant.SLOT_BONE_ID, 1, GL_INT, RIGGED_VERT, 36);
        glVertexAttribDivisor(IrisVariant.SLOT_BONE_ID, 0);

        glBindBuffer(GL_ARRAY_BUFFER, instBuf);
        for (int i = 0; i < 4; i++) {
            int loc = IrisVariant.SLOT_POSE + i;
            glEnableVertexAttribArray(loc);
            glVertexAttribPointer(loc, 4, GL_FLOAT, false, RIGGED_INSTANCE, i * 16);
            glVertexAttribDivisor(loc, 1);
        }
        glEnableVertexAttribArray(IrisVariant.SLOT_COLOR);
        glVertexAttribPointer(IrisVariant.SLOT_COLOR, 4, GL_UNSIGNED_BYTE, true, RIGGED_INSTANCE, 64);
        glVertexAttribDivisor(IrisVariant.SLOT_COLOR, 1);
        glEnableVertexAttribArray(IrisVariant.SLOT_UV1);
        if (floatUv1) glVertexAttribPointer(IrisVariant.SLOT_UV1, 2, GL_SHORT, false, RIGGED_INSTANCE, 68);
        else glVertexAttribIPointer(IrisVariant.SLOT_UV1, 2, GL_SHORT, RIGGED_INSTANCE, 68);
        glVertexAttribDivisor(IrisVariant.SLOT_UV1, 1);
        glEnableVertexAttribArray(IrisVariant.SLOT_UV2);
        if (floatUv2) glVertexAttribPointer(IrisVariant.SLOT_UV2, 2, GL_SHORT, false, RIGGED_INSTANCE, 72);
        else glVertexAttribIPointer(IrisVariant.SLOT_UV2, 2, GL_SHORT, RIGGED_INSTANCE, 72);
        glVertexAttribDivisor(IrisVariant.SLOT_UV2, 1);
        glEnableVertexAttribArray(IrisVariant.SLOT_IRIS_ENTITY);
        glVertexAttribIPointer(IrisVariant.SLOT_IRIS_ENTITY, 3, GL_UNSIGNED_SHORT, RIGGED_INSTANCE, 76);
        glVertexAttribDivisor(IrisVariant.SLOT_IRIS_ENTITY, 1);
        glEnableVertexAttribArray(IrisVariant.SLOT_BONE_BASE);
        glVertexAttribIPointer(IrisVariant.SLOT_BONE_BASE, 1, GL_INT, RIGGED_INSTANCE, 84);
        glVertexAttribDivisor(IrisVariant.SLOT_BONE_BASE, 1);
        glDisableVertexAttribArray(IrisVariant.SLOT_MC_ENTITY);
    }

    private void initRigid(int bytes) {
        arena = glGenBuffers();
        instances = glGenBuffers();
        indirect = glGenBuffers();
        try {
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            glBufferData(GL_ARRAY_BUFFER, bytes, GL_STATIC_DRAW);
            if (glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) != bytes) {
                throw new IllegalStateException("IrisResident geometry allocation failed");
            }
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
            for (int mask = 0; mask < 8; mask++) {
                vaos[mask] = glGenVertexArrays();
                glBindVertexArray(vaos[mask]);
                bindRigidVaoAttrs(arena, instances, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0);
            }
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
            if (glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) != bytes) {
                throw new IllegalStateException("IrisResident rigged geometry allocation failed");
            }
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
            for (int mask = 0; mask < 4; mask++) {
                riggedVaos[mask] = glGenVertexArrays();
                glBindVertexArray(riggedVaos[mask]);
                bindRiggedVaoAttrs(riggedArena, riggedInstances, (mask & 1) != 0, (mask & 2) != 0);
            }
        } finally {
            glBindVertexArray(0);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
    }

    private int storeRigid(Mesh mesh, RenderPass.Stats s) {
        if (mesh.irisGlArenaGen == arenaGen) {
            s.hits++;
            return mesh.irisGlFirstVertex;
        }
        int vc = mesh.vertexCount;
        int bytes = VERT * vc;
        int[] tangents = mesh.packedTangents();
        float[] midUvs = mesh.midTexCoords();
        ByteBuffer geometry = uploads.append(geometrySlot, used, bytes, s);
        long ptr = MemoryUtil.memAddress(geometry);
        for (int i = 0; i < vc; i++) {
            int j = i * 8;
            int m = i * 2;
            long off = ptr + (long) i * VERT;
            MemoryUtil.memPutFloat(off, mesh.attribute(j + 5));
            MemoryUtil.memPutFloat(off + 4L, mesh.attribute(j + 6));
            MemoryUtil.memPutFloat(off + 8L, mesh.attribute(j + 7));
            MemoryUtil.memPutFloat(off + 12L, mesh.attribute(j + 3));
            MemoryUtil.memPutFloat(off + 16L, mesh.attribute(j + 4));
            MemoryUtil.memPutByte(off + 20L, normalByte(mesh.attribute(j)));
            MemoryUtil.memPutByte(off + 21L, normalByte(mesh.attribute(j + 1)));
            MemoryUtil.memPutByte(off + 22L, normalByte(mesh.attribute(j + 2)));
            MemoryUtil.memPutByte(off + 23L, mesh.vertexLightByte(i));
            MemoryUtil.memPutInt(off + 24L, tangents[i]);
            MemoryUtil.memPutFloat(off + 28L, midUvs[m]);
            MemoryUtil.memPutFloat(off + 32L, midUvs[m + 1]);
            MemoryUtil.memPutInt(off + 36L, mesh.vertexColor(i));
        }
        geometry.position(geometry.position() + bytes);
        int first = used / VERT;
        mesh.irisGlArenaGen = arenaGen;
        mesh.irisGlFirstVertex = first;
        used += bytes;
        s.geometryBytes += bytes;
        s.uploaded += bytes;
        s.loads++;
        return first;
    }

    private int storeRigged(Mesh mesh, RenderPass.Stats s) {
        if (mesh.irisGlArenaGen == riggedArenaGen) {
            s.hits++;
            return mesh.irisGlFirstVertex;
        }
        int vc = mesh.vertexCount;
        int bytes = RIGGED_VERT * vc;
        int[] tangents = mesh.packedTangents();
        float[] midUvs = mesh.midTexCoords();
        ByteBuffer geometry = uploads.append(riggedGeometrySlot, riggedUsed, bytes, s);
        long ptr = MemoryUtil.memAddress(geometry);
        for (int i = 0; i < vc; i++) {
            int j = i * 8;
            int m = i * 2;
            long off = ptr + (long) i * RIGGED_VERT;
            MemoryUtil.memPutFloat(off, mesh.attribute(j + 5));
            MemoryUtil.memPutFloat(off + 4L, mesh.attribute(j + 6));
            MemoryUtil.memPutFloat(off + 8L, mesh.attribute(j + 7));
            MemoryUtil.memPutFloat(off + 12L, mesh.attribute(j + 3));
            MemoryUtil.memPutFloat(off + 16L, mesh.attribute(j + 4));
            MemoryUtil.memPutByte(off + 20L, normalByte(mesh.attribute(j)));
            MemoryUtil.memPutByte(off + 21L, normalByte(mesh.attribute(j + 1)));
            MemoryUtil.memPutByte(off + 22L, normalByte(mesh.attribute(j + 2)));
            MemoryUtil.memPutByte(off + 23L, mesh.vertexLightByte(i));
            MemoryUtil.memPutInt(off + 24L, tangents[i]);
            MemoryUtil.memPutFloat(off + 28L, midUvs[m]);
            MemoryUtil.memPutFloat(off + 32L, midUvs[m + 1]);
            MemoryUtil.memPutInt(off + 36L, mesh.boneId(i));
        }
        geometry.position(geometry.position() + bytes);
        int first = riggedUsed / RIGGED_VERT;
        mesh.irisGlArenaGen = riggedArenaGen;
        mesh.irisGlFirstVertex = first;
        riggedUsed += bytes;
        s.geometryBytes += bytes;
        s.uploaded += bytes;
        s.loads++;
        return first;
    }

    private static long programKey(int source, boolean transformNormal, boolean rigged) {
        return ((long) source << 2) | (transformNormal ? 1L : 0L) | (rigged ? 2L : 0L);
    }

    private IrisVariant resolveVariant(Object sourceOwner, int source, boolean transformNormal, boolean rigged, RenderPass.Stats s) {
        long key = programKey(source, transformNormal, rigged);
        if (programs.containsKey(key)) {
            IrisVariant existing = programs.get(key);
            if (existing != null && existing.sourceOwner != sourceOwner) {
                // Defense in depth: OpenGL recycled programId for a different ShaderInstance
                existing.close();
                programs.remove(key);
            }
        }
        if (!programs.containsKey(key)) {
            int count = glGetProgrami(source, GL_ATTACHED_SHADERS);
            try {
                IrisVariant created = new IrisVariant(sourceOwner, source, stages, transformNormal, rigged);
                programs.put(key, created);
                info.accept("[Tangyuan/Iris] variant ready program=" + source + " attached=" + count
                        + " irisPrefix=" + created.irisPrefix
                        + " transformNormal=" + transformNormal + " rigged=" + rigged
                        + " floatUv1=" + created.floatUv1 + " floatUv2=" + created.floatUv2);
            } catch (RuntimeException ex) {
                programs.put(key, null);
                warn.accept("[Tangyuan/Iris] per-program fallback program=" + source + " attached=" + count
                        + " transformNormal=" + transformNormal + " rigged=" + rigged + " reason=" + ex);
            }
        }
        IrisVariant v = programs.get(key);
        if (v == null) s.shaderRejects++;
        return v;
    }

    private static int packRgba(float r, float g, float b, float a) {
        int ri = Math.max(0, Math.min(255, (int) (r * 255.0f)));
        int gi = Math.max(0, Math.min(255, (int) (g * 255.0f)));
        int bi = Math.max(0, Math.min(255, (int) (b * 255.0f)));
        int ai = Math.max(0, Math.min(255, (int) (a * 255.0f)));
        return ri | (gi << 8) | (bi << 16) | (ai << 24);
    }

    boolean draw(Object sourceOwner, int source, List<RenderPass.Part> items, boolean transformNormal,
                 int bytes, Matrix4f proj, boolean isShadow, long flushEpoch,
                 IrisVariant.DynamicUniformProvider dyn, RenderPass.Stats s) {
        if (items.isEmpty() || bytes <= 0 || items.size() > 65536) {
            s.capacityRejects++;
            return false;
        }
        if (capacity != 0 && capacity != bytes) closeRigidBuffers();
        if (source == 0 || !glIsProgram(source)) {
            s.stateRejects++;
            return false;
        }
        IrisVariant v = resolveVariant(sourceOwner, source, transformNormal, false, s);
        if (v == null) return false;
        long required = 0L;
        for (int i = 0; i < items.size(); i++) required += (long) items.get(i).mesh.vertexCount * VERT;
        if (required > bytes) {
            s.capacityRejects++;
            return false;
        }

        boolean useHiZ = !isShadow && HiZPyramid.isReady() && proj != null
                && (items.size() >= HIZ_MIN_ITEMS || required >= HIZ_MIN_VERT_BYTES);

        if (vaos[0] == 0) initRigid(bytes);
        int prevSsbo = useHiZ ? glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING) : 0;
        try {
            glBindVertexArray(vaos[v.vaoMask()]);
            if (v.hasMcEntity) {
                if (v.mcEntityInt) glVertexAttribI4i(IrisVariant.SLOT_MC_ENTITY, 0, 0, 0, 0);
                else glVertexAttrib4f(IrisVariant.SLOT_MC_ENTITY, 0f, 0f, 0f, 0f);
            }
            if (v.hasMidBlock) {
                if (v.midBlockInt) glVertexAttribI4i(IrisVariant.SLOT_MID_BLOCK, 0, 0, 0, 0);
                else glVertexAttrib4f(IrisVariant.SLOT_MID_BLOCK, 0f, 0f, 0f, 0f);
            }

            glBindBuffer(GL_ARRAY_BUFFER, arena);
            if (used + required > capacity) {
                long missing = 0L;
                missingSeen.clear();
                for (int i = 0; i < items.size(); i++) {
                    Mesh m = items.get(i).mesh;
                    if (m.irisGlArenaGen != arenaGen && missingSeen.add(m)) {
                        missing += (long) m.vertexCount * VERT;
                    }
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
                    RenderPass.Part p = items.get(i);
                    Mesh mesh = p.mesh;
                    int first = storeRigid(mesh, s);
                    long off = attrPtr + (long) i * INSTANCE;
                    p.writeMatrixToAddress(off);
                    MemoryUtil.memPutFloat(off + 12L, p.uOffset);
                    MemoryUtil.memPutFloat(off + 28L, p.vOffset);
                    MemoryUtil.memPutInt(off + 64L, packRgba(p.r, p.g, p.b, p.a));
                    MemoryUtil.memPutInt(off + 68L, p.overlay);
                    MemoryUtil.memPutInt(off + 72L, p.light);
                    MemoryUtil.memPutShort(off + 76L, p.irisEntityId);
                    MemoryUtil.memPutShort(off + 78L, p.irisBlockEntityId);
                    MemoryUtil.memPutShort(off + 80L, p.irisItemId);
                    MemoryUtil.memPutShort(off + 82L, (short) 0);

                    if (first == last && count > 0) {
                        if (!useHiZ) {
                            long prevCmd = cmdPtr + (long) (count - 1) * CMD;
                            MemoryUtil.memPutInt(prevCmd + 4L, MemoryUtil.memGetInt(prevCmd + 4L) + 1);
                        }
                    } else {
                        long curCmd = cmdPtr + (long) count * CMD;
                        MemoryUtil.memPutInt(curCmd, mesh.vertexCount);
                        MemoryUtil.memPutInt(curCmd + 4L, useHiZ ? 0 : 1);
                        MemoryUtil.memPutInt(curCmd + 8L, first);
                        MemoryUtil.memPutInt(curCmd + 12L, baseInstSlot + i);
                        last = first;
                        count++;
                    }
                    if (useHiZ) {
                        long mOff = metaPtr + (long) i * CULL_META;
                        MemoryUtil.memPutFloat(mOff, mesh.minX);
                        MemoryUtil.memPutFloat(mOff + 4L, mesh.minY);
                        MemoryUtil.memPutFloat(mOff + 8L, mesh.minZ);
                        MemoryUtil.memPutInt(mOff + 12L, count - 1);
                        MemoryUtil.memPutFloat(mOff + 16L, mesh.maxX);
                        MemoryUtil.memPutFloat(mOff + 20L, mesh.maxY);
                        MemoryUtil.memPutFloat(mOff + 24L, mesh.maxZ);
                        MemoryUtil.memPutInt(mOff + 28L, 0);
                    }
                }
                uploads.flush(s);
            } catch (RuntimeException | Error failure) {
                // A mesh may have been stamped before its page reached GL.
                arenaGen = NEXT_ARENA_GEN.getAndIncrement();
                used = 0;
                throw failure;
            }
            int instBytes = itemCount * INSTANCE;
            attributes.position(0).limit(instBytes);
            int metaBytes = useHiZ ? itemCount * CULL_META : 0;
            if (useHiZ) {
                cullMetaBuf.position(0).limit(metaBytes);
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

            int cmdBytes = count * CMD;
            commands.position(0).limit(cmdBytes);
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
                // Always trustCallerState=false under Oculus so texture unit 15 (which shaderpacks
                // may occupy) and SSBO bindings are saved & restored bit-for-bit.
                boolean culled = HiZPyramid.cullRigidIndirect(
                        cullSrcInstances, instances, indirect, cullMeta,
                        itemCount, baseInstSlot, cmdOffset / CMD, INSTANCE_UINTS, proj, false
                );
                if (!culled) {
                    glBindBuffer(GL_ARRAY_BUFFER, instances);
                    glBufferSubData(GL_ARRAY_BUFFER, (long) baseInstSlot * INSTANCE, attributes);
                    int prevFirst = -1;
                    long activeCountAddr = 0L;
                    long cPtr = cmdPtr;
                    for (int i = 0; i < itemCount; i++) {
                        int first = items.get(i).mesh.irisGlFirstVertex;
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

            if (v.bindAndSyncUniforms(flushEpoch, dyn)) {
                s.fastBindHits++;
            }
            glMultiDrawArraysIndirect(GL_TRIANGLES, cmdOffset, count, 0);

            s.instanceBytes += instBytes;
            s.commandBytes += cmdBytes;
            s.uploaded += instBytes + cmdBytes + metaBytes;
            s.commands += count;
            s.instances += itemCount;
            s.gpuDraws++;
            s.draws++;
            return true;
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
            if (useHiZ) glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    boolean drawKinetic(Object sourceOwner, int source, List<RenderPass.KineticSubmission> items, boolean transformNormal,
                        int bytes, long flushEpoch, IrisVariant.DynamicUniformProvider dyn, RenderPass.Stats s) {
        if (items.isEmpty() || bytes <= 0) {
            s.capacityRejects++;
            return false;
        }
        if (capacity != 0 && capacity != bytes) closeRigidBuffers();
        if (source == 0 || !glIsProgram(source)) {
            s.stateRejects++;
            return false;
        }
        IrisVariant v = resolveVariant(sourceOwner, source, transformNormal, false, s);
        if (v == null || !KineticGpuDispatcher.ensureProgram()) {
            return false;
        }
        int itemCount = items.size();
        long required = 0L;
        int totalInstances = 0;
        for (int i = 0; i < itemCount; i++) {
            RenderPass.KineticSubmission ks = items.get(i);
            required += (long) ks.mesh.vertexCount * VERT;
            totalInstances += ks.group.instanceCount();
        }
        if (totalInstances <= 0) {
            return true;
        }
        if (required > bytes) {
            s.capacityRejects++;
            return false;
        }
        if (vaos[0] == 0) initRigid(bytes);

        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int prevSsbo0 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        int prevSsbo1 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 1);
        int prevSsbo2 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 2);
        try {
            glBindBuffer(GL_ARRAY_BUFFER, arena);
            if (used + required > capacity) {
                long missing = 0L;
                missingSeen.clear();
                for (int i = 0; i < itemCount; i++) {
                    Mesh m = items.get(i).mesh;
                    if (m.irisGlArenaGen != arenaGen && missingSeen.add(m)) {
                        missing += (long) m.vertexCount * VERT;
                    }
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
                    RenderPass.KineticSubmission ks = items.get(i);
                    int first = storeRigid(ks.mesh, s);
                    long curCmd = cmdPtr + (long) i * CMD;
                    MemoryUtil.memPutInt(curCmd, ks.mesh.vertexCount);
                    MemoryUtil.memPutInt(curCmd + 4L, 0);
                    MemoryUtil.memPutInt(curCmd + 8L, first);
                    MemoryUtil.memPutInt(curCmd + 12L, curInstSlot);
                    curInstSlot += ks.group.instanceCount();
                }
                uploads.flush(s);
            } catch (RuntimeException | Error failure) {
                arenaGen = NEXT_ARENA_GEN.getAndIncrement();
                used = 0;
                throw failure;
            }
            commands.position(0).limit(cmdBytes);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            glBufferSubData(GL_DRAW_INDIRECT_BUFFER, cmdOffset, commands);
            cmdCursorBytes = cmdOffset + cmdBytes;
            instCursorSlots = baseInstSlot + totalInstances;

            KineticGpuDispatcher.sweepClosed();
            curInstSlot = baseInstSlot;
            for (int i = 0; i < itemCount; i++) {
                RenderPass.KineticSubmission ks = items.get(i);
                int srcSsbo = KineticGpuDispatcher.uploadAndBindGroup(ks.group, s);
                KineticGpuDispatcher.dispatchItem(ks, srcSsbo, instances, indirect, curInstSlot, baseCmdIdx + i, INSTANCE_UINTS);
                curInstSlot += ks.group.instanceCount();
            }
            KineticGpuDispatcher.barrier();

            glBindVertexArray(vaos[v.vaoMask()]);
            if (v.hasMcEntity) {
                if (v.mcEntityInt) glVertexAttribI4i(IrisVariant.SLOT_MC_ENTITY, 0, 0, 0, 0);
                else glVertexAttrib4f(IrisVariant.SLOT_MC_ENTITY, 0f, 0f, 0f, 0f);
            }
            if (v.hasMidBlock) {
                if (v.midBlockInt) glVertexAttribI4i(IrisVariant.SLOT_MID_BLOCK, 0, 0, 0, 0);
                else glVertexAttrib4f(IrisVariant.SLOT_MID_BLOCK, 0f, 0f, 0f, 0f);
            }
            if (v.bindAndSyncUniforms(flushEpoch, dyn)) {
                s.fastBindHits++;
            }
            glMultiDrawArraysIndirect(GL_TRIANGLES, cmdOffset, itemCount, 0);

            s.commandBytes += cmdBytes;
            s.uploaded += cmdBytes;
            s.commands += itemCount;
            s.instances += totalInstances;
            s.gpuDraws++;
            s.draws++;
            return true;
        } finally {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, prevSsbo0);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, prevSsbo1);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, prevSsbo2);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
        }
    }

    boolean drawRigged(Object sourceOwner, int source, List<RenderPass.Part> items, boolean transformNormal,
                       int bytes, long flushEpoch, IrisVariant.DynamicUniformProvider dyn, RenderPass.Stats s) {
        if (items.isEmpty() || bytes <= 0 || items.size() > 65536) {
            s.capacityRejects++;
            return false;
        }
        if (riggedCapacity != 0 && riggedCapacity != bytes) closeRiggedBuffers();
        if (source == 0 || !glIsProgram(source)) {
            s.stateRejects++;
            return false;
        }
        IrisVariant v = resolveVariant(sourceOwner, source, transformNormal, true, s);
        if (v == null) return false;
        long required = 0L;
        int totalBones = 0;
        for (int i = 0; i < items.size(); i++) {
            RenderPass.Part p = items.get(i);
            required += (long) p.mesh.vertexCount * RIGGED_VERT;
            totalBones += p.boneCount;
        }
        if (required > bytes || totalBones <= 0) {
            s.capacityRejects++;
            return false;
        }

        if (riggedVaos[0] == 0) initRigged(bytes);
        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int prevSsbo7 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, BONE_SSBO_BINDING);
        try {
            glBindVertexArray(riggedVaos[v.vaoMask()]);
            if (v.hasMcEntity) {
                if (v.mcEntityInt) glVertexAttribI4i(IrisVariant.SLOT_MC_ENTITY, 0, 0, 0, 0);
                else glVertexAttrib4f(IrisVariant.SLOT_MC_ENTITY, 0f, 0f, 0f, 0f);
            }

            glBindBuffer(GL_ARRAY_BUFFER, riggedArena);
            if (riggedUsed + required > riggedCapacity) {
                long missing = 0L;
                missingSeen.clear();
                for (int i = 0; i < items.size(); i++) {
                    Mesh m = items.get(i).mesh;
                    if (m.irisGlArenaGen != riggedArenaGen && missingSeen.add(m)) {
                        missing += (long) m.vertexCount * RIGGED_VERT;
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

            int boneBytes = totalBones * 64;
            int alignedBoneOffset = alignUp(boneCursorBytes, ssboOffsetAlignment);
            if (boneBytes > boneCapBytes) {
                boneCapBytes = nextPow2AtLeast(boneBytes);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, boneSsbo);
                glBufferData(GL_SHADER_STORAGE_BUFFER, boneCapBytes, GL_STREAM_DRAW);
                alignedBoneOffset = 0;
            } else if (alignedBoneOffset + boneBytes > boneCapBytes) {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, boneSsbo);
                glBufferData(GL_SHADER_STORAGE_BUFFER, boneCapBytes, GL_STREAM_DRAW);
                alignedBoneOffset = 0;
            }

            ByteBuffer attributes = riggedAttributesSlot.reserve(itemCount * RIGGED_INSTANCE);
            ByteBuffer commands = riggedCommandsSlot.reserve(itemCount * CMD);
            ByteBuffer bonesBuf = boneSlot.reserve(boneBytes);
            long attrPtr = MemoryUtil.memAddress(attributes);
            long cmdPtr = MemoryUtil.memAddress(commands);
            long bonePtr = MemoryUtil.memAddress(bonesBuf);

            int last = -1, count = 0, boneCursorMat = 0;
            glBindBuffer(GL_ARRAY_BUFFER, riggedArena);
            uploads.begin(required);
            try {
                for (int i = 0; i < itemCount; i++) {
                    RenderPass.Part p = items.get(i);
                    int first = storeRigged(p.mesh, s);
                    long off = attrPtr + (long) i * RIGGED_INSTANCE;
                    p.writeMatrixToAddress(off);
                    MemoryUtil.memPutFloat(off + 12L, p.uOffset);
                    MemoryUtil.memPutFloat(off + 28L, p.vOffset);
                    MemoryUtil.memPutInt(off + 64L, packRgba(p.r, p.g, p.b, p.a));
                    MemoryUtil.memPutInt(off + 68L, p.overlay);
                    MemoryUtil.memPutInt(off + 72L, p.light);
                    MemoryUtil.memPutShort(off + 76L, p.irisEntityId);
                    MemoryUtil.memPutShort(off + 78L, p.irisBlockEntityId);
                    MemoryUtil.memPutShort(off + 80L, p.irisItemId);
                    MemoryUtil.memPutShort(off + 82L, (short) 0);
                    MemoryUtil.memPutInt(off + 84L, boneCursorMat);

                    int bFloats = p.boneCount * 16;
                    long dstBone = bonePtr + (long) boneCursorMat * 64L;
                    float[] srcBones = p.boneStorage;
                    int srcOff = p.boneFloatOffset;
                    for (int f = 0; f < bFloats; f++) {
                        MemoryUtil.memPutFloat(dstBone + (long) f * 4L, srcBones[srcOff + f]);
                    }
                    boneCursorMat += p.boneCount;

                    if (first == last && count > 0) {
                        long prevCmd = cmdPtr + (long) (count - 1) * CMD;
                        MemoryUtil.memPutInt(prevCmd + 4L, MemoryUtil.memGetInt(prevCmd + 4L) + 1);
                    } else {
                        long curCmd = cmdPtr + (long) count * CMD;
                        MemoryUtil.memPutInt(curCmd, p.mesh.vertexCount);
                        MemoryUtil.memPutInt(curCmd + 4L, 1);
                        MemoryUtil.memPutInt(curCmd + 8L, first);
                        MemoryUtil.memPutInt(curCmd + 12L, baseInstSlot + i);
                        last = first;
                        count++;
                    }
                }
                uploads.flush(s);
            } catch (RuntimeException | Error failure) {
                // A mesh may have been stamped before its page reached GL.
                riggedArenaGen = NEXT_ARENA_GEN.getAndIncrement();
                riggedUsed = 0;
                throw failure;
            }
            bonesBuf.position(0).limit(boneBytes);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, boneSsbo);
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, alignedBoneOffset, bonesBuf);
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER, BONE_SSBO_BINDING, boneSsbo, alignedBoneOffset, boneBytes);
            boneCursorBytes = alignedBoneOffset + boneBytes;

            int instBytes = itemCount * RIGGED_INSTANCE;
            attributes.position(0).limit(instBytes);
            glBindBuffer(GL_ARRAY_BUFFER, riggedInstances);
            glBufferSubData(GL_ARRAY_BUFFER, (long) baseInstSlot * RIGGED_INSTANCE, attributes);
            riggedInstCursorSlots = baseInstSlot + itemCount;

            int cmdBytes = count * CMD;
            commands.position(0).limit(cmdBytes);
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
            glBufferSubData(GL_DRAW_INDIRECT_BUFFER, cmdOffset, commands);
            riggedCmdCursorBytes = cmdOffset + cmdBytes;

            if (v.bindAndSyncUniforms(flushEpoch, dyn)) {
                s.fastBindHits++;
            }
            glMultiDrawArraysIndirect(GL_TRIANGLES, cmdOffset, count, 0);

            s.instanceBytes += instBytes + boneBytes;
            s.commandBytes += cmdBytes;
            s.uploaded += instBytes + boneBytes + cmdBytes;
            s.commands += count;
            s.instances += itemCount;
            s.gpuDraws++;
            s.draws++;
            return true;
        } finally {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BONE_SSBO_BINDING, prevSsbo7);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
        }
    }
}
