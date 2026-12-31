package tangyuan.gl;

import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;
import tangyuan.Tangyuan;
import tangyuan.core.KineticGroupData;
import tangyuan.core.RenderPass;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Lazy GL 4.3 Compute Shader dispatcher evaluating {@link KineticGroupData} rotating/scrolling
 * instance groups directly into resident instance &amp; indirect draw command buffers.
 */
final class KineticGpuDispatcher {
    private static final String COMPUTE_SRC = """
            #version 430 core
            layout(local_size_x = 64) in;

            struct DrawCmd {
                uint count;
                uint instanceCount;
                uint first;
                uint baseInstance;
            };

            layout(std430, binding = 0) readonly buffer KineticSrc {
                uvec4 src[];
            };
            layout(std430, binding = 1) writeonly buffer DstInstances {
                uint dstInst[];
            };
            layout(std430, binding = 2) buffer DrawCommands {
                DrawCmd cmds[];
            };

            uniform mat4 uBaseOriginMat;
            uniform vec4 uFrustumPlanes[6];
            uniform vec3 uOriginRelCam;
            uniform float uCullRadius;
            uniform float uRenderTicks;
            uniform float uRenderSeconds;
            uniform int uDoFrustum;
            uniform int uIsShadow;
            uniform float uShadowMaxDist;
            uniform int uUseLight;
            uniform uint uBakedLight;
            uniform int uUseOverlay;
            uniform uint uNoOverlay;
            uniform int uItemCount;
            uniform int uBaseInstSlot;
            uniform int uCmdIdx;
            uniform int uInstUints;
            uniform uvec2 uIrisIds;

            vec4 quatMul(vec4 a, vec4 b) {
                return vec4(
                    a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
                    a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
                    a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
                    a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z
                );
            }

            mat3 quatToMat3(vec4 q) {
                float x = q.x, y = q.y, z = q.z, w = q.w;
                float x2 = x + x, y2 = y + y, z2 = z + z;
                float xx = x * x2, xy = x * y2, xz = x * z2;
                float yy = y * y2, yz = y * z2, zz = z * z2;
                float wx = w * x2, wy = w * y2, wz = w * z2;
                return mat3(
                    vec3(1.0 - (yy + zz), xy + wz, xz - wy),
                    vec3(xy - wz, 1.0 - (xx + zz), yz + wx),
                    vec3(xz + wy, yz - wx, 1.0 - (xx + yy))
                );
            }

            uint mergeLight(uint a, uint b) {
                uint bl = max(a & 0xFFFFu, b & 0xFFFFu);
                uint sl = max((a >> 16u) & 0xFFFFu, (b >> 16u) & 0xFFFFu);
                return bl | (sl << 16u);
            }

            void main() {
                uint idx = gl_GlobalInvocationID.x;
                if (idx >= uint(uItemCount)) return;
                uint base = idx * 5u;
                vec4 posMode = uintBitsToFloat(src[base + 0u]);
                int mode = int(posMode.w + 0.5);
                if (mode == 0) return;

                vec3 pivotRelCam = posMode.xyz + vec3(0.5) + uOriginRelCam;
                if (uIsShadow != 0) {
                    float allow = uShadowMaxDist + max(0.0, uCullRadius);
                    if (dot(pivotRelCam, pivotRelCam) > allow * allow) return;
                } else if (uDoFrustum != 0) {
                    for (int k = 0; k < 6; k++) {
                        vec4 pl = uFrustumPlanes[k];
                        if (dot(pl.xyz, pivotRelCam) + pl.w < -uCullRadius) return;
                    }
                }

                uvec4 packedData = src[base + 4u];
                if ((packedData.x >> 24u) == 0u) return;

                vec4 baseRot = uintBitsToFloat(src[base + 1u]);
                vec4 p0 = uintBitsToFloat(src[base + 2u]);
                vec4 p1 = uintBitsToFloat(src[base + 3u]);

                vec4 q;
                vec2 uvOff;
                if (mode == 1) {
                    vec3 ax = p0.xyz;
                    float lenSq = dot(ax, ax);
                    vec4 qk = vec4(0.0, 0.0, 0.0, 1.0);
                    if (lenSq > 1e-8) {
                        float halfA = radians(p0.w + uRenderSeconds * p1.x) * 0.5;
                        qk = vec4(ax * (inversesqrt(lenSq) * sin(halfA)), cos(halfA));
                    }
                    q = quatMul(qk, baseRot);
                    uvOff = vec2(0.0);
                } else {
                    q = baseRot;
                    vec2 fuv = p0.xy * uRenderTicks + p0.zw;
                    uvOff = p1.xy + fract(fuv) * p1.zw;
                }

                mat3 R = quatToMat3(q);
                vec3 t = (posMode.xyz + vec3(0.5)) - R * vec3(0.5);
                mat4 localPose = mat4(
                    vec4(R[0], 0.0),
                    vec4(R[1], 0.0),
                    vec4(R[2], 0.0),
                    vec4(t, 1.0)
                );
                mat4 pose = uBaseOriginMat * localPose;
                pose[0][3] = uvOff.x;
                pose[1][3] = uvOff.y;

                uint lightOut = (uUseLight != 0) ? mergeLight(packedData.y, uBakedLight) : 0x00F000F0u;
                uint ovOut = (uUseOverlay != 0) ? packedData.z : uNoOverlay;

                uint outLocal = atomicAdd(cmds[uCmdIdx].instanceCount, 1u);
                uint dstBase = (uint(uBaseInstSlot) + outLocal) * uint(uInstUints);

                dstInst[dstBase + 0u] = floatBitsToUint(pose[0][0]);
                dstInst[dstBase + 1u] = floatBitsToUint(pose[0][1]);
                dstInst[dstBase + 2u] = floatBitsToUint(pose[0][2]);
                dstInst[dstBase + 3u] = floatBitsToUint(pose[0][3]);
                dstInst[dstBase + 4u] = floatBitsToUint(pose[1][0]);
                dstInst[dstBase + 5u] = floatBitsToUint(pose[1][1]);
                dstInst[dstBase + 6u] = floatBitsToUint(pose[1][2]);
                dstInst[dstBase + 7u] = floatBitsToUint(pose[1][3]);
                dstInst[dstBase + 8u] = floatBitsToUint(pose[2][0]);
                dstInst[dstBase + 9u] = floatBitsToUint(pose[2][1]);
                dstInst[dstBase + 10u] = floatBitsToUint(pose[2][2]);
                dstInst[dstBase + 11u] = floatBitsToUint(pose[2][3]);
                dstInst[dstBase + 12u] = floatBitsToUint(pose[3][0]);
                dstInst[dstBase + 13u] = floatBitsToUint(pose[3][1]);
                dstInst[dstBase + 14u] = floatBitsToUint(pose[3][2]);
                dstInst[dstBase + 15u] = floatBitsToUint(pose[3][3]);
                dstInst[dstBase + 16u] = packedData.x;
                dstInst[dstBase + 17u] = ovOut;
                dstInst[dstBase + 18u] = lightOut;
                if (uInstUints == 21) {
                    dstInst[dstBase + 19u] = uIrisIds.x;
                    dstInst[dstBase + 20u] = uIrisIds.y;
                }
            }
            """;

