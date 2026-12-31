package tangyuan.gl;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.IntBuffer;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanWorldContext;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Current-frame exact POT Hi-Z depth pyramid (GL_R32F) and GL 4.3 compute-shader
 * indirect occlusion culling for Tangyuan rigid instanced draws.
 * Non-blocking 3-slot fence ring collects GPU cull counters with zero pipeline stalls.
 */
public final class HiZPyramid {
    public static final float DEFAULT_DEPTH_BIAS = 0.0005f;
    public static final float DEFAULT_BOX_PAD = 0.05f;
    private static final int TEX_UNIT = 15;
    private static final int RING_SLOTS = 3;

    private static final String PASS0_SHADER =
            "#version 430 core\n"
            + "layout(local_size_x = 16, local_size_y = 16, local_size_z = 1) in;\n"
            + "uniform sampler2D uDepthTex;\n"
            + "uniform ivec2 uSrcSize;\n"
            + "uniform ivec2 uDstSize;\n"
            + "layout(r32f, binding = 0) writeonly uniform image2D uMip0;\n"
            + "layout(r32f, binding = 1) writeonly uniform image2D uMip1;\n"
            + "layout(r32f, binding = 2) writeonly uniform image2D uMip2;\n"
            + "layout(r32f, binding = 3) writeonly uniform image2D uMip3;\n"
            + "layout(r32f, binding = 4) writeonly uniform image2D uMip4;\n"
            + "shared float sA[16][16];\n"
            + "shared float sB[8][8];\n"
            + "void main() {\n"
            + "    int lx = int(gl_LocalInvocationID.x);\n"
            + "    int ly = int(gl_LocalInvocationID.y);\n"
            + "    ivec2 wg = ivec2(gl_WorkGroupID.xy);\n"
            + "    ivec2 dst = ivec2(gl_GlobalInvocationID.xy);\n"
            + "    ivec2 p0 = (dst * uSrcSize) / uDstSize;\n"
            + "    ivec2 p1 = max(p0, min(uSrcSize - ivec2(1),\n"
            + "        ((dst + ivec2(1)) * uSrcSize + uDstSize - ivec2(1)) / uDstSize - ivec2(1)));\n"
            + "    float d0 = 0.0;\n"
            + "    for (int y = p0.y; y <= p1.y; y++) {\n"
            + "        for (int x = p0.x; x <= p1.x; x++) {\n"
            + "            d0 = max(d0, texelFetch(uDepthTex, ivec2(x, y), 0).r);\n"
            + "        }\n"
            + "    }\n"
            + "    imageStore(uMip0, dst, vec4(d0, 0.0, 0.0, 0.0));\n"
            + "    sA[ly][lx] = d0;\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    if (lx < 8 && ly < 8) {\n"
            + "        int x0 = lx << 1, y0 = ly << 1;\n"
            + "        float d1 = max(max(sA[y0][x0], sA[y0][x0 + 1]), max(sA[y0 + 1][x0], sA[y0 + 1][x0 + 1]));\n"
            + "        imageStore(uMip1, (wg << 3) + ivec2(lx, ly), vec4(d1, 0.0, 0.0, 0.0));\n"
            + "        sB[ly][lx] = d1;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    if (lx < 4 && ly < 4) {\n"
            + "        int x0 = lx << 1, y0 = ly << 1;\n"
            + "        float d2 = max(max(sB[y0][x0], sB[y0][x0 + 1]), max(sB[y0 + 1][x0], sB[y0 + 1][x0 + 1]));\n"
            + "        imageStore(uMip2, (wg << 2) + ivec2(lx, ly), vec4(d2, 0.0, 0.0, 0.0));\n"
            + "        sA[ly][lx] = d2;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    if (lx < 2 && ly < 2) {\n"
            + "        int x0 = lx << 1, y0 = ly << 1;\n"
            + "        float d3 = max(max(sA[y0][x0], sA[y0][x0 + 1]), max(sA[y0 + 1][x0], sA[y0 + 1][x0 + 1]));\n"
            + "        imageStore(uMip3, (wg << 1) + ivec2(lx, ly), vec4(d3, 0.0, 0.0, 0.0));\n"
            + "        sB[ly][lx] = d3;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    if (lx == 0 && ly == 0) {\n"
            + "        float d4 = max(max(sB[0][0], sB[0][1]), max(sB[1][0], sB[1][1]));\n"
            + "        imageStore(uMip4, wg, vec4(d4, 0.0, 0.0, 0.0));\n"
            + "    }\n"
            + "}\n";

