package tangyuan.gl;

import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.extensions.IForgeBlockEntity;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanWorldContext;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Single-dispatch async GPU Hi-Z visibility engine (Phase 2).
 * Piggybacks one compute dispatch at the tail of HiZPyramid.buildFromMainDepth()
 * with zero extra Compute<->Graphics switches, and feeds a non-blocking 3-slot
 * glFenceSync ring into conservative CPU-skip streak tables for entities,
 * block entities, and world bounding boxes.
 */
public final class HiZVisibility {
    public static final int MAX_QUERIES = 4096;
    private static final int RING_SLOTS = 3;
    private static final int BOX_STRIDE = 32; // 8 floats (minXYZ, pad, maxXYZ, pad)
    private static final int STREAK_THRESHOLD = 2;
    private static final float QUERY_DEPTH_BIAS = 0.001f;
    private static final double MIN_DIST_SQ = 64.0; // 8 blocks
    private static final double MAX_CAM_MOVE_SQ = 0.35 * 0.35;
    private static final float MAX_CAM_ANGLE_DEG = 3.0f;
    private static final long MAX_RESULT_AGE_FRAMES = 4L;
    private static final long PRUNE_INTERVAL_FRAMES = 256L;
    private static final long PRUNE_STALE_FRAMES = 60L;

    private static final byte KIND_ENTITY = 0;
    private static final byte KIND_BE = 1;
    private static final byte KIND_BOX = 2;

    private static final int DEDUP_CAP = 16384; // power of 2, load <= 0.25 at MAX_QUERIES
    private static final int DEDUP_MASK = DEDUP_CAP - 1;

    private static final String QUERY_SHADER =
            "#version 430 core\n"
            + "layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;\n"
            + "struct QueryBox { float minX; float minY; float minZ; float pad0; float maxX; float maxY; float maxZ; float pad1; };\n"
            + "layout(std430, binding = 0) readonly buffer QueryBoxes { QueryBox boxes[]; };\n"
            + "layout(std430, binding = 1) writeonly buffer QueryOut { uint outVis[]; };\n"
            + "uniform sampler2D uHiZTex;\n"
            + "uniform int uCount;\n"
            + "uniform mat4 uViewProjMat;\n"
            + "uniform ivec2 uHiZSize;\n"
            + "uniform int uMaxMip;\n"
            + "uniform float uDepthBias;\n"
            + "void main() {\n"
            + "    uint idx = gl_GlobalInvocationID.x;\n"
            + "    if (idx >= uint(uCount)) return;\n"
            + "    QueryBox b = boxes[idx];\n"
            + "    vec3 bmin = vec3(b.minX, b.minY, b.minZ);\n"
            + "    vec3 bmax = vec3(b.maxX, b.maxY, b.maxZ);\n"
            + "    bool nearStraddle = false;\n"
            + "    float minX = 1e9, maxX = -1e9, minY = 1e9, maxY = -1e9, minZ = 1e9;\n"
            + "    for (int ci = 0; ci < 8; ci++) {\n"
            + "        vec3 c = vec3(\n"
            + "            ((ci & 1) != 0) ? bmax.x : bmin.x,\n"
            + "            ((ci & 2) != 0) ? bmax.y : bmin.y,\n"
            + "            ((ci & 4) != 0) ? bmax.z : bmin.z\n"
            + "        );\n"
            + "        vec4 clip = uViewProjMat * vec4(c, 1.0);\n"
            + "        if (!(clip.w > 0.05)) {\n"
            + "            nearStraddle = true;\n"
            + "            break;\n"
            + "        }\n"
            + "        float invW = 1.0 / clip.w;\n"
            + "        vec3 ndc = clip.xyz * invW;\n"
            + "        minX = min(minX, ndc.x);\n"
            + "        maxX = max(maxX, ndc.x);\n"
            + "        minY = min(minY, ndc.y);\n"
            + "        maxY = max(maxY, ndc.y);\n"
            + "        minZ = min(minZ, ndc.z * 0.5 + 0.5);\n"
            + "    }\n"
            + "    bool visible = true;\n"
            + "    if (!nearStraddle) {\n"
            + "        if (maxX < -1.0 || minX > 1.0 || maxY < -1.0 || minY > 1.0 || minZ > 1.0) {\n"
            + "            visible = false;\n"
            + "        } else if (minZ > 0.0) {\n"
            + "            vec2 uv0 = clamp(vec2(minX, minY) * 0.5 + 0.5, vec2(0.0), vec2(1.0));\n"
            + "            vec2 uv1 = clamp(vec2(maxX, maxY) * 0.5 + 0.5, vec2(0.0), vec2(1.0));\n"
            + "            vec2 spanPx = (uv1 - uv0) * vec2(uHiZSize);\n"
            + "            float maxSpan = max(spanPx.x, spanPx.y);\n"
            + "            int mip = (maxSpan <= 1.0) ? 0 : clamp(int(ceil(log2(maxSpan))), 0, uMaxMip);\n"
            + "            ivec2 mipSize = max(ivec2(1), uHiZSize >> mip);\n"
            + "            ivec2 p0 = clamp(ivec2(floor(uv0 * vec2(mipSize))), ivec2(0), mipSize - ivec2(1));\n"
            + "            ivec2 p1 = clamp(ivec2(floor(uv1 * vec2(mipSize))), ivec2(0), mipSize - ivec2(1));\n"
            + "            if ((p1.x - p0.x > 1 || p1.y - p0.y > 1) && mip < uMaxMip) {\n"
            + "                mip += 1;\n"
            + "                mipSize = max(ivec2(1), uHiZSize >> mip);\n"
            + "                p0 = clamp(ivec2(floor(uv0 * vec2(mipSize))), ivec2(0), mipSize - ivec2(1));\n"
            + "                p1 = clamp(ivec2(floor(uv1 * vec2(mipSize))), ivec2(0), mipSize - ivec2(1));\n"
            + "            }\n"
            + "            float d00 = texelFetch(uHiZTex, ivec2(p0.x, p0.y), mip).r;\n"
            + "            float d10 = texelFetch(uHiZTex, ivec2(p1.x, p0.y), mip).r;\n"
            + "            float d01 = texelFetch(uHiZTex, ivec2(p0.x, p1.y), mip).r;\n"
            + "            float d11 = texelFetch(uHiZTex, ivec2(p1.x, p1.y), mip).r;\n"
            + "            float occZ = max(max(d00, d10), max(d01, d11));\n"
            + "            visible = (minZ <= occZ + uDepthBias);\n"
            + "        }\n"
            + "    }\n"
            + "    outVis[idx] = visible ? 1u : 0u;\n"
            + "}\n";