    private static final class GpuSlot {
        int ssbo;
        int capacityWords;
        int uploadedVersion = -1;
    }

    private static int program;
    private static boolean initFailed;
    private static int uBaseOriginMat = -1;
    private static int uFrustumPlanes = -1;
    private static int uOriginRelCam = -1;
    private static int uCullRadius = -1;
    private static int uRenderTicks = -1;
    private static int uRenderSeconds = -1;
    private static int uDoFrustum = -1;
    private static int uIsShadow = -1;
    private static int uShadowMaxDist = -1;
    private static int uUseLight = -1;
    private static int uBakedLight = -1;
    private static int uUseOverlay = -1;
    private static int uNoOverlay = -1;
    private static int uItemCount = -1;
    private static int uBaseInstSlot = -1;
    private static int uCmdIdx = -1;
    private static int uInstUints = -1;
    private static int uIrisIds = -1;

    private static final IdentityHashMap<KineticGroupData, GpuSlot> GROUP_BUFFERS = new IdentityHashMap<>(64);
    private static final float[] MAT_TMP = new float[16];
    private static final float[] PLANES_TMP = new float[24];
    private static ByteBuffer uploadScratch;

    private KineticGpuDispatcher() {
    }

    static String computeSource() {
        return COMPUTE_SRC;
    }