    private static final String PASS1_SHADER =
            "#version 430 core\n"
            + "layout(local_size_x = 32, local_size_y = 16, local_size_z = 1) in;\n"
            + "uniform sampler2D uHiZTex;\n"
            + "uniform ivec2 uMip4Size;\n"
            + "uniform int uMipCount;\n"
            + "layout(r32f, binding = 0) writeonly uniform image2D uMip5;\n"
            + "layout(r32f, binding = 1) writeonly uniform image2D uMip6;\n"
            + "layout(r32f, binding = 2) writeonly uniform image2D uMip7;\n"
            + "layout(r32f, binding = 3) writeonly uniform image2D uMip8;\n"
            + "layout(r32f, binding = 4) writeonly uniform image2D uMip9;\n"
            + "layout(r32f, binding = 5) writeonly uniform image2D uMip10;\n"
            + "shared float sA[16][32];\n"
            + "shared float sB[8][16];\n"
            + "void main() {\n"
            + "    int lx = int(gl_LocalInvocationID.x);\n"
            + "    int ly = int(gl_LocalInvocationID.y);\n"
            + "    int w4 = uMip4Size.x, h4 = uMip4Size.y;\n"
            + "    int w5 = max(1, w4 >> 1), h5 = max(1, h4 >> 1);\n"
            + "    if (5 < uMipCount && lx < w5 && ly < h5) {\n"
            + "        int x0 = min(lx << 1, w4 - 1), y0 = min(ly << 1, h4 - 1);\n"
            + "        int x1 = min(x0 + 1, w4 - 1), y1 = min(y0 + 1, h4 - 1);\n"
            + "        float d = max(\n"
            + "            max(texelFetch(uHiZTex, ivec2(x0, y0), 4).r, texelFetch(uHiZTex, ivec2(x1, y0), 4).r),\n"
            + "            max(texelFetch(uHiZTex, ivec2(x0, y1), 4).r, texelFetch(uHiZTex, ivec2(x1, y1), 4).r));\n"
            + "        imageStore(uMip5, ivec2(lx, ly), vec4(d, 0.0, 0.0, 0.0));\n"
            + "        sA[ly][lx] = d;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    int w6 = max(1, w5 >> 1), h6 = max(1, h5 >> 1);\n"
            + "    if (6 < uMipCount && lx < w6 && ly < h6) {\n"
            + "        int x0 = min(lx << 1, w5 - 1), y0 = min(ly << 1, h5 - 1);\n"
            + "        int x1 = min(x0 + 1, w5 - 1), y1 = min(y0 + 1, h5 - 1);\n"
            + "        float d = max(max(sA[y0][x0], sA[y0][x1]), max(sA[y1][x0], sA[y1][x1]));\n"
            + "        imageStore(uMip6, ivec2(lx, ly), vec4(d, 0.0, 0.0, 0.0));\n"
            + "        sB[ly][lx] = d;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    int w7 = max(1, w6 >> 1), h7 = max(1, h6 >> 1);\n"
            + "    if (7 < uMipCount && lx < w7 && ly < h7) {\n"
            + "        int x0 = min(lx << 1, w6 - 1), y0 = min(ly << 1, h6 - 1);\n"
            + "        int x1 = min(x0 + 1, w6 - 1), y1 = min(y0 + 1, h6 - 1);\n"
            + "        float d = max(max(sB[y0][x0], sB[y0][x1]), max(sB[y1][x0], sB[y1][x1]));\n"
            + "        imageStore(uMip7, ivec2(lx, ly), vec4(d, 0.0, 0.0, 0.0));\n"
            + "        sA[ly][lx] = d;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    int w8 = max(1, w7 >> 1), h8 = max(1, h7 >> 1);\n"
            + "    if (8 < uMipCount && lx < w8 && ly < h8) {\n"
            + "        int x0 = min(lx << 1, w7 - 1), y0 = min(ly << 1, h7 - 1);\n"
            + "        int x1 = min(x0 + 1, w7 - 1), y1 = min(y0 + 1, h7 - 1);\n"
            + "        float d = max(max(sA[y0][x0], sA[y0][x1]), max(sA[y1][x0], sA[y1][x1]));\n"
            + "        imageStore(uMip8, ivec2(lx, ly), vec4(d, 0.0, 0.0, 0.0));\n"
            + "        sB[ly][lx] = d;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    int w9 = max(1, w8 >> 1), h9 = max(1, h8 >> 1);\n"
            + "    if (9 < uMipCount && lx < w9 && ly < h9) {\n"
            + "        int x0 = min(lx << 1, w8 - 1), y0 = min(ly << 1, h8 - 1);\n"
            + "        int x1 = min(x0 + 1, w8 - 1), y1 = min(y0 + 1, h8 - 1);\n"
            + "        float d = max(max(sB[y0][x0], sB[y0][x1]), max(sB[y1][x0], sB[y1][x1]));\n"
            + "        imageStore(uMip9, ivec2(lx, ly), vec4(d, 0.0, 0.0, 0.0));\n"
            + "        sA[ly][lx] = d;\n"
            + "    }\n"
            + "    memoryBarrierShared();\n"
            + "    barrier();\n"
            + "    int w10 = max(1, w9 >> 1), h10 = max(1, h9 >> 1);\n"
            + "    if (10 < uMipCount && lx < w10 && ly < h10) {\n"
            + "        int x0 = min(lx << 1, w9 - 1), y0 = min(ly << 1, h9 - 1);\n"
            + "        int x1 = min(x0 + 1, w9 - 1), y1 = min(y0 + 1, h9 - 1);\n"
            + "        float d = max(max(sA[y0][x0], sA[y0][x1]), max(sA[y1][x0], sA[y1][x1]));\n"
            + "        imageStore(uMip10, ivec2(lx, ly), vec4(d, 0.0, 0.0, 0.0));\n"
            + "    }\n"
            + "}\n";