    // ---- Pure-Java helper table & geometry math (zero GL/MC calls in <clinit>) ----

    static final class LongStreakMap {
        private boolean[] used;
        private long[] keys;
        private byte[] streaks;
        private long[] lastFrames;
        private int size;
        private int mask;
        private int threshold;

        LongStreakMap(int initialCap) {
            int cap = 16;
            while (cap < initialCap) cap <<= 1;
            allocate(cap);
        }

        private void allocate(int cap) {
            used = new boolean[cap];
            keys = new long[cap];
            streaks = new byte[cap];
            lastFrames = new long[cap];
            mask = cap - 1;
            threshold = (cap * 7) / 10;
            size = 0;
        }

        int size() {
            return size;
        }

        void clear() {
            Arrays.fill(used, false);
            size = 0;
        }

        int getStreak(long key) {
            int idx = (int) mix64(key) & mask;
            while (used[idx]) {
                if (keys[idx] == key) return streaks[idx] & 0xFF;
                idx = (idx + 1) & mask;
            }
            return 0;
        }

        void update(long key, boolean occluded, long frame) {
            if (size >= threshold) {
                rehash(used.length << 1);
            }
            int idx = (int) mix64(key) & mask;
            while (used[idx]) {
                if (keys[idx] == key) {
                    int next = occluded ? Math.min(127, (streaks[idx] & 0xFF) + 1) : 0;
                    streaks[idx] = (byte) next;
                    lastFrames[idx] = frame;
                    return;
                }
                idx = (idx + 1) & mask;
            }
            used[idx] = true;
            keys[idx] = key;
            streaks[idx] = occluded ? (byte) 1 : 0;
            lastFrames[idx] = frame;
            size++;
        }

        void pruneOlderThan(long minFrame) {
            int alive = 0;
            for (int i = 0; i < used.length; i++) {
                if (used[i] && lastFrames[i] >= minFrame) alive++;
            }
            if (alive == size) return;
            boolean[] oldUsed = used;
            long[] oldKeys = keys;
            byte[] oldStreaks = streaks;
            long[] oldFrames = lastFrames;
            int nextCap = 16;
            while ((nextCap * 7) / 10 <= alive) nextCap <<= 1;
            allocate(nextCap);
            for (int i = 0; i < oldUsed.length; i++) {
                if (!oldUsed[i] || oldFrames[i] < minFrame) continue;
                int idx = (int) mix64(oldKeys[i]) & mask;
                while (used[idx]) idx = (idx + 1) & mask;
                used[idx] = true;
                keys[idx] = oldKeys[i];
                streaks[idx] = oldStreaks[i];
                lastFrames[idx] = oldFrames[i];
                size++;
            }
        }

        private void rehash(int newCap) {
            boolean[] oldUsed = used;
            long[] oldKeys = keys;
            byte[] oldStreaks = streaks;
            long[] oldFrames = lastFrames;
            allocate(newCap);
            for (int i = 0; i < oldUsed.length; i++) {
                if (!oldUsed[i]) continue;
                int idx = (int) mix64(oldKeys[i]) & mask;
                while (used[idx]) idx = (idx + 1) & mask;
                used[idx] = true;
                keys[idx] = oldKeys[i];
                streaks[idx] = oldStreaks[i];
                lastFrames[idx] = oldFrames[i];
                size++;
            }
        }
    }