    /**
     * Pure-Java Gribb-Hartmann frustum plane extraction matching JOML {@code FrustumIntersection}
     * (inward-pointing normalized planes: visible iff {@code dot(n, p) + d >= -radius}).
     */
    public static void extractFrustumPlanes(Matrix4fc vp, float[] out24) {
        // Left: row3 + row0
        writeNormPlane(out24, 0, vp.m03() + vp.m00(), vp.m13() + vp.m10(), vp.m23() + vp.m20(), vp.m33() + vp.m30());
        // Right: row3 - row0
        writeNormPlane(out24, 4, vp.m03() - vp.m00(), vp.m13() - vp.m10(), vp.m23() - vp.m20(), vp.m33() - vp.m30());
        // Bottom: row3 + row1
        writeNormPlane(out24, 8, vp.m03() + vp.m01(), vp.m13() + vp.m11(), vp.m23() + vp.m21(), vp.m33() + vp.m31());
        // Top: row3 - row1
        writeNormPlane(out24, 12, vp.m03() - vp.m01(), vp.m13() - vp.m11(), vp.m23() - vp.m21(), vp.m33() - vp.m31());
        // Near: row3 + row2
        writeNormPlane(out24, 16, vp.m03() + vp.m02(), vp.m13() + vp.m12(), vp.m23() + vp.m22(), vp.m33() + vp.m32());
        // Far: row3 - row2
        writeNormPlane(out24, 20, vp.m03() - vp.m02(), vp.m13() - vp.m12(), vp.m23() - vp.m22(), vp.m33() - vp.m32());
    }

    private static void writeNormPlane(float[] out, int off, float a, float b, float c, float d) {
        float len = (float) Math.sqrt(a * a + b * b + c * c);
        if (len > 1e-8f) {
            float inv = 1.0f / len;
            out[off] = a * inv;
            out[off + 1] = b * inv;
            out[off + 2] = c * inv;
            out[off + 3] = d * inv;
        } else {
            out[off] = 0.0f;
            out[off + 1] = 0.0f;
            out[off + 2] = 0.0f;
            out[off + 3] = 0.0f;
        }
    }

    static boolean ensureProgram() {
        if (program != 0) return true;
        if (initFailed) return false;
        int cs = glCreateShader(GL_COMPUTE_SHADER);
        int prog = glCreateProgram();
        if (cs == 0 || prog == 0) {
            if (cs != 0) glDeleteShader(cs);
            if (prog != 0) glDeleteProgram(prog);
            initFailed = true;
            return false;
        }
        try {
            glShaderSource(cs, COMPUTE_SRC);
            glCompileShader(cs);
            if (glGetShaderi(cs, GL_COMPILE_STATUS) == 0) {
                Tangyuan.LOG.error("[Tangyuan] KineticGpuDispatcher compute shader compile failed:\n{}", glGetShaderInfoLog(cs));
                initFailed = true;
                return false;
            }
            glAttachShader(prog, cs);
            glLinkProgram(prog);
            glDetachShader(prog, cs);
            if (glGetProgrami(prog, GL_LINK_STATUS) == 0) {
                Tangyuan.LOG.error("[Tangyuan] KineticGpuDispatcher compute program link failed:\n{}", glGetProgramInfoLog(prog));
                initFailed = true;
                return false;
            }
            program = prog;
            Tangyuan.LOG.info("[Tangyuan] KineticGpuDispatcher compute shader ready program={}", prog);
            uBaseOriginMat = glGetUniformLocation(prog, "uBaseOriginMat");
            uFrustumPlanes = glGetUniformLocation(prog, "uFrustumPlanes");
            if (uFrustumPlanes < 0) uFrustumPlanes = glGetUniformLocation(prog, "uFrustumPlanes[0]");
            uOriginRelCam = glGetUniformLocation(prog, "uOriginRelCam");
            uCullRadius = glGetUniformLocation(prog, "uCullRadius");
            uRenderTicks = glGetUniformLocation(prog, "uRenderTicks");
            uRenderSeconds = glGetUniformLocation(prog, "uRenderSeconds");
            uDoFrustum = glGetUniformLocation(prog, "uDoFrustum");
            uIsShadow = glGetUniformLocation(prog, "uIsShadow");
            uShadowMaxDist = glGetUniformLocation(prog, "uShadowMaxDist");
            uUseLight = glGetUniformLocation(prog, "uUseLight");
            uBakedLight = glGetUniformLocation(prog, "uBakedLight");
            uUseOverlay = glGetUniformLocation(prog, "uUseOverlay");
            uNoOverlay = glGetUniformLocation(prog, "uNoOverlay");
            uItemCount = glGetUniformLocation(prog, "uItemCount");
            uBaseInstSlot = glGetUniformLocation(prog, "uBaseInstSlot");
            uCmdIdx = glGetUniformLocation(prog, "uCmdIdx");
            uInstUints = glGetUniformLocation(prog, "uInstUints");
            uIrisIds = glGetUniformLocation(prog, "uIrisIds");
            return true;
        } finally {
            glDeleteShader(cs);
            if (program == 0) glDeleteProgram(prog);
        }
    }