    private static final String CULL_SHADER =
            "#version 430 core\n"
            + "layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;\n"
            + "struct DrawCmd { uint count; uint instanceCount; uint first; uint baseInstance; };\n"
            + "struct Meta { float minX; float minY; float minZ; uint cmdIdx; float maxX; float maxY; float maxZ; uint pad; };\n"
            + "layout(std430, binding = 0) readonly buffer SrcInstances { uint srcInst[]; };\n"
            + "layout(std430, binding = 1) writeonly buffer DstInstances { uint dstInst[]; };\n"
            + "layout(std430, binding = 2) buffer DrawCommands { DrawCmd cmds[]; };\n"
            + "layout(std430, binding = 3) readonly buffer CullMeta { Meta metas[]; };\n"
            + "layout(std430, binding = 4) buffer CullStats { uint culledHiZ; uint culledFrustum; };\n"
            + "uniform sampler2D uHiZTex;\n"
            + "uniform int uItemCount;\n"
            + "uniform int uBaseInstSlot;\n"
            + "uniform int uBaseCmdIdx;\n"
            + "uniform int uInstUints;\n"
            + "uniform mat4 uProjMat;\n"
            + "uniform ivec2 uHiZSize;\n"
            + "uniform int uMaxMip;\n"
            + "uniform float uDepthBias;\n"
            + "uniform float uBoxPad;\n"
            + "void main() {\n"
            + "    uint idx = gl_GlobalInvocationID.x;\n"
            + "    if (idx >= uint(uItemCount)) return;\n"
            + "    uint srcSlot = uint(uBaseInstSlot) + idx;\n"
            + "    uint stride = uint(uInstUints);\n"
            + "    uint o = srcSlot * stride;\n"
            + "    mat4 mv = mat4(\n"
            + "        uintBitsToFloat(srcInst[o + 0u]),  uintBitsToFloat(srcInst[o + 1u]),  uintBitsToFloat(srcInst[o + 2u]),  0.0,\n"
            + "        uintBitsToFloat(srcInst[o + 4u]),  uintBitsToFloat(srcInst[o + 5u]),  uintBitsToFloat(srcInst[o + 6u]),  0.0,\n"
            + "        uintBitsToFloat(srcInst[o + 8u]),  uintBitsToFloat(srcInst[o + 9u]),  uintBitsToFloat(srcInst[o + 10u]), 0.0,\n"
            + "        uintBitsToFloat(srcInst[o + 12u]), uintBitsToFloat(srcInst[o + 13u]), uintBitsToFloat(srcInst[o + 14u]), 1.0\n"
            + "    );\n"
            + "    vec3 bmin = vec3(metas[srcSlot].minX, metas[srcSlot].minY, metas[srcSlot].minZ) - vec3(uBoxPad);\n"
            + "    vec3 bmax = vec3(metas[srcSlot].maxX, metas[srcSlot].maxY, metas[srcSlot].maxZ) + vec3(uBoxPad);\n"
            + "    mat4 mvp = uProjMat * mv;\n"
            + "    bool nearStraddle = false;\n"
            + "    float minX = 1e9, maxX = -1e9, minY = 1e9, maxY = -1e9, minZ = 1e9;\n"
            + "    for (int ci = 0; ci < 8; ci++) {\n"
            + "        vec3 c = vec3(\n"
            + "            ((ci & 1) != 0) ? bmax.x : bmin.x,\n"
            + "            ((ci & 2) != 0) ? bmax.y : bmin.y,\n"
            + "            ((ci & 4) != 0) ? bmax.z : bmin.z\n"
            + "        );\n"
            + "        vec4 clip = mvp * vec4(c, 1.0);\n"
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
            + "    bool frustumRejected = false;\n"
            + "    if (!nearStraddle) {\n"
            + "        if (maxX < -1.0 || minX > 1.0 || maxY < -1.0 || minY > 1.0 || minZ > 1.0) {\n"
            + "            visible = false;\n"
            + "            frustumRejected = true;\n"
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
            + "    if (visible) {\n"
            + "        uint absCmd = uint(uBaseCmdIdx) + metas[srcSlot].cmdIdx;\n"
            + "        uint localSlot = atomicAdd(cmds[absCmd].instanceCount, 1u);\n"
            + "        uint dstSlot = cmds[absCmd].baseInstance + localSlot;\n"
            + "        uint d = dstSlot * stride;\n"
            + "        for (uint k = 0u; k < stride; k++) {\n"
            + "            dstInst[d + k] = srcInst[o + k];\n"
            + "        }\n"
            + "    } else {\n"
            + "        if (frustumRejected) {\n"
            + "            atomicAdd(culledFrustum, 1u);\n"
            + "        } else {\n"
            + "            atomicAdd(culledHiZ, 1u);\n"
            + "        }\n"
            + "    }\n"
            + "}\n";

    // Runtime toggle / latch state
    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile boolean shaderEnabled = true;
    private static volatile boolean shaderOverrideActive;
    private static volatile boolean latched;

    // Render-thread GL resources
    private static boolean glReady;
    private static boolean pyramidReady;
    private static int pass0Prog;
    private static int locPass0DepthTex = -1, locPass0SrcSize = -1, locPass0DstSize = -1;
    private static int pass1Prog;
    private static int locPass1HiZTex = -1, locPass1Mip4Size = -1, locPass1MipCount = -1;
    private static int cullProg;
    private static int locCullHiZTex = -1, locCullItemCount = -1, locCullBaseInstSlot = -1, locCullBaseCmdIdx = -1;
    private static int locCullInstUints = -1;
    private static int locCullProjMat = -1, locCullHiZSize = -1, locCullMaxMip = -1;
    private static int locCullDepthBias = -1, locCullBoxPad = -1;

    private static int depthSampler;
    private static int hizSampler;
    private static int hizTex;
    private static int hiZW;
    private static int hiZH;
    private static int mipCount;
    private static long vramBytesTotal;