    static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    static double distSqToAabb(double px, double py, double pz,
                               double minX, double minY, double minZ,
                               double maxX, double maxY, double maxZ) {
        double dx = px < minX ? minX - px : (px > maxX ? px - maxX : 0.0);
        double dy = py < minY ? minY - py : (py > maxY ? py - maxY : 0.0);
        double dz = pz < minZ ? minZ - pz : (pz > maxZ ? pz - maxZ : 0.0);
        return dx * dx + dy * dy + dz * dz;
    }

    static float absAngleDeltaDeg(float a, float b) {
        float d = (a - b) % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        else if (d < -180.0f) d += 360.0f;
        return Math.abs(d);
    }

    static long quantizeBoxKey(double minX, double minY, double minZ,
                               double maxX, double maxY, double maxZ) {
        long cx = Math.round(minX + maxX); // center at 0.5-block grid
        long cy = Math.round(minY + maxY);
        long cz = Math.round(minZ + maxZ);
        long sx = Math.round(maxX - minX); // size at 1-block grid
        long sy = Math.round(maxY - minY);
        long sz = Math.round(maxZ - minZ);
        long h = mix64(cx);
        h = mix64(h ^ (cy * 0x9E3779B97F4A7C15L));
        h = mix64(h ^ (cz * 0xBF58476D1CE4E5B9L));
        h = mix64(h ^ ((sx << 20) ^ (sy << 10) ^ sz));
        return h;
    }

    private static boolean isFiniteBox(double minX, double minY, double minZ,
                                       double maxX, double maxY, double maxZ) {
        return Double.isFinite(minX) && Double.isFinite(minY) && Double.isFinite(minZ)
                && Double.isFinite(maxX) && Double.isFinite(maxY) && Double.isFinite(maxZ);
    }

    // ---- Config / runtime state ----

    private static volatile boolean asyncEnabled = true;
    private static volatile boolean overrideActive;
    private static volatile boolean asyncLatched;

    // Streak maps (render-thread owned)
    private static final LongStreakMap entityTable = new LongStreakMap(1024);
    private static final LongStreakMap beTable = new LongStreakMap(1024);
    private static final LongStreakMap boxTable = new LongStreakMap(512);

    // Pending frame queue (render-thread owned, zero per-frame allocation)
    private static final byte[] pendingKind = new byte[MAX_QUERIES];
    private static final long[] pendingKey = new long[MAX_QUERIES];
    private static final double[] pendingBounds = new double[MAX_QUERIES * 6];
    private static int pendingCount;
    private static boolean dispatchedThisFrame;

    // O(1)-clear dedup table
    private static final byte[] dedupKind = new byte[DEDUP_CAP];
    private static final long[] dedupKey = new long[DEDUP_CAP];
    private static final int[] dedupStamp = new int[DEDUP_CAP];
    private static int currentDedupStamp = 1;

    // Last completed GPU visibility snapshot & camera-motion fail-open state
    private static boolean hasVisResult;
    private static long lastVisFrameId;
    private static double lastVisCamX, lastVisCamY, lastVisCamZ;
    private static float lastVisCamYaw, lastVisCamPitch;
    private static boolean cpuSkipAllowedThisFrame;
    private static long lastPruneFrame;

    // Current frame camera (updated in onWorldFrameBegin)
    private static double curCamX, curCamY, curCamZ;
    private static float curCamYaw, curCamPitch;

    // GL resources (lazy-initialized on render thread)
    private static boolean glReady;
    private static int queryProg;
    private static int locHiZTex = -1, locCount = -1, locViewProjMat = -1;
    private static int locHiZSize = -1, locMaxMip = -1, locDepthBias = -1;
    private static long vramBytesTotal;

    private static final int[] boxSsbos = new int[RING_SLOTS];
    private static final int[] outSsbos = new int[RING_SLOTS];
    private static final long[] fences = new long[RING_SLOTS];
    private static final int[] slotCount = new int[RING_SLOTS];
    private static final long[] slotSeq = new long[RING_SLOTS];
    private static final long[] slotFrameId = new long[RING_SLOTS];
    private static final byte[][] slotKinds = new byte[RING_SLOTS][MAX_QUERIES];
    private static final long[][] slotKeys = new long[RING_SLOTS][MAX_QUERIES];
    private static final double[] slotCamX = new double[RING_SLOTS];
    private static final double[] slotCamY = new double[RING_SLOTS];
    private static final double[] slotCamZ = new double[RING_SLOTS];
    private static final float[] slotCamYaw = new float[RING_SLOTS];
    private static final float[] slotCamPitch = new float[RING_SLOTS];
    private static int ringIdx;
    private static long nextSeq = 1L;
    private static ByteBuffer uploadBuf;
    private static IntBuffer readBuf;
    private static final float[] VIEW_PROJ_TMP = new float[16];