    static void sweepClosed() {
        if (GROUP_BUFFERS.isEmpty()) return;
        Iterator<Map.Entry<KineticGroupData, GpuSlot>> it = GROUP_BUFFERS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<KineticGroupData, GpuSlot> e = it.next();
            if (e.getKey().isClosed()) {
                GpuSlot slot = e.getValue();
                if (slot.ssbo != 0) glDeleteBuffers(slot.ssbo);
                it.remove();
            }
        }
    }

    static int uploadAndBindGroup(KineticGroupData group, RenderPass.Stats s) {
        int count = group.instanceCount();
        int neededWords = count * KineticGroupData.WORDS_PER_INSTANCE;
        GpuSlot slot = GROUP_BUFFERS.get(group);
        if (slot == null) {
            slot = new GpuSlot();
            slot.ssbo = glGenBuffers();
            GROUP_BUFFERS.put(group, slot);
        }
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, slot.ssbo);
        if (neededWords > slot.capacityWords) {
            int cap = Math.max(neededWords, Math.max(KineticGroupData.WORDS_PER_INSTANCE * 16, slot.capacityWords << 1));
            glBufferData(GL_SHADER_STORAGE_BUFFER, (long) cap * 4L, GL_DYNAMIC_DRAW);
            slot.capacityWords = cap;
            slot.uploadedVersion = -1;
        }
        if (slot.uploadedVersion != group.version()) {
            int bytes = neededWords * 4;
            if (uploadScratch == null || uploadScratch.capacity() < bytes) {
                if (uploadScratch != null) MemoryUtil.memFree(uploadScratch);
                uploadScratch = MemoryUtil.memAlloc(Math.max(4096, bytes));
            }
            uploadScratch.clear();
            int[] words = group.words();
            long dstAddr = MemoryUtil.memAddress(uploadScratch);
            for (int i = 0; i < neededWords; i++) {
                MemoryUtil.memPutInt(dstAddr + (long) i * 4L, words[i]);
            }
            uploadScratch.limit(bytes);
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, uploadScratch);
            slot.uploadedVersion = group.version();
            s.uploaded += bytes;
        }
        return slot.ssbo;
    }

    static void dispatchItem(
            RenderPass.KineticSubmission item,
            int srcSsbo,
            int dstInstSsbo,
            int cmdSsbo,
            int baseInstSlot,
            int cmdIdx,
            int instUints
    ) {
        glUseProgram(program);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, srcSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, dstInstSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, cmdSsbo);

        item.baseOriginMat.get(MAT_TMP);
        glUniformMatrix4fv(uBaseOriginMat, false, MAT_TMP);
        if (item.hasFrustum && !item.isShadow) {
            extractFrustumPlanes(item.frustumViewProj, PLANES_TMP);
            glUniform4fv(uFrustumPlanes, PLANES_TMP);
            glUniform1i(uDoFrustum, 1);
        } else {
            glUniform1i(uDoFrustum, 0);
        }
        glUniform3f(uOriginRelCam, item.ox, item.oy, item.oz);
        glUniform1f(uCullRadius, item.cullRadius);
        glUniform1f(uRenderTicks, item.renderTicks);
        glUniform1f(uRenderSeconds, item.renderSeconds);
        glUniform1i(uIsShadow, item.isShadow ? 1 : 0);
        glUniform1f(uShadowMaxDist, item.shadowMaxDist);
        glUniform1i(uUseLight, item.useLight ? 1 : 0);
        glUniform1ui(uBakedLight, item.bakedLight);
        glUniform1i(uUseOverlay, item.useOverlay ? 1 : 0);
        glUniform1ui(uNoOverlay, item.noOverlay);
        glUniform1i(uItemCount, item.group.instanceCount());
        glUniform1i(uBaseInstSlot, baseInstSlot);
        glUniform1i(uCmdIdx, cmdIdx);
        glUniform1i(uInstUints, instUints);
        int idPacked = (item.irisEntityId & 0xFFFF) | ((item.irisBlockEntityId & 0xFFFF) << 16);
        glUniform2ui(uIrisIds, idPacked, item.irisItemId & 0xFFFF);

        int groups = (item.group.instanceCount() + 63) >>> 6;
        glDispatchCompute(groups, 1, 1);
    }

    static void barrier() {
        glMemoryBarrier(GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT | GL_COMMAND_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);
    }

    static void close() {
        for (GpuSlot slot : GROUP_BUFFERS.values()) {
            if (slot.ssbo != 0) glDeleteBuffers(slot.ssbo);
        }
        GROUP_BUFFERS.clear();
        if (program != 0) {
            glDeleteProgram(program);
            program = 0;
        }
        initFailed = false;
        if (uploadScratch != null) {
            MemoryUtil.memFree(uploadScratch);
            uploadScratch = null;
        }
    }
}