    // 3-slot fence-synced counter SSBO ring
    private static final int[] counterSsbos = new int[RING_SLOTS];
    private static final long[] fences = new long[RING_SLOTS];
    private static final int[] slotTested = new int[RING_SLOTS];
    private static int ringIdx;
    private static boolean slotDirty;
    private static IntBuffer ioBuf;
    private static final float[] PROJ_TMP = new float[16];

    // Live totals (survive sampling windows; cleared only on explicit reset)
    private static volatile long liveBuilds;
    private static volatile long liveSkippedFbo;
    private static volatile long liveDispatches;
    private static volatile long liveTested;
    private static volatile long liveCulled;
    private static volatile long liveCulledHiZ;
    private static volatile long liveCulledFrustum;
    private static volatile long liveErrors;

    // Window totals (cleared on beginWindow)
    private static volatile long winBuilds;
    private static volatile long winSkippedFbo;
    private static volatile long winBuildNs;
    private static volatile long winDispatches;
    private static volatile long winTested;
    private static volatile long winCulled;
    private static volatile long winCulledHiZ;
    private static volatile long winCulledFrustum;
    private static volatile long winErrors;

    public record Snapshot(
            boolean enabled,
            boolean latched,
            int width,
            int height,
            int mips,
            long vramBytes,
            long builds,
            long skippedFbo,
            long buildNs,
            long dispatches,
            long tested,
            long culled,
            long culledHiZ,
            long culledFrustum,
            long errors
    ) {
        public double cullRatePct() {
            return tested > 0L ? (100.0 * (double) culled / (double) tested) : 0.0;
        }
        public double hizCullRatePct() {
            return tested > 0L ? (100.0 * (double) culledHiZ / (double) tested) : 0.0;
        }
    }

    private HiZPyramid() {
    }

    // ---- Pure-Java POT sizing & footprint math (tested by HiZMathCheck) ----

    public static int prevPow2(int v) {
        return v <= 1 ? 1 : Integer.highestOneBit(v);
    }

    public static int computeHiZWidth(int srcW) {
        return Math.max(16, Math.min(1024, prevPow2(srcW)));
    }

    public static int computeHiZHeight(int srcH) {
        return Math.max(16, Math.min(512, prevPow2(srcH)));
    }

    public static int computeMipLevels(int w, int h) {
        return 1 + (31 - Integer.numberOfLeadingZeros(Math.max(1, Math.max(w, h))));
    }

    public static long computeVramBytes(int w, int h, int mips) {
        long bytes = 0L;
        for (int m = 0; m < mips; m++) {
            long mw = Math.max(1, w >> m);
            long mh = Math.max(1, h >> m);
            bytes += 4L * mw * mh;
        }
        return bytes;
    }

    public static int footprintStart(int dst, int srcSize, int dstSize) {
        return (dst * srcSize) / dstSize;
    }

    public static int footprintEndInclusive(int dst, int srcSize, int dstSize) {
        int start = footprintStart(dst, srcSize, dstSize);
        int end = ((dst + 1) * srcSize + dstSize - 1) / dstSize - 1;
        return Math.max(start, Math.min(srcSize - 1, end));
    }