    // Live totals
    private static volatile long liveAsyncDispatches;
    private static volatile long liveAsyncTested;
    private static volatile long liveAsyncOccluded;
    private static volatile long liveEntityCpuCulled;
    private static volatile long liveBeCpuCulled;
    private static volatile long liveBoxCpuCulled;
    private static volatile long liveMotionHoldFrames;
    private static volatile long liveErrors;

    // Window totals
    private static volatile long winAsyncDispatches;
    private static volatile long winAsyncTested;
    private static volatile long winAsyncOccluded;
    private static volatile long winEntityCpuCulled;
    private static volatile long winBeCpuCulled;
    private static volatile long winBoxCpuCulled;
    private static volatile long winMotionHoldFrames;
    private static volatile long winErrors;

    public record Snapshot(
            boolean enabled,
            boolean latched,
            long dispatches,
            long tested,
            long occluded,
            long entityCpuCulled,
            long beCpuCulled,
            long boxCpuCulled,
            long motionHoldFrames,
            long errors
    ) {}

    private HiZVisibility() {
    }

    // ---- Config / Command / Telemetry API ----

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            asyncEnabled = Settings.hizAsyncEntityCullEnabled();
        }
        return asyncEnabled;
    }

    public static boolean setRuntimeEnabled(boolean on) {
        overrideActive = true;
        boolean changed = asyncEnabled != on;
        boolean cleared = false;
        if (changed && asyncLatched) {
            asyncLatched = false;
            cleared = true;
        }
        asyncEnabled = on;
        try {
            Settings.HIZ_ASYNC_ENTITY_CULL.set(on);
        } catch (Throwable ignored) {
        }
        if (!on) {
            cpuSkipAllowedThisFrame = false;
            pendingCount = 0;
            dispatchedThisFrame = false;
            advanceDedupStamp();
        }
        return cleared;
    }

    public static void onHiZDisabledOrReset() {
        if (RenderSystem.isOnRenderThread()) {
            entityTable.clear();
            beTable.clear();
            boxTable.clear();
            pendingCount = 0;
            dispatchedThisFrame = false;
            hasVisResult = false;
            cpuSkipAllowedThisFrame = false;
            advanceDedupStamp();
        }
    }

    public static void resetCountersAndLatch() {
        asyncLatched = false;
        liveAsyncDispatches = 0L;
        liveAsyncTested = 0L;
        liveAsyncOccluded = 0L;
        liveEntityCpuCulled = 0L;
        liveBeCpuCulled = 0L;
        liveBoxCpuCulled = 0L;
        liveMotionHoldFrames = 0L;
        liveErrors = 0L;
        onHiZDisabledOrReset();
    }

    public static boolean isEnabled() { return asyncEnabled; }
    public static boolean isLatched() { return asyncLatched; }
    public static long vramBytes() { return vramBytesTotal; }
    public static long liveAsyncDispatches() { return liveAsyncDispatches; }
    public static long liveAsyncTested() { return liveAsyncTested; }
    public static long liveAsyncOccluded() { return liveAsyncOccluded; }
    public static long liveEntityCpuCulled() { return liveEntityCpuCulled; }
    public static long liveBeCpuCulled() { return liveBeCpuCulled; }
    public static long liveBoxCpuCulled() { return liveBoxCpuCulled; }
    public static long liveMotionHoldFrames() { return liveMotionHoldFrames; }
    public static long liveErrors() { return liveErrors; }

    public static void beginWindow() {
        winAsyncDispatches = 0L;
        winAsyncTested = 0L;
        winAsyncOccluded = 0L;
        winEntityCpuCulled = 0L;
        winBeCpuCulled = 0L;
        winBoxCpuCulled = 0L;
        winMotionHoldFrames = 0L;
        winErrors = 0L;
    }

    public static Snapshot snapshot() {
        return new Snapshot(
                asyncEnabled,
                asyncLatched,
                winAsyncDispatches,
                winAsyncTested,
                winAsyncOccluded,
                winEntityCpuCulled,
                winBeCpuCulled,
                winBoxCpuCulled,
                winMotionHoldFrames,
                winErrors
        );
    }

    // ---- Frame lifecycle ----

    private static void advanceDedupStamp() {
        currentDedupStamp++;
        if (currentDedupStamp == 0) {
            Arrays.fill(dedupStamp, 0);
            currentDedupStamp = 1;
        }
    }

    private static void queueQuery(byte kind, long key,
                                   double minX, double minY, double minZ,
                                   double maxX, double maxY, double maxZ) {
        if (pendingCount >= MAX_QUERIES) return;
        int idx = (int) mix64(key ^ (kind * 0xD1B54A32D192ED03L)) & DEDUP_MASK;
        while (dedupStamp[idx] == currentDedupStamp) {
            if (dedupKey[idx] == key && dedupKind[idx] == kind) return;
            idx = (idx + 1) & DEDUP_MASK;
        }
        dedupStamp[idx] = currentDedupStamp;
        dedupKind[idx] = kind;
        dedupKey[idx] = key;

        int i = pendingCount++;
        pendingKind[i] = kind;
        pendingKey[i] = key;
        int o = i * 6;
        pendingBounds[o] = minX;
        pendingBounds[o + 1] = minY;
        pendingBounds[o + 2] = minZ;
        pendingBounds[o + 3] = maxX;
        pendingBounds[o + 4] = maxY;
        pendingBounds[o + 5] = maxZ;
    }

    public static void onWorldFrameBegin(long frameId, double camX, double camY, double camZ, float camYaw, float camPitch) {
        curCamX = camX;
        curCamY = camY;
        curCamZ = camZ;
        curCamYaw = camYaw;
        curCamPitch = camPitch;
        dispatchedThisFrame = false;

        if (!RenderSystem.isOnRenderThread()) {
            cpuSkipAllowedThisFrame = false;
            return;
        }

        if (glReady) {
            pollCompletedResults(frameId);
        }

        if (frameId - lastPruneFrame >= PRUNE_INTERVAL_FRAMES) {
            lastPruneFrame = frameId;
            long minFrame = frameId - PRUNE_STALE_FRAMES;
            entityTable.pruneOlderThan(minFrame);
            beTable.pruneOlderThan(minFrame);
            boxTable.pruneOlderThan(minFrame);
        }

        boolean active = HiZPyramid.isEnabled() && !HiZPyramid.isLatched() && asyncEnabled && !asyncLatched
                && (!TangyuanWorldContext.isShaderPackActive() || HiZPyramid.isShaderHiZAllowed());
        if (!active || !hasVisResult || (frameId - lastVisFrameId) > MAX_RESULT_AGE_FRAMES) {
            cpuSkipAllowedThisFrame = false;
            return;
        }

        double dx = camX - lastVisCamX;
        double dy = camY - lastVisCamY;
        double dz = camZ - lastVisCamZ;
        if (dx * dx + dy * dy + dz * dz > MAX_CAM_MOVE_SQ
                || absAngleDeltaDeg(camYaw, lastVisCamYaw) > MAX_CAM_ANGLE_DEG
                || Math.abs(camPitch - lastVisCamPitch) > MAX_CAM_ANGLE_DEG) {
            cpuSkipAllowedThisFrame = false;
            winMotionHoldFrames++;
            liveMotionHoldFrames++;
        } else {
            cpuSkipAllowedThisFrame = true;
        }
    }

    private static void pollCompletedResults(long frameId) {
        if (readBuf == null) return;
        int readyCount = 0;
        int r0 = -1, r1 = -1, r2 = -1;
        for (int i = 0; i < RING_SLOTS; i++) {
            long f = fences[i];
            if (f == 0L) continue;
            int status = glClientWaitSync(f, 0, 0L);
            if (status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED) {
                if (readyCount == 0) r0 = i;
                else if (readyCount == 1) r1 = i;
                else r2 = i;
                readyCount++;
            } else if (status == GL_WAIT_FAILED) {
                glDeleteSync(f);
                fences[i] = 0L;
                slotCount[i] = 0;
            }
        }
        if (readyCount == 0) return;

        // Sort ready slots (at most 3) in ascending slotSeq order
        if (readyCount >= 2 && slotSeq[r0] > slotSeq[r1]) { int t = r0; r0 = r1; r1 = t; }
        if (readyCount == 3) {
            if (slotSeq[r1] > slotSeq[r2]) { int t = r1; r1 = r2; r2 = t; }
            if (slotSeq[r0] > slotSeq[r1]) { int t = r0; r0 = r1; r1 = t; }
        }

        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            for (int k = 0; k < readyCount; k++) {
                int slot = (k == 0) ? r0 : (k == 1 ? r1 : r2);
                int count = slotCount[slot];
                if (count > 0) {
                    glBindBuffer(GL_SHADER_STORAGE_BUFFER, outSsbos[slot]);
                    readBuf.clear().limit(count);
                    glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, readBuf);
                    byte[] kinds = slotKinds[slot];
                    long[] keys = slotKeys[slot];
                    long occludedInSlot = 0L;
                    long sFrame = slotFrameId[slot];
                    for (int i = 0; i < count; i++) {
                        boolean occluded = (readBuf.get(i) == 0);
                        if (occluded) occludedInSlot++;
                        byte kind = kinds[i];
                        if (kind == KIND_ENTITY) {
                            entityTable.update(keys[i], occluded, sFrame);
                        } else if (kind == KIND_BE) {
                            beTable.update(keys[i], occluded, sFrame);
                        } else {
                            boxTable.update(keys[i], occluded, sFrame);
                        }
                    }
                    liveAsyncTested += count;
                    winAsyncTested += count;
                    liveAsyncOccluded += occludedInSlot;
                    winAsyncOccluded += occludedInSlot;

                    lastVisCamX = slotCamX[slot];
                    lastVisCamY = slotCamY[slot];
                    lastVisCamZ = slotCamZ[slot];
                    lastVisCamYaw = slotCamYaw[slot];
                    lastVisCamPitch = slotCamPitch[slot];
                    lastVisFrameId = sFrame;
                    hasVisResult = true;
                }
                glDeleteSync(fences[slot]);
                fences[slot] = 0L;
                slotCount[slot] = 0;
            }
        } finally {
            readBuf.clear();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    public static void onShaderPackYield() {
        cpuSkipAllowedThisFrame = false;
        pendingCount = 0;
        dispatchedThisFrame = false;
    }

    private static boolean canRunVisibilityNow() {
        if (!asyncEnabled || asyncLatched || !HiZPyramid.isEnabled() || HiZPyramid.isLatched()
                || !TangyuanWorldContext.hasWorldFrustum() || TangyuanWorldContext.isShadowPass()) {
            return false;
        }
        return !TangyuanWorldContext.isShaderPackActive() || HiZPyramid.isShaderHiZAllowed();
    }

    // ---- Public CPU-skip query API ----

    public static boolean checkAndQueueEntity(Entity entity) {
        if (!canRunVisibilityNow()) {
            return true;
        }
        if (entity == null || entity.f_19811_ || entity.m_142038_() || entity instanceof Player) {
            return true;
        }
        Minecraft mc = Minecraft.m_91087_();
        Entity camEnt = mc != null ? mc.m_91288_() : null;
        if (entity == camEnt || (camEnt != null && entity.m_20365_(camEnt))) {
            return true;
        }
        AABB bb = entity.m_6921_();
        if (bb == null || !isFiniteBox(bb.f_82288_, bb.f_82289_, bb.f_82290_, bb.f_82291_, bb.f_82292_, bb.f_82293_)) {
            return true;
        }
        if ((bb.f_82291_ - bb.f_82288_) > 32.0
                || (bb.f_82292_ - bb.f_82289_) > 32.0
                || (bb.f_82293_ - bb.f_82290_) > 32.0) {
            return true;
        }
        Vec3 vel = entity.m_20184_();
        double vx = vel != null ? Math.min(4.0, Math.abs(vel.f_82479_) * 3.0) : 0.0;
        double vy = vel != null ? Math.min(4.0, Math.abs(vel.f_82480_) * 3.0) : 0.0;
        double vz = vel != null ? Math.min(4.0, Math.abs(vel.f_82481_) * 3.0) : 0.0;
        double minX = bb.f_82288_ - 0.5 - vx;
        double minY = bb.f_82289_ - 0.5 - vy;
        double minZ = bb.f_82290_ - 0.5 - vz;
        double maxX = bb.f_82291_ + 0.5 + vx;
        double maxY = bb.f_82292_ + 0.5 + vy;
        double maxZ = bb.f_82293_ + 0.5 + vz;
        if (distSqToAabb(curCamX, curCamY, curCamZ, minX, minY, minZ, maxX, maxY, maxZ) <= MIN_DIST_SQ) {
            return true;
        }
        long key = Integer.toUnsignedLong(entity.m_19879_());
        queueQuery(KIND_ENTITY, key, minX, minY, minZ, maxX, maxY, maxZ);
        if (cpuSkipAllowedThisFrame && entityTable.getStreak(key) >= STREAK_THRESHOLD) {
            winEntityCpuCulled++;
            liveEntityCpuCulled++;
            return false;
        }
        return true;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean checkAndQueueBlockEntity(BlockEntityRenderer<?> renderer, BlockEntity be) {
        if (!canRunVisibilityNow()) {
            return true;
        }
        if (be == null || renderer == null || ((BlockEntityRenderer) renderer).m_5932_(be)) {
            return true;
        }
        AABB bb = be.getRenderBoundingBox();
        if (bb == null || bb == IForgeBlockEntity.INFINITE_EXTENT_AABB
                || !isFiniteBox(bb.f_82288_, bb.f_82289_, bb.f_82290_, bb.f_82291_, bb.f_82292_, bb.f_82293_)) {
            return true;
        }
        if ((bb.f_82291_ - bb.f_82288_) > 16.0
                || (bb.f_82292_ - bb.f_82289_) > 16.0
                || (bb.f_82293_ - bb.f_82290_) > 16.0) {
            return true;
        }
        double minX = bb.f_82288_ - 0.5;
        double minY = bb.f_82289_ - 0.5;
        double minZ = bb.f_82290_ - 0.5;
        double maxX = bb.f_82291_ + 0.5;
        double maxY = bb.f_82292_ + 0.5;
        double maxZ = bb.f_82293_ + 0.5;
        if (distSqToAabb(curCamX, curCamY, curCamZ, minX, minY, minZ, maxX, maxY, maxZ) <= MIN_DIST_SQ) {
            return true;
        }
        long key = be.m_58899_().m_121878_();
        queueQuery(KIND_BE, key, minX, minY, minZ, maxX, maxY, maxZ);
        if (cpuSkipAllowedThisFrame && beTable.getStreak(key) >= STREAK_THRESHOLD) {
            winBeCpuCulled++;
            liveBeCpuCulled++;
            return false;
        }
        return true;
    }

    public static boolean checkAndQueueWorldBox(double minX, double minY, double minZ,
                                                double maxX, double maxY, double maxZ) {
        if (!canRunVisibilityNow()) {
            return true;
        }
        if (!isFiniteBox(minX, minY, minZ, maxX, maxY, maxZ)) {
            return true;
        }
        if ((maxX - minX) > 32.0 || (maxY - minY) > 32.0 || (maxZ - minZ) > 32.0) {
            return true;
        }
        double exMinX = minX - 0.5;
        double exMinY = minY - 0.5;
        double exMinZ = minZ - 0.5;
        double exMaxX = maxX + 0.5;
        double exMaxY = maxY + 0.5;
        double exMaxZ = maxZ + 0.5;
        if (distSqToAabb(curCamX, curCamY, curCamZ, exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ) <= MIN_DIST_SQ) {
            return true;
        }
        long key = quantizeBoxKey(minX, minY, minZ, maxX, maxY, maxZ);
        queueQuery(KIND_BOX, key, exMinX, exMinY, exMinZ, exMaxX, exMaxY, exMaxZ);
        if (cpuSkipAllowedThisFrame && boxTable.getStreak(key) >= STREAK_THRESHOLD) {
            winBoxCpuCulled++;
            liveBoxCpuCulled++;
            return false;
        }
        return true;
    }

    // ---- Piggybacked single compute dispatch inside HiZPyramid.buildFromMainDepth() ----

    static void onWorldFrameEnd() {
        if (!dispatchedThisFrame) {
            pendingCount = 0;
            advanceDedupStamp();
        }
        dispatchedThisFrame = false;
    }

    static void dispatchInsideHiZBuild(
            Matrix4f viewProj,
            long frameId,
            double camX, double camY, double camZ,
            float camYaw, float camPitch,
            int hiZW, int hiZH, int mipCount,
            int hizTex, int hizSampler
    ) {
        dispatchedThisFrame = true;
        if (!asyncEnabled || asyncLatched || pendingCount <= 0 || viewProj == null) {
            pendingCount = 0;
            advanceDedupStamp();
            return;
        }
        if (!ensureGl()) {
            pendingCount = 0;
            advanceDedupStamp();
            return;
        }
        if (fences[ringIdx] != 0L) {
            // All 3 GPU slots are still in flight; skip without stalling
            pendingCount = 0;
            advanceDedupStamp();
            return;
        }

        int count = pendingCount;
        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            uploadBuf.clear();
            for (int i = 0; i < count; i++) {
                int o = i * 6;
                uploadBuf.putFloat((float) (pendingBounds[o] - camX));
                uploadBuf.putFloat((float) (pendingBounds[o + 1] - camY));
                uploadBuf.putFloat((float) (pendingBounds[o + 2] - camZ));
                uploadBuf.putFloat(0.0f);
                uploadBuf.putFloat((float) (pendingBounds[o + 3] - camX));
                uploadBuf.putFloat((float) (pendingBounds[o + 4] - camY));
                uploadBuf.putFloat((float) (pendingBounds[o + 5] - camZ));
                uploadBuf.putFloat(0.0f);
            }
            uploadBuf.flip();

            glBindBuffer(GL_SHADER_STORAGE_BUFFER, boxSsbos[ringIdx]);
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, uploadBuf);

            // hizTex + hizSampler are already bound on unit 15 by HiZPyramid.buildFromMainDepth()
            glUseProgram(queryProg);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, boxSsbos[ringIdx]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, outSsbos[ringIdx]);
            glUniform1i(locHiZTex, 15);
            glUniform1i(locCount, count);
            viewProj.get(VIEW_PROJ_TMP);
            glUniformMatrix4fv(locViewProjMat, false, VIEW_PROJ_TMP);
            glUniform2i(locHiZSize, hiZW, hiZH);
            glUniform1i(locMaxMip, mipCount - 1);
            glUniform1f(locDepthBias, QUERY_DEPTH_BIAS);

            glDispatchCompute((count + 63) / 64, 1, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);

            fences[ringIdx] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            System.arraycopy(pendingKind, 0, slotKinds[ringIdx], 0, count);
            System.arraycopy(pendingKey, 0, slotKeys[ringIdx], 0, count);
            slotCount[ringIdx] = count;
            slotSeq[ringIdx] = nextSeq++;
            slotFrameId[ringIdx] = frameId;
            slotCamX[ringIdx] = camX;
            slotCamY[ringIdx] = camY;
            slotCamZ[ringIdx] = camZ;
            slotCamYaw[ringIdx] = camYaw;
            slotCamPitch[ringIdx] = camPitch;
            ringIdx = (ringIdx + 1) % RING_SLOTS;

            winAsyncDispatches++;
            liveAsyncDispatches++;
        } catch (Throwable t) {
            liveErrors++;
            winErrors++;
            asyncLatched = true;
            cpuSkipAllowedThisFrame = false;
            Tangyuan.LOG.warn("[Tangyuan] Hi-Z async visibility query latched after error", t);
            closeGlOnly();
        } finally {
            pendingCount = 0;
            advanceDedupStamp();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, 0);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    // ---- GL initialization / teardown ----

    private static boolean ensureGl() {
        if (glReady) return true;
        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int shader = 0;
        int prog = 0;
        try {
            shader = glCreateShader(GL_COMPUTE_SHADER);
            if (shader == 0) throw new IllegalStateException("glCreateShader returned 0");
            glShaderSource(shader, QUERY_SHADER);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) {
                throw new IllegalStateException("HiZVisibility compile failed: " + glGetShaderInfoLog(shader));
            }
            prog = glCreateProgram();
            if (prog == 0) throw new IllegalStateException("glCreateProgram returned 0");
            glAttachShader(prog, shader);
            glLinkProgram(prog);
            if (glGetProgrami(prog, GL_LINK_STATUS) == 0) {
                throw new IllegalStateException("HiZVisibility link failed: " + glGetProgramInfoLog(prog));
            }
            queryProg = prog;
            prog = 0;

            locHiZTex = glGetUniformLocation(queryProg, "uHiZTex");
            locCount = glGetUniformLocation(queryProg, "uCount");
            locViewProjMat = glGetUniformLocation(queryProg, "uViewProjMat");
            locHiZSize = glGetUniformLocation(queryProg, "uHiZSize");
            locMaxMip = glGetUniformLocation(queryProg, "uMaxMip");
            locDepthBias = glGetUniformLocation(queryProg, "uDepthBias");

            long boxBytes = (long) MAX_QUERIES * BOX_STRIDE;
            long outBytes = (long) MAX_QUERIES * 4L;
            for (int i = 0; i < RING_SLOTS; i++) {
                boxSsbos[i] = glGenBuffers();
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, boxSsbos[i]);
                glBufferData(GL_SHADER_STORAGE_BUFFER, boxBytes, GL_STREAM_DRAW);
                outSsbos[i] = glGenBuffers();
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, outSsbos[i]);
                glBufferData(GL_SHADER_STORAGE_BUFFER, outBytes, GL_DYNAMIC_READ);
                fences[i] = 0L;
                slotCount[i] = 0;
            }
            uploadBuf = ByteBuffer.allocateDirect(MAX_QUERIES * BOX_STRIDE).order(ByteOrder.nativeOrder());
            readBuf = BufferUtils.createIntBuffer(MAX_QUERIES);
            vramBytesTotal = RING_SLOTS * (boxBytes + outBytes);
            ringIdx = 0;
            glReady = true;
            return true;
        } catch (Throwable t) {
            liveErrors++;
            winErrors++;
            asyncLatched = true;
            Tangyuan.LOG.warn("[Tangyuan] Hi-Z async visibility init failed; latched", t);
            closeGlOnly();
            return false;
        } finally {
            if (prog != 0) glDeleteProgram(prog);
            if (shader != 0) glDeleteShader(shader);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    private static void closeGlOnly() {
        for (int i = 0; i < RING_SLOTS; i++) {
            if (fences[i] != 0L) {
                glDeleteSync(fences[i]);
                fences[i] = 0L;
            }
            slotCount[i] = 0;
            if (boxSsbos[i] != 0) {
                glDeleteBuffers(boxSsbos[i]);
                boxSsbos[i] = 0;
            }
            if (outSsbos[i] != 0) {
                glDeleteBuffers(outSsbos[i]);
                outSsbos[i] = 0;
            }
        }
        if (queryProg != 0) {
            glDeleteProgram(queryProg);
            queryProg = 0;
        }
        uploadBuf = null;
        readBuf = null;
        vramBytesTotal = 0L;
        ringIdx = 0;
        glReady = false;
    }

    public static void close() {
        if (!RenderSystem.isOnRenderThread()) {
            Minecraft mc = Minecraft.m_91087_();
            if (mc != null) {
                RenderSystem.recordRenderCall(HiZVisibility::close);
            }
            return;
        }
        closeGlOnly();
        entityTable.clear();
        beTable.clear();
        boxTable.clear();
        pendingCount = 0;
        dispatchedThisFrame = false;
        hasVisResult = false;
        cpuSkipAllowedThisFrame = false;
        lastPruneFrame = 0L;
        advanceDedupStamp();
    }
}