    // ---- Config / Command / Telemetry API ----

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.hizOcclusionEnabled();
        }
        if (!shaderOverrideActive) {
            shaderEnabled = Settings.shaderHiZOcclusionEnabled();
        }
        return enabled;
    }

    public static boolean isShaderHiZConfigured() {
        return shaderEnabled;
    }

    public static boolean isShaderHiZEnabled() {
        return enabled && shaderEnabled;
    }

    public static boolean isShaderHiZAllowed() {
        return enabled && !latched && shaderEnabled && IrisBridge.hasDepthTextureSupport();
    }

    public static void setRuntimeShaderEnabled(boolean on) {
        shaderOverrideActive = true;
        shaderEnabled = on;
        try {
            Settings.SHADER_HIZ_OCCLUSION.set(on);
        } catch (Throwable ignored) {
        }
        if (!on) {
            pyramidReady = false;
            HiZVisibility.onHiZDisabledOrReset();
        }
    }

    /** Explicit runtime toggle from /tangyuan hiz on|off. Returns true if safety latch was cleared. */
    public static boolean setRuntimeEnabled(boolean on) {
        overrideActive = true;
        boolean changed = enabled != on;
        boolean clearedLatch = false;
        if (changed && latched) {
            latched = false;
            clearedLatch = true;
        }
        enabled = on;
        try {
            Settings.HIZ_OCCLUSION.set(on);
        } catch (Throwable ignored) {
        }
        if (!on) {
            pyramidReady = false;
            HiZVisibility.onHiZDisabledOrReset();
        }
        return clearedLatch;
    }

    public static void resetCountersAndLatch() {
        latched = false;
        liveBuilds = 0L;
        liveSkippedFbo = 0L;
        liveDispatches = 0L;
        liveTested = 0L;
        liveCulled = 0L;
        liveCulledHiZ = 0L;
        liveCulledFrustum = 0L;
        liveErrors = 0L;
        HiZVisibility.resetCountersAndLatch();
    }

    public static boolean isEnabled() { return enabled; }
    public static boolean isLatched() { return latched; }
    public static boolean isReady() { return pyramidReady && enabled && !latched && glReady; }
    public static int width() { return hiZW; }
    public static int height() { return hiZH; }
    public static int mipLevels() { return mipCount; }
    public static long vramBytes() { return vramBytesTotal + HiZVisibility.vramBytes(); }
    public static long liveBuilds() { return liveBuilds; }
    public static long liveSkippedFbo() { return liveSkippedFbo; }
    public static long liveDispatches() { return liveDispatches; }
    public static long liveTested() { return liveTested; }
    public static long liveCulled() { return liveCulled; }
    public static long liveCulledHiZ() { return liveCulledHiZ; }
    public static long liveCulledFrustum() { return liveCulledFrustum; }
    public static long liveErrors() { return liveErrors; }

    public static double liveCullRate() {
        long t = liveTested;
        return t > 0L ? (double) liveCulled / (double) t : -1.0;
    }

    public static void beginWindow() {
        winBuilds = 0L;
        winSkippedFbo = 0L;
        winBuildNs = 0L;
        winDispatches = 0L;
        winTested = 0L;
        winCulled = 0L;
        winCulledHiZ = 0L;
        winCulledFrustum = 0L;
        winErrors = 0L;
    }

    public static Snapshot snapshot() {
        return new Snapshot(
                enabled,
                latched,
                hiZW,
                hiZH,
                mipCount,
                vramBytesTotal,
                winBuilds,
                winSkippedFbo,
                winBuildNs,
                winDispatches,
                winTested,
                winCulled,
                winCulledHiZ,
                winCulledFrustum,
                winErrors
        );
    }

    // ---- Frame lifecycle ----

    public static void onWorldFrameBegin() {
        pyramidReady = false;
        slotDirty = false;
        if (!glReady || !RenderSystem.isOnRenderThread()) return;
        pollCompletedCounters();
    }

    public static void onWorldFrameEnd() {
        if (glReady && slotDirty && RenderSystem.isOnRenderThread()) {
            if (fences[ringIdx] != 0L) {
                glDeleteSync(fences[ringIdx]);
            }
            fences[ringIdx] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            ringIdx = (ringIdx + 1) % RING_SLOTS;
        }
        slotDirty = false;
        pyramidReady = false;
        HiZVisibility.onWorldFrameEnd();
    }

    private static void pollCompletedCounters() {
        if (ioBuf == null) return;
        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            for (int i = 0; i < RING_SLOTS; i++) {
                long f = fences[i];
                if (f == 0L) continue;
                int status = glClientWaitSync(f, 0, 0L);
                if (status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED) {
                    glBindBuffer(GL_SHADER_STORAGE_BUFFER, counterSsbos[i]);
                    ioBuf.clear();
                    glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, ioBuf);
                    long hizCulled = Integer.toUnsignedLong(ioBuf.get(0));
                    long frustumCulled = Integer.toUnsignedLong(ioBuf.get(1));
                    long culled = hizCulled + frustumCulled;
                    long tested = Integer.toUnsignedLong(slotTested[i]);
                    liveCulled += culled;
                    liveCulledHiZ += hizCulled;
                    liveCulledFrustum += frustumCulled;
                    liveTested += tested;
                    winCulled += culled;
                    winCulledHiZ += hizCulled;
                    winCulledFrustum += frustumCulled;
                    winTested += tested;
                    glDeleteSync(f);
                    fences[i] = 0L;
                    slotTested[i] = 0;
                } else if (status == GL_WAIT_FAILED) {
                    glDeleteSync(f);
                    fences[i] = 0L;
                    slotTested[i] = 0;
                }
            }
        } finally {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    // ---- GL initialization / teardown ----

    private static int compileComputeProgram(String name, String src) {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        if (shader == 0) {
            throw new IllegalStateException("glCreateShader(GL_COMPUTE_SHADER) returned 0 for " + name);
        }
        int prog = 0;
        try {
            glShaderSource(shader, src);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) {
                String log = glGetShaderInfoLog(shader);
                throw new IllegalStateException(name + " compile failed: " + log);
            }
            prog = glCreateProgram();
            if (prog == 0) {
                throw new IllegalStateException("glCreateProgram returned 0 for " + name);
            }
            glAttachShader(prog, shader);
            glLinkProgram(prog);
            if (glGetProgrami(prog, GL_LINK_STATUS) == 0) {
                String log = glGetProgramInfoLog(prog);
                throw new IllegalStateException(name + " link failed: " + log);
            }
            int linked = prog;
            prog = 0;
            return linked;
        } finally {
            if (prog != 0) glDeleteProgram(prog);
            glDeleteShader(shader);
        }
    }

    private static boolean ensureGl() {
        if (glReady) return true;
        if (!GlCapabilitiesGuard.isSupported()) return false;

        int maxImageUnits = glGetInteger(GL_MAX_IMAGE_UNITS);
        int maxComputeImages = glGetInteger(GL_MAX_COMPUTE_IMAGE_UNIFORMS);
        if (maxImageUnits < 6 || maxComputeImages < 6) {
            latched = true;
            Tangyuan.LOG.info("[Tangyuan] Hi-Z occlusion culling disabled: need >= 6 image units (units={}, compute={})",
                    maxImageUnits, maxComputeImages);
            return false;
        }

        int prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            pass0Prog = compileComputeProgram("HiZPass0", PASS0_SHADER);
            locPass0DepthTex = glGetUniformLocation(pass0Prog, "uDepthTex");
            locPass0SrcSize = glGetUniformLocation(pass0Prog, "uSrcSize");
            locPass0DstSize = glGetUniformLocation(pass0Prog, "uDstSize");

            pass1Prog = compileComputeProgram("HiZPass1", PASS1_SHADER);
            locPass1HiZTex = glGetUniformLocation(pass1Prog, "uHiZTex");
            locPass1Mip4Size = glGetUniformLocation(pass1Prog, "uMip4Size");
            locPass1MipCount = glGetUniformLocation(pass1Prog, "uMipCount");

            cullProg = compileComputeProgram("HiZCull", CULL_SHADER);
            locCullHiZTex = glGetUniformLocation(cullProg, "uHiZTex");
            locCullItemCount = glGetUniformLocation(cullProg, "uItemCount");
            locCullBaseInstSlot = glGetUniformLocation(cullProg, "uBaseInstSlot");
            locCullBaseCmdIdx = glGetUniformLocation(cullProg, "uBaseCmdIdx");
            locCullInstUints = glGetUniformLocation(cullProg, "uInstUints");
            locCullProjMat = glGetUniformLocation(cullProg, "uProjMat");
            locCullHiZSize = glGetUniformLocation(cullProg, "uHiZSize");
            locCullMaxMip = glGetUniformLocation(cullProg, "uMaxMip");
            locCullDepthBias = glGetUniformLocation(cullProg, "uDepthBias");
            locCullBoxPad = glGetUniformLocation(cullProg, "uBoxPad");

            // Non-mipmap GL_NEAREST sampler for single-level main depth texture
            depthSampler = glGenSamplers();
            glSamplerParameteri(depthSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glSamplerParameteri(depthSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glSamplerParameteri(depthSampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(depthSampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(depthSampler, GL_TEXTURE_COMPARE_MODE, GL_NONE);

            // Mipmap GL_NEAREST sampler for immutable mipmapped Hi-Z pyramid
            hizSampler = glGenSamplers();
            glSamplerParameteri(hizSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
            glSamplerParameteri(hizSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glSamplerParameteri(hizSampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(hizSampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(hizSampler, GL_TEXTURE_COMPARE_MODE, GL_NONE);

            ioBuf = BufferUtils.createIntBuffer(2);
            ioBuf.put(0, 0).put(1, 0);
            for (int i = 0; i < RING_SLOTS; i++) {
                counterSsbos[i] = glGenBuffers();
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, counterSsbos[i]);
                glBufferData(GL_SHADER_STORAGE_BUFFER, 8L, GL_DYNAMIC_READ);
                ioBuf.clear();
                glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, ioBuf);
                fences[i] = 0L;
                slotTested[i] = 0;
            }
            ringIdx = 0;
            slotDirty = false;
            glReady = true;
            return true;
        } catch (Throwable t) {
            liveErrors++;
            winErrors++;
            latched = true;
            Tangyuan.LOG.warn("[Tangyuan] Hi-Z occlusion culling latched after GL init failure", t);
            close();
            return false;
        } finally {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    private static void ensurePyramidStorage(int targetW, int targetH) {
        if (hizTex != 0 && hiZW == targetW && hiZH == targetH) return;
        if (hizTex != 0) {
            glDeleteTextures(hizTex);
            hizTex = 0;
        }
        int mips = computeMipLevels(targetW, targetH);
        hizTex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, hizTex);
        glTexStorage2D(GL_TEXTURE_2D, mips, GL_R32F, targetW, targetH);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL, 0);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, mips - 1);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        hiZW = targetW;
        hiZH = targetH;
        mipCount = mips;
        vramBytesTotal = computeVramBytes(targetW, targetH, mips) + RING_SLOTS * 8L;
    }

    public static void close() {
        if (!RenderSystem.isOnRenderThread()) {
            Minecraft mc = Minecraft.m_91087_();
            if (mc != null) {
                RenderSystem.recordRenderCall(HiZPyramid::close);
            }
            return;
        }
        pyramidReady = false;
        slotDirty = false;
        for (int i = 0; i < RING_SLOTS; i++) {
            if (fences[i] != 0L) {
                glDeleteSync(fences[i]);
                fences[i] = 0L;
            }
            slotTested[i] = 0;
            if (counterSsbos[i] != 0) {
                glDeleteBuffers(counterSsbos[i]);
                counterSsbos[i] = 0;
            }
        }
        if (hizTex != 0) {
            glDeleteTextures(hizTex);
            hizTex = 0;
        }
        if (depthSampler != 0) {
            glDeleteSamplers(depthSampler);
            depthSampler = 0;
        }
        if (hizSampler != 0) {
            glDeleteSamplers(hizSampler);
            hizSampler = 0;
        }
        if (pass0Prog != 0) {
            glDeleteProgram(pass0Prog);
            pass0Prog = 0;
        }
        if (pass1Prog != 0) {
            glDeleteProgram(pass1Prog);
            pass1Prog = 0;
        }
        if (cullProg != 0) {
            glDeleteProgram(cullProg);
            cullProg = 0;
        }
        hiZW = hiZH = mipCount = 0;
        vramBytesTotal = 0L;
        ringIdx = 0;
        glReady = false;
        ioBuf = null;
        HiZVisibility.close();
    }

    // ---- Pass 1: Build current-frame Hi-Z pyramid from main or Oculus G-Buffer depth buffer ----

    public static void buildFromMainDepth() {
        syncFromConfigIfNotOverridden();
        if (!enabled || latched) return;
        if (!GlCapabilitiesGuard.isSupported()) return;
        if (TangyuanWorldContext.isShadowPass()) return;
        boolean shaderActive = TangyuanWorldContext.isShaderPackActive();
        if (shaderActive && !isShaderHiZAllowed()) return;
        if (!RenderSystem.isOnRenderThread()) return;
        if (!ensureGl()) return;

        int srcW, srcH, depthTexId, restoreDrawFbo;
        if (shaderActive) {
            depthTexId = IrisBridge.currentDepthTexture();
            srcW = IrisBridge.currentDepthWidth();
            srcH = IrisBridge.currentDepthHeight();
            if (depthTexId <= 0 || srcW <= 0 || srcH <= 0 || !glIsTexture(depthTexId)) {
                winSkippedFbo++;
                liveSkippedFbo++;
                return;
            }
            restoreDrawFbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        } else {
            Minecraft mc = Minecraft.m_91087_();
            RenderTarget rt = (mc != null) ? mc.m_91385_() : null;
            if (rt == null || rt.m_83980_() <= 0 || rt.f_83915_ <= 0 || rt.f_83916_ <= 0) return;

            // Exact FBO identity gate in vanilla mode: refuse to sample offscreen FBOs
            int fboId = rt.f_83920_;
            if (glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != fboId) {
                winSkippedFbo++;
                liveSkippedFbo++;
                return;
            }
            restoreDrawFbo = fboId;
            srcW = rt.f_83915_;
            srcH = rt.f_83916_;
            depthTexId = rt.m_83980_();
        }

        long t0 = System.nanoTime();
        int targetW = computeHiZWidth(srcW);
        int targetH = computeHiZHeight(srcH);

        int prevReadFbo = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int prevProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int prevActiveTex = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0 + TEX_UNIT);
        int prevTex15 = glGetInteger(GL_TEXTURE_BINDING_2D);
        int prevSampler15 = glGetInteger(GL_SAMPLER_BINDING);
        try {
            // Unbind FBO while sampling its depth attachment to prevent feedback hazards
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            ensurePyramidStorage(targetW, targetH);

            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);

            // Pass 0: main depth -> Mip 0, 1, 2, 3, 4 in one shared-memory dispatch
            glUseProgram(pass0Prog);
            glBindTexture(GL_TEXTURE_2D, depthTexId);
            glBindSampler(TEX_UNIT, depthSampler);
            glUniform1i(locPass0DepthTex, TEX_UNIT);
            glUniform2i(locPass0SrcSize, srcW, srcH);
            glUniform2i(locPass0DstSize, targetW, targetH);
            for (int m = 0; m < 5; m++) {
                glBindImageTexture(m, hizTex, m, false, 0, GL_WRITE_ONLY, GL_R32F);
            }
            glDispatchCompute(targetW >> 4, targetH >> 4, 1);

            // Switch unit 15 to Hi-Z pyramid for Pass 1 & HiZVisibility
            glBindTexture(GL_TEXTURE_2D, hizTex);
            glBindSampler(TEX_UNIT, hizSampler);

            // Pass 1: Mip 4 -> Mip 5..mipCount-1 in one single workgroup
            if (mipCount > 5) {
                glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
                glUseProgram(pass1Prog);
                glUniform1i(locPass1HiZTex, TEX_UNIT);
                glUniform2i(locPass1Mip4Size, targetW >> 4, targetH >> 4);
                glUniform1i(locPass1MipCount, mipCount);
                for (int b = 0; b < 6; b++) {
                    int mip = 5 + b;
                    if (mip < mipCount) {
                        glBindImageTexture(b, hizTex, mip, false, 0, GL_WRITE_ONLY, GL_R32F);
                    } else {
                        glBindImageTexture(b, 0, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
                    }
                }
                glDispatchCompute(1, 1, 1);
            }
            for (int b = 0; b < 6; b++) {
                glBindImageTexture(b, 0, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
            }
            glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT);
            if (TangyuanWorldContext.hasWorldFrustum()) {
                HiZVisibility.dispatchInsideHiZBuild(
                        TangyuanWorldContext.viewProjMatrix(),
                        TangyuanWorldContext.mainFrameId(),
                        TangyuanWorldContext.cameraX(),
                        TangyuanWorldContext.cameraY(),
                        TangyuanWorldContext.cameraZ(),
                        TangyuanWorldContext.cameraYaw(),
                        TangyuanWorldContext.cameraPitch(),
                        targetW, targetH, mipCount, hizTex, hizSampler
                );
            }
            pyramidReady = true;
            winBuilds++;
            liveBuilds++;
            winBuildNs += (System.nanoTime() - t0);
        } catch (Throwable t) {
            pyramidReady = false;
            liveErrors++;
            winErrors++;
            latched = true;
            Tangyuan.LOG.warn("[Tangyuan] Hi-Z build failed; occlusion culling latched", t);
            close();
        } finally {
            for (int b = 0; b < 6; b++) {
                glBindImageTexture(b, 0, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
            }
            glActiveTexture(GL_TEXTURE0 + TEX_UNIT);
            glBindTexture(GL_TEXTURE_2D, prevTex15);
            glBindSampler(TEX_UNIT, prevSampler15);
            glActiveTexture(prevActiveTex);
            glUseProgram(prevProgram);
            if (prevReadFbo == restoreDrawFbo) {
                glBindFramebuffer(GL_FRAMEBUFFER, restoreDrawFbo);
            } else {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, restoreDrawFbo);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, prevReadFbo);
            }
        }
    }

    // ---- Pass 2: GPU compute shader indirect occlusion cull ----

    /**
     * Dispatches the GL 4.3 compute cull shader for 76B (19-uint) vanilla Resident instances.
     */
    public static boolean cullRigidIndirect(
            int srcInstSsbo,
            int dstInstSsbo,
            int drawCmdSsbo,
            int cullMetaSsbo,
            int itemCount,
            int baseInstSlot,
            int baseCmdIdx,
            Matrix4f projMat,
            boolean trustCallerState
    ) {
        return cullRigidIndirect(srcInstSsbo, dstInstSsbo, drawCmdSsbo, cullMetaSsbo,
                itemCount, baseInstSlot, baseCmdIdx, 19, projMat, trustCallerState);
    }

    /**
     * Dispatches the GL 4.3 compute cull shader to compact visible instances from {@code srcInstSsbo}
     * into {@code dstInstSsbo} and increment {@code drawCmdSsbo[baseCmdIdx + cmdIdx].instanceCount}.
     * {@code instUints} is 19 for 76B Vanilla Resident instances or 21 for 84B IrisResident instances.
     * Returns {@code false} if culling was skipped or failed (caller must fall back to unculled upload).
     */
    public static boolean cullRigidIndirect(
            int srcInstSsbo,
            int dstInstSsbo,
            int drawCmdSsbo,
            int cullMetaSsbo,
            int itemCount,
            int baseInstSlot,
            int baseCmdIdx,
            int instUints,
            Matrix4f projMat,
            boolean trustCallerState
    ) {
        if (!isReady() || itemCount <= 0 || instUints < 16 || projMat == null || hizTex == 0) return false;
        if (srcInstSsbo == 0 || dstInstSsbo == 0 || drawCmdSsbo == 0 || cullMetaSsbo == 0) return false;
        // Never overwrite an in-flight GPU counter slot
        if (fences[ringIdx] != 0L) return false;

        int prevProgram = 0, prevActiveTex = 0, prevSsbo = 0;
        int prevSsbo0 = 0, prevSsbo1 = 0, prevSsbo2 = 0, prevSsbo3 = 0, prevSsbo4 = 0;
        int prevTex15 = 0, prevSampler15 = 0;
        if (!trustCallerState) {
            prevProgram = glGetInteger(GL_CURRENT_PROGRAM);
            prevActiveTex = glGetInteger(GL_ACTIVE_TEXTURE);
            prevSsbo = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
            prevSsbo0 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
            prevSsbo1 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 1);
            prevSsbo2 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 2);
            prevSsbo3 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 3);
            prevSsbo4 = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 4);
            glActiveTexture(GL_TEXTURE0 + TEX_UNIT);
            prevTex15 = glGetInteger(GL_TEXTURE_BINDING_2D);
            prevSampler15 = glGetInteger(GL_SAMPLER_BINDING);
        }
        try {
            int counterSsbo = counterSsbos[ringIdx];
            if (!slotDirty) {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, counterSsbo);
                ioBuf.put(0, 0).put(1, 0);
                ioBuf.clear();
                glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, ioBuf);
                slotTested[ringIdx] = 0;
                slotDirty = true;
            }

            glUseProgram(cullProg);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, srcInstSsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, dstInstSsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, drawCmdSsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, cullMetaSsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, counterSsbo);

            glActiveTexture(GL_TEXTURE0 + TEX_UNIT);
            glBindTexture(GL_TEXTURE_2D, hizTex);
            glBindSampler(TEX_UNIT, hizSampler);

            glUniform1i(locCullHiZTex, TEX_UNIT);
            glUniform1i(locCullItemCount, itemCount);
            glUniform1i(locCullBaseInstSlot, baseInstSlot);
            glUniform1i(locCullBaseCmdIdx, baseCmdIdx);
            glUniform1i(locCullInstUints, instUints);
            projMat.get(PROJ_TMP);
            glUniformMatrix4fv(locCullProjMat, false, PROJ_TMP);
            glUniform2i(locCullHiZSize, hiZW, hiZH);
            glUniform1i(locCullMaxMip, mipCount - 1);
            glUniform1f(locCullDepthBias, DEFAULT_DEPTH_BIAS);
            glUniform1f(locCullBoxPad, DEFAULT_BOX_PAD);

            glDispatchCompute((itemCount + 63) / 64, 1, 1);
            glMemoryBarrier(GL_COMMAND_BARRIER_BIT | GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);

            slotTested[ringIdx] += itemCount;
            liveDispatches++;
            winDispatches++;
            return true;
        } catch (Throwable t) {
            liveErrors++;
            winErrors++;
            latched = true;
            pyramidReady = false;
            Tangyuan.LOG.warn("[Tangyuan] Hi-Z compute cull failed; occlusion culling latched", t);
            return false;
        } finally {
            if (trustCallerState) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, 0);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
                glActiveTexture(GL_TEXTURE0 + TEX_UNIT);
                glBindTexture(GL_TEXTURE_2D, 0);
                glBindSampler(TEX_UNIT, 0);
                glActiveTexture(GL_TEXTURE0);
            } else {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, prevSsbo0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, prevSsbo1);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, prevSsbo2);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, prevSsbo3);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, prevSsbo4);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, prevSsbo);
                glActiveTexture(GL_TEXTURE0 + TEX_UNIT);
                glBindTexture(GL_TEXTURE_2D, prevTex15);
                glBindSampler(TEX_UNIT, prevSampler15);
                glActiveTexture(prevActiveTex);
                glUseProgram(prevProgram);
            }
        }
    }
}
