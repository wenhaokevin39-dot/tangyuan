package tangyuan.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.ProgramManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Queue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.TextureSheetParticle;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.mixin.ParticleAccessor;
import tangyuan.mixin.ShaderInstanceAccessor;
import tangyuan.mixin.SingleQuadParticleAccessor;
import tangyuan.mixin.TextureSheetParticleAccessor;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Hardware-instanced GL 4.3 GPU billboard particle pipeline.
 * Streams 48-byte per-particle instances (vs 112 bytes of CPU-rotated quads in vanilla/Embeddium)
 * into a ring-buffered VBO and expands all billboard corners, roll, lightmap, and fog on the GPU
 * in one glDrawArraysInstancedBaseInstance(GL_TRIANGLE_STRIP, 0, 4, count, base) call per sheet.
 * Automatically yields to Oculus shaderpacks and falls back cleanly for custom ParticleRenderTypes
 * or SingleQuadParticle subclasses overriding render().
 */
public final class ParticleGpuPipeline {
    public static final int INSTANCE_STRIDE = 48;
    private static final int INITIAL_CAP_SLOTS = 16384;
    private static final int MAX_CAP_SLOTS = 65536;

    private static final String VERT_SHADER =
            "#version 430 core\n"
            + "layout(location = 0) in vec4 aCenterSize;\n"
            + "layout(location = 1) in vec4 aUvRect;\n"
            + "layout(location = 2) in vec4 aColor;\n"
            + "layout(location = 3) in ivec2 aLight;\n"
            + "layout(location = 4) in float aRoll;\n"
            + "uniform mat4 uModelViewMat;\n"
            + "uniform mat4 uProjMat;\n"
            + "uniform vec3 uCamRight;\n"
            + "uniform vec3 uCamUp;\n"
            + "uniform int uFogShape;\n"
            + "uniform sampler2D uSampler2;\n"
            + "out float vFogDist;\n"
            + "out vec2 vUv;\n"
            + "out vec4 vColor;\n"
            + "void main() {\n"
            + "    vec2 c;\n"
            + "    vec2 uv;\n"
            + "    if (gl_VertexID == 0) {\n"
            + "        c = vec2(-1.0, -1.0);\n"
            + "        uv = vec2(aUvRect.z, aUvRect.w);\n"
            + "    } else if (gl_VertexID == 1) {\n"
            + "        c = vec2(-1.0, 1.0);\n"
            + "        uv = vec2(aUvRect.z, aUvRect.y);\n"
            + "    } else if (gl_VertexID == 2) {\n"
            + "        c = vec2(1.0, -1.0);\n"
            + "        uv = vec2(aUvRect.x, aUvRect.w);\n"
            + "    } else {\n"
            + "        c = vec2(1.0, 1.0);\n"
            + "        uv = vec2(aUvRect.x, aUvRect.y);\n"
            + "    }\n"
            + "    if (aRoll != 0.0) {\n"
            + "        float cs = cos(aRoll);\n"
            + "        float sn = sin(aRoll);\n"
            + "        c = vec2(c.x * cs - c.y * sn, c.x * sn + c.y * cs);\n"
            + "    }\n"
            + "    vec3 pos = aCenterSize.xyz + (uCamRight * c.x + uCamUp * c.y) * aCenterSize.w;\n"
            + "    vec4 viewPos = uModelViewMat * vec4(pos, 1.0);\n"
            + "    gl_Position = uProjMat * viewPos;\n"
            + "    if (uFogShape == 0) {\n"
            + "        vFogDist = length(viewPos.xyz);\n"
            + "    } else {\n"
            + "        float distXZ = length((uModelViewMat * vec4(pos.x, 0.0, pos.z, 1.0)).xyz);\n"
            + "        float distY = length((uModelViewMat * vec4(0.0, pos.y, 0.0, 1.0)).xyz);\n"
            + "        vFogDist = max(distXZ, distY);\n"
            + "    }\n"
            + "    ivec2 lightCoord = clamp(aLight >> 4, ivec2(0), ivec2(15));\n"
            + "    vColor = aColor * texelFetch(uSampler2, lightCoord, 0);\n"
            + "    vUv = uv;\n"
            + "}\n";

    private static final String FRAG_SHADER =
            "#version 430 core\n"
            + "uniform sampler2D uSampler0;\n"
            + "uniform vec4 uColorModulator;\n"
            + "uniform float uFogStart;\n"
            + "uniform float uFogEnd;\n"
            + "uniform vec4 uFogColor;\n"
            + "in float vFogDist;\n"
            + "in vec2 vUv;\n"
            + "in vec4 vColor;\n"
            + "out vec4 fragColor;\n"
            + "void main() {\n"
            + "    vec4 color = texture(uSampler0, vUv) * vColor * uColorModulator;\n"
            + "    if (color.a < 0.1) discard;\n"
            + "    if (vFogDist > uFogStart) {\n"
            + "        float fogVal = (vFogDist < uFogEnd) ? smoothstep(uFogStart, uFogEnd, vFogDist) : 1.0;\n"
            + "        color = vec4(mix(color.rgb, uFogColor.rgb, fogVal * uFogColor.a), color.a);\n"
            + "    }\n"
            + "    fragColor = color;\n"
            + "}\n";

    // Optional Embeddium animated sprite hook (lazy, zero compile dep)
    private static final class EmbeddiumSpriteHook {
        private static final MethodHandle MARK_ACTIVE = resolve();

        private static MethodHandle resolve() {
            try {
                Class<?> c = Class.forName("me.jellysquid.mods.sodium.client.render.texture.SpriteUtil");
                return MethodHandles.publicLookup().findStatic(
                        c, "markSpriteActive", MethodType.methodType(void.class, TextureAtlasSprite.class));
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void markActive(TextureAtlasSprite sprite) {
            MethodHandle h = MARK_ACTIVE;
            if (h != null && sprite != null) {
                try {
                    h.invokeExact(sprite);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // Config & runtime state
    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile boolean shaderParticleEnabled = true;
    private static volatile boolean shaderOverrideActive;
    private static volatile boolean latched;
    private static boolean callShaderActive;

    // Render-thread per-call state
    private static final byte FLAG_BILLBOARD = 1;
    private static final byte FLAG_DEFAULT_LIGHT = 2;
    private static final byte FLAG_TEXTURE_SHEET = 4;

    private static boolean callActive;
    private static long curGameTime = Long.MIN_VALUE;
    private static double camX, camY, camZ;
    private static float camRightX, camRightY, camRightZ;
    private static float camUpX, camUpY, camUpZ;
    private static float partialTick;
    private static Frustum activeFrustum;
    private static final Vector3f BASIS_TMP = new Vector3f();
    private static final float[] MAT4_TMP = new float[16];
    private static final BlockPos.MutableBlockPos LIGHT_POS_MUTABLE = new BlockPos.MutableBlockPos();
    private static final ArrayDeque<Particle> FALLBACK_QUEUE = new ArrayDeque<>(64);
    private static final IdentityHashMap<Class<?>, Byte> CLASS_FLAGS_CACHE = new IdentityHashMap<>(128);

    // GL resources (render thread only)
    private static boolean glReady;
    private static int prog;
    private static int vao;
    private static final int[] irisVaos = new int[2]; // [0]=int UV2, [1]=float UV2
    private static final Map<Integer, IrisParticleVariant> irisVariants = new HashMap<>();
    private static Object lastIrisPipeline;
    private static int lastIrisPipelineVersion = -1;
    private static int vbo;
    private static int vboCapSlots;
    private static int vboCursorSlots;
    private static ByteBuffer stagingBuf;
    private static int stagingCapSlots;
    private static long vramBytesTotal;

    private static int locModelViewMat = -1;
    private static int locProjMat = -1;
    private static int locCamRight = -1;
    private static int locCamUp = -1;
    private static int locFogShape = -1;
    private static int locSampler0 = -1;
    private static int locSampler2 = -1;
    private static int locColorModulator = -1;
    private static int locFogStart = -1;
    private static int locFogEnd = -1;
    private static int locFogColor = -1;

    // Live telemetry
    private static volatile long liveSubmitted;
    private static volatile long liveCulled;
    private static volatile long liveFallback;
    private static volatile long liveEmptySkips;
    private static volatile long liveGpuDraws;
    private static volatile long liveErrors;

    // Window telemetry
    private static volatile long winSubmitted;
    private static volatile long winCulled;
    private static volatile long winFallback;
    private static volatile long winEmptySkips;
    private static volatile long winGpuDraws;
    private static volatile long winFastUniformHits;
    private static volatile long winLightHits;
    private static volatile long winLightMisses;
    private static volatile long winSubmitNs;
    private static volatile long winErrors;

    public record Snapshot(
            boolean enabled,
            boolean latched,
            long submitted,
            long culled,
            long fallback,
            long emptySkips,
            long gpuDraws,
            long fastUniformHits,
            long lightHits,
            long lightMisses,
            long submitNs,
            long errors
    ) {}

    private ParticleGpuPipeline() {
    }

    // ---- Pure-Java testable math helpers (zero GL/MC calls) ----

    static int packAbgr8(float r, float g, float b, float a) {
        int ri = clampByte(r);
        int gi = clampByte(g);
        int bi = clampByte(b);
        int ai = clampByte(a);
        return ri | (gi << 8) | (bi << 16) | (ai << 24);
    }

    private static int clampByte(float v) {
        if (!(v > 0.0f)) return 0;
        if (v >= 1.0f) return 255;
        return (int) (v * 255.0f + 0.5f);
    }

    static int lightCoordU(int packedLight) {
        int u = (packedLight & 0xFFFF) >> 4;
        return Math.max(0, Math.min(15, u));
    }

    static int lightCoordV(int packedLight) {
        int v = ((packedLight >>> 16) & 0xFFFF) >> 4;
        return Math.max(0, Math.min(15, v));
    }

    static void expandBillboardCorner(
            int vertexId,
            float centerX, float centerY, float centerZ,
            float size, float roll,
            Vector3f camRight, Vector3f camUp,
            Vector3f dstPos
    ) {
        float cx = (vertexId < 2) ? -1.0f : 1.0f;
        float cy = ((vertexId & 1) == 0) ? -1.0f : 1.0f;
        if (roll != 0.0f) {
            float cs = (float) Math.cos(roll);
            float sn = (float) Math.sin(roll);
            float rx = cx * cs - cy * sn;
            float ry = cx * sn + cy * cs;
            cx = rx;
            cy = ry;
        }
        dstPos.set(
                centerX + (camRight.x * cx + camUp.x * cy) * size,
                centerY + (camRight.y * cx + camUp.y * cy) * size,
                centerZ + (camRight.z * cx + camUp.z * cy) * size
        );
    }

    static void cornerUv(int vertexId, float u0, float v0, float u1, float v1, float[] dstUv) {
        switch (vertexId) {
            case 0 -> { dstUv[0] = u1; dstUv[1] = v1; }
            case 1 -> { dstUv[0] = u1; dstUv[1] = v0; }
            case 2 -> { dstUv[0] = u0; dstUv[1] = v1; }
            default -> { dstUv[0] = u0; dstUv[1] = v0; }
        }
    }

    // ---- Config / Lifecycle / Telemetry API ----

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.particleGpuEnabled();
        }
        if (!shaderOverrideActive) {
            shaderParticleEnabled = Settings.shaderParticleGpuEnabled();
        }
        return enabled;
    }

    public static boolean isShaderParticleConfigured() {
        return shaderParticleEnabled;
    }

    public static boolean isShaderParticleEnabled() {
        return enabled && shaderParticleEnabled;
    }

    public static void setRuntimeShaderEnabled(boolean on) {
        shaderOverrideActive = true;
        shaderParticleEnabled = on;
        try {
            Settings.SHADER_PARTICLE_GPU.set(on);
        } catch (Throwable ignored) {
        }
        if (!on && RenderSystem.isOnRenderThread()) {
            clearIrisVariants();
        }
    }

    private static void clearIrisVariants() {
        for (IrisParticleVariant v : irisVariants.values()) {
            if (v != null) v.close();
        }
        irisVariants.clear();
    }

    private static void syncIrisPipelineGeneration() {
        Object curPipe = IrisBridge.currentPipeline();
        int curVer = IrisBridge.currentPipelineVersion();
        if (curPipe != lastIrisPipeline || curVer != lastIrisPipelineVersion) {
            if (!irisVariants.isEmpty()) {
                Tangyuan.LOG.info("[Tangyuan/Particle] Iris pipeline changed ({} -> {}), clearing {} particle variants",
                        lastIrisPipelineVersion, curVer, irisVariants.size());
                clearIrisVariants();
            }
            lastIrisPipeline = curPipe;
            lastIrisPipelineVersion = curVer;
        }
    }

    public static boolean setRuntimeEnabled(boolean on) {
        overrideActive = true;
        boolean changed = enabled != on;
        boolean cleared = false;
        if (changed && latched) {
            latched = false;
            cleared = true;
        }
        enabled = on;
        try {
            Settings.PARTICLE_GPU.set(on);
        } catch (Throwable ignored) {
        }
        return cleared;
    }

    public static void resetCountersAndLatch() {
        latched = false;
        liveSubmitted = 0L;
        liveCulled = 0L;
        liveFallback = 0L;
        liveEmptySkips = 0L;
        liveGpuDraws = 0L;
        liveErrors = 0L;
    }

    public static boolean isEnabled() { return enabled; }
    public static boolean isLatched() { return latched; }
    public static boolean isYieldedToAsyncParticles() { return tangyuan.mixin.TangyuanMixinPlugin.isAsyncParticlesPresent(); }
    public static long vramBytes() { return vramBytesTotal; }
    public static long liveSubmitted() { return liveSubmitted; }
    public static long liveCulled() { return liveCulled; }
    public static long liveFallback() { return liveFallback; }
    public static long liveEmptySkips() { return liveEmptySkips; }
    public static long liveGpuDraws() { return liveGpuDraws; }
    public static long liveErrors() { return liveErrors; }

    public static void beginWindow() {
        winSubmitted = 0L;
        winCulled = 0L;
        winFallback = 0L;
        winEmptySkips = 0L;
        winGpuDraws = 0L;
        winFastUniformHits = 0L;
        winLightHits = 0L;
        winLightMisses = 0L;
        winSubmitNs = 0L;
        winErrors = 0L;
    }

    public static Snapshot snapshot() {
        return new Snapshot(
                enabled,
                latched,
                winSubmitted,
                winCulled,
                winFallback,
                winEmptySkips,
                winGpuDraws,
                winFastUniformHits,
                winLightHits,
                winLightMisses,
                winSubmitNs,
                winErrors
        );
    }

    // ---- Engine Render Hooks ----

    public static void beginEngineRender(Camera camera, float pt, Frustum frustum) {
        callActive = false;
        callShaderActive = false;
        activeFrustum = null;
        FALLBACK_QUEUE.clear();
        if (isYieldedToAsyncParticles()) return;
        syncFromConfigIfNotOverridden();
        if (!enabled || latched || camera == null || !RenderSystem.isOnRenderThread()) return;
        if (!GlCapabilitiesGuard.isSupported()) return;
        if (IrisBridge.isShadowPassActive()) return;
        boolean shaderOn = IrisBridge.isShaderPackInUse();
        if (shaderOn) {
            if (!shaderParticleEnabled) return;
            syncIrisPipelineGeneration();
        } else if (!irisVariants.isEmpty()) {
            clearIrisVariants();
        }
        if (!ensureGl()) return;

        Vec3 pos = camera.m_90583_();
        Quaternionf rot = camera.m_253121_();
        if (pos == null || rot == null) return;
        Minecraft mc = Minecraft.m_91087_();
        curGameTime = (mc != null && mc.f_91073_ != null) ? mc.f_91073_.m_46467_() : Long.MIN_VALUE;
        camX = pos.f_82479_;
        camY = pos.f_82480_;
        camZ = pos.f_82481_;
        BASIS_TMP.set(1.0f, 0.0f, 0.0f).rotate(rot);
        camRightX = BASIS_TMP.x;
        camRightY = BASIS_TMP.y;
        camRightZ = BASIS_TMP.z;
        BASIS_TMP.set(0.0f, 1.0f, 0.0f).rotate(rot);
        camUpX = BASIS_TMP.x;
        camUpY = BASIS_TMP.y;
        camUpZ = BASIS_TMP.z;
        partialTick = pt;
        activeFrustum = frustum;
        callShaderActive = shaderOn;
        callActive = true;
    }

    public static void endEngineRender() {
        callActive = false;
        callShaderActive = false;
        curGameTime = Long.MIN_VALUE;
        activeFrustum = null;
        FALLBACK_QUEUE.clear();
    }

    private static boolean isStandardSheet(Object key) {
        return key == ParticleRenderType.f_107429_
                || key == ParticleRenderType.f_107430_
                || key == ParticleRenderType.f_107431_
                || key == ParticleRenderType.f_107432_;
    }

    private static byte resolveClassFlags(Particle p) {
        if (!(p instanceof SingleQuadParticle)) return 0;
        Class<?> cls = p.getClass();
        Byte cached = CLASS_FLAGS_CACHE.get(cls);
        if (cached != null) return cached;
        byte flags = computeClassFlags(cls);
        CLASS_FLAGS_CACHE.put(cls, flags);
        return flags;
    }

    private static byte computeClassFlags(Class<?> cls) {
        byte flags = 0;
        try {
            boolean pureBillboard = false;
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                if (c == SingleQuadParticle.class || c == TextureSheetParticle.class) {
                    pureBillboard = true;
                    break;
                }
                try {
                    c.getDeclaredMethod("m_5744_", VertexConsumer.class, Camera.class, float.class);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (pureBillboard) {
                flags |= FLAG_BILLBOARD;
            }
            boolean defaultLight = false;
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                if (c == Particle.class) {
                    defaultLight = true;
                    break;
                }
                try {
                    c.getDeclaredMethod("m_6355_", float.class);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (defaultLight) {
                flags |= FLAG_DEFAULT_LIGHT;
            }
            if (TextureSheetParticle.class.isAssignableFrom(cls)) {
                flags |= FLAG_TEXTURE_SHEET;
            }
        } catch (Throwable ignored) {
            return 0;
        }
        return flags;
    }

    public static Queue<Particle> interceptQueue(Object key, Queue<Particle> queue) {
        if (queue == null) return null;
        if (isYieldedToAsyncParticles() || !callActive || !isStandardSheet(key)) {
            return queue;
        }
        if (queue.isEmpty()) {
            winEmptySkips++;
            liveEmptySkips++;
            return null;
        }

        long t0 = System.nanoTime();
        FALLBACK_QUEUE.clear();
        int count = 0;
        long culledInQueue = 0L;
        long lightHitsInQueue = 0L;
        long lightMissesInQueue = 0L;
        Frustum frustum = activeFrustum;
        float pt = partialTick;
        double cx = camX, cy = camY, cz = camZ;
        long gameTick = curGameTime;
        TextureAtlasSprite lastMarkedSprite = null;

        try {
            int maxNeeded = queue.size();
            ensureStagingCapacity(maxNeeded);
            long baseAddr = MemoryUtil.memAddress(stagingBuf);
            long ptr = baseAddr;

            for (Particle p : queue) {
                if (p == null) continue;
                if (frustum != null && p.shouldCull() && !frustum.m_113029_(p.m_107277_())) {
                    culledInQueue++;
                    continue;
                }
                byte flags = resolveClassFlags(p);
                if ((flags & FLAG_BILLBOARD) == 0) {
                    FALLBACK_QUEUE.add(p);
                    continue;
                }
                if (count >= stagingCapSlots) {
                    ensureStagingCapacity(count + 256);
                    baseAddr = MemoryUtil.memAddress(stagingBuf);
                    ptr = baseAddr + (long) count * INSTANCE_STRIDE;
                }
                if ((flags & FLAG_TEXTURE_SHEET) != 0) {
                    TextureAtlasSprite sp = ((TextureSheetParticleAccessor) p).tangyuan$sprite();
                    if (sp != null && sp != lastMarkedSprite) {
                        lastMarkedSprite = sp;
                        EmbeddiumSpriteHook.markActive(sp);
                    }
                }
                ParticleAccessor pa = (ParticleAccessor) p;
                SingleQuadParticle sqp = (SingleQuadParticle) p;
                SingleQuadParticleAccessor sqa = (SingleQuadParticleAccessor) sqp;

                double xo = pa.tangyuan$xo();
                double yo = pa.tangyuan$yo();
                double zo = pa.tangyuan$zo();
                double x = pa.tangyuan$x();
                double y = pa.tangyuan$y();
                double z = pa.tangyuan$z();
                float px = (float) (xo + pt * (x - xo) - cx);
                float py = (float) (yo + pt * (y - yo) - cy);
                float pz = (float) (zo + pt * (z - zo) - cz);
                float size = sqp.m_5902_(pt);

                float u0 = sqa.tangyuan$getU0();
                float u1 = sqa.tangyuan$getU1();
                float v0 = sqa.tangyuan$getV0();
                float v1 = sqa.tangyuan$getV1();

                int rgba = packAbgr8(pa.tangyuan$rCol(), pa.tangyuan$gCol(), pa.tangyuan$bCol(), pa.tangyuan$alpha());
                int light;
                if ((flags & FLAG_DEFAULT_LIGHT) != 0 && gameTick != Long.MIN_VALUE && p instanceof CachedParticleLight cpl) {
                    int bx = Mth.m_14107_(x);
                    int by = Mth.m_14107_(y);
                    int bz = Mth.m_14107_(z);
                    long posKey = BlockPos.m_121882_(bx, by, bz);
                    if (cpl.tangyuan$getLightCacheTick() == gameTick && cpl.tangyuan$getLightCacheKey() == posKey) {
                        light = cpl.tangyuan$getCachedLight();
                        lightHitsInQueue++;
                    } else {
                        LIGHT_POS_MUTABLE.m_122178_(bx, by, bz);
                        ClientLevel lvl = pa.tangyuan$level();
                        light = (lvl != null && lvl.m_46805_(LIGHT_POS_MUTABLE))
                                ? LevelRenderer.m_109541_(lvl, LIGHT_POS_MUTABLE)
                                : 0;
                        cpl.tangyuan$setLightCache(posKey, gameTick, light);
                        lightMissesInQueue++;
                    }
                } else {
                    light = pa.tangyuan$getLightColor(pt);
                }
                float rCur = pa.tangyuan$roll();
                float rPrev = pa.tangyuan$oRoll();
                float roll = (rCur == 0.0f && rPrev == 0.0f) ? 0.0f : (rPrev + pt * (rCur - rPrev));

                MemoryUtil.memPutFloat(ptr, px);
                MemoryUtil.memPutFloat(ptr + 4L, py);
                MemoryUtil.memPutFloat(ptr + 8L, pz);
                MemoryUtil.memPutFloat(ptr + 12L, size);
                MemoryUtil.memPutFloat(ptr + 16L, u0);
                MemoryUtil.memPutFloat(ptr + 20L, v0);
                MemoryUtil.memPutFloat(ptr + 24L, u1);
                MemoryUtil.memPutFloat(ptr + 28L, v1);
                MemoryUtil.memPutInt(ptr + 32L, rgba);
                MemoryUtil.memPutInt(ptr + 36L, light);
                MemoryUtil.memPutFloat(ptr + 40L, roll);
                MemoryUtil.memPutInt(ptr + 44L, 0);
                ptr += INSTANCE_STRIDE;
                count++;
            }

            if (culledInQueue > 0L) {
                winCulled += culledInQueue;
                liveCulled += culledInQueue;
            }
            if (lightHitsInQueue > 0L) winLightHits += lightHitsInQueue;
            if (lightMissesInQueue > 0L) winLightMisses += lightMissesInQueue;
            if (count > 0) {
                boolean drew;
                if (callShaderActive) {
                    drew = drawInstancedShader((ParticleRenderType) key, count);
                    if (!drew) {
                        // Unsupported shaderpack particle program -> let vanilla ParticleEngine draw this queue
                        winFallback += count;
                        liveFallback += count;
                        winSubmitNs += (System.nanoTime() - t0);
                        FALLBACK_QUEUE.clear();
                        return queue;
                    }
                } else {
                    drawInstanced((ParticleRenderType) key, count);
                }
                winSubmitted += count;
                liveSubmitted += count;
                winGpuDraws++;
                liveGpuDraws++;
            }
            winSubmitNs += (System.nanoTime() - t0);

            int fbCount = FALLBACK_QUEUE.size();
            if (fbCount > 0) {
                winFallback += fbCount;
                liveFallback += fbCount;
                return FALLBACK_QUEUE;
            }
            return null;
        } catch (Throwable t) {
            liveErrors++;
            winErrors++;
            latched = true;
            callActive = false;
            FALLBACK_QUEUE.clear();
            Tangyuan.LOG.warn("[Tangyuan] Particle GPU pipeline latched after error; falling back to vanilla", t);
            close();
            return queue;
        }
    }

    private static void applySheetState(ParticleRenderType rt) {
        if (rt == ParticleRenderType.f_107429_) { // TERRAIN_SHEET
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.depthMask(true);
            RenderSystem.setShaderTexture(0, TextureAtlas.f_118259_);
        } else if (rt == ParticleRenderType.f_107430_) { // PARTICLE_SHEET_OPAQUE
            RenderSystem.disableBlend();
            RenderSystem.depthMask(true);
            RenderSystem.setShaderTexture(0, TextureAtlas.f_118260_);
        } else if (rt == ParticleRenderType.f_107431_) { // PARTICLE_SHEET_TRANSLUCENT
            RenderSystem.depthMask(true);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShaderTexture(0, TextureAtlas.f_118260_);
        } else { // PARTICLE_SHEET_LIT
            RenderSystem.disableBlend();
            RenderSystem.depthMask(true);
            RenderSystem.setShaderTexture(0, TextureAtlas.f_118260_);
        }
    }

    private static int uploadParticleInstances(int count) {
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        if (count > vboCapSlots) {
            int nextCap = vboCapSlots;
            while (nextCap < count && nextCap < MAX_CAP_SLOTS) nextCap <<= 1;
            if (nextCap < count) nextCap = count;
            vboCapSlots = nextCap;
            long capBytes = (long) vboCapSlots * INSTANCE_STRIDE;
            glBufferData(GL_ARRAY_BUFFER, capBytes, GL_STREAM_DRAW);
            vramBytesTotal = capBytes;
            vboCursorSlots = 0;
        } else if (vboCursorSlots + count > vboCapSlots) {
            glBufferData(GL_ARRAY_BUFFER, (long) vboCapSlots * INSTANCE_STRIDE, GL_STREAM_DRAW);
            vboCursorSlots = 0;
        }
        int baseSlot = vboCursorSlots;
        stagingBuf.position(0).limit(count * INSTANCE_STRIDE);
        glBufferSubData(GL_ARRAY_BUFFER, (long) baseSlot * INSTANCE_STRIDE, stagingBuf);
        vboCursorSlots = baseSlot + count;
        return baseSlot;
    }

    private static void ensureIrisVaos() {
        if (irisVaos[0] != 0) return;
        for (int idx = 0; idx < 2; idx++) {
            boolean floatUv2 = (idx == 1);
            int v = glGenVertexArrays();
            irisVaos[idx] = v;
            glBindVertexArray(v);
            glBindBuffer(GL_ARRAY_BUFFER, vbo);

            glEnableVertexAttribArray(IrisParticleVariant.SLOT_CENTER_SIZE);
            glVertexAttribPointer(IrisParticleVariant.SLOT_CENTER_SIZE, 4, GL_FLOAT, false, INSTANCE_STRIDE, 0L);
            glVertexAttribDivisor(IrisParticleVariant.SLOT_CENTER_SIZE, 1);

            glEnableVertexAttribArray(IrisParticleVariant.SLOT_UV_RECT);
            glVertexAttribPointer(IrisParticleVariant.SLOT_UV_RECT, 4, GL_FLOAT, false, INSTANCE_STRIDE, 16L);
            glVertexAttribDivisor(IrisParticleVariant.SLOT_UV_RECT, 1);

            glEnableVertexAttribArray(IrisParticleVariant.SLOT_COLOR);
            glVertexAttribPointer(IrisParticleVariant.SLOT_COLOR, 4, GL_UNSIGNED_BYTE, true, INSTANCE_STRIDE, 32L);
            glVertexAttribDivisor(IrisParticleVariant.SLOT_COLOR, 1);

            glEnableVertexAttribArray(IrisParticleVariant.SLOT_UV2);
            if (floatUv2) glVertexAttribPointer(IrisParticleVariant.SLOT_UV2, 2, GL_UNSIGNED_SHORT, false, INSTANCE_STRIDE, 36L);
            else glVertexAttribIPointer(IrisParticleVariant.SLOT_UV2, 2, GL_UNSIGNED_SHORT, INSTANCE_STRIDE, 36L);
            glVertexAttribDivisor(IrisParticleVariant.SLOT_UV2, 1);

            glEnableVertexAttribArray(IrisParticleVariant.SLOT_ROLL);
            glVertexAttribPointer(IrisParticleVariant.SLOT_ROLL, 1, GL_FLOAT, false, INSTANCE_STRIDE, 40L);
            glVertexAttribDivisor(IrisParticleVariant.SLOT_ROLL, 1);

            glDisableVertexAttribArray(IrisParticleVariant.SLOT_POS);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_UV0);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_UV1);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_NORMAL);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_TANGENT);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_MID_TEX);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_MID_BLOCK);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_IRIS_ENTITY);
            glDisableVertexAttribArray(IrisParticleVariant.SLOT_MC_ENTITY);
        }
        glBindVertexArray(0);
    }

    private static IrisParticleVariant resolveIrisVariant(ShaderInstance shader, int programId) {
        if (irisVariants.containsKey(programId)) {
            IrisParticleVariant existing = irisVariants.get(programId);
            if (existing != null && existing.sourceOwner != shader) {
                existing.close();
                irisVariants.remove(programId);
            }
        }
        if (!irisVariants.containsKey(programId)) {
            try {
                IrisParticleVariant created = new IrisParticleVariant(shader, programId, StageBridge::attach);
                irisVariants.put(programId, created);
                Tangyuan.LOG.info("[Tangyuan/Particle] Iris particle variant ready program={} name={} floatUv2={}",
                        programId, shader.m_173365_(), created.floatUv2);
            } catch (RuntimeException ex) {
                irisVariants.put(programId, null);
                Tangyuan.LOG.info("[Tangyuan/Particle] Iris particle fallback program={} name={} reason={}",
                        programId, shader.m_173365_(), ex.toString());
            }
        }
        return irisVariants.get(programId);
    }

    private static boolean drawInstancedShader(ParticleRenderType rt, int count) {
        // ParticleEngineMixin intercepts Map.get(key) BEFORE vanilla ParticleEngine.render()
        // executes RenderSystem.setShader(GameRenderer::getParticleShader) (which Oculus redirects
        // to ShaderAccess.getParticleTranslucentShader() during the translucent particle phase).
        // Explicitly bind the true particle shader here so particles ALWAYS run gbuffers_textured
        // instead of whatever stale terrain/water shader remained from the preceding pass.
        ShaderInstance targetShader = (rt == ParticleRenderType.f_107431_)
                ? IrisBridge.getParticleTranslucentShader()
                : GameRenderer.m_172829_();
        if (targetShader == null) {
            targetShader = GameRenderer.m_172829_();
        }
        if (targetShader == null || !IrisBridge.isExtendedShader(targetShader) || IrisBridge.hasExtraStages(targetShader)) {
            return false;
        }
        final ShaderInstance shader = targetShader;
        RenderSystem.setShader(() -> shader);
        int programId = shader.m_108943_();
        if (programId == 0 || !glIsProgram(programId)) {
            return false;
        }
        IrisParticleVariant variant = resolveIrisVariant(shader, programId);
        if (variant == null) {
            return false;
        }

        applySheetState(rt);
        if (shader.f_173308_ != null) shader.f_173308_.m_5679_(RenderSystem.getModelViewMatrix());
        if (shader.f_173309_ != null) shader.f_173309_.m_5679_(RenderSystem.getProjectionMatrix());
        if (shader.f_173310_ != null) shader.f_173310_.m_5679_(RenderSystem.getTextureMatrix());
        if (shader.f_200956_ != null) shader.f_200956_.m_200759_(RenderSystem.getInverseViewRotationMatrix());
        if (shader.f_173312_ != null) shader.f_173312_.m_5941_(RenderSystem.getShaderColor());
        if (shader.f_173315_ != null) shader.f_173315_.m_5985_(RenderSystem.getShaderFogStart());
        if (shader.f_173316_ != null) shader.f_173316_.m_5985_(RenderSystem.getShaderFogEnd());
        if (shader.f_173317_ != null) shader.f_173317_.m_5941_(RenderSystem.getShaderFogColor());
        if (shader.f_202432_ != null) shader.f_202432_.m_142617_(RenderSystem.getShaderFogShape().m_202324_());
        if (shader.f_267422_ != null) shader.f_267422_.m_5985_(RenderSystem.getShaderGlintAlpha());
        RenderSystem.setupShaderLights(shader);

        boolean applied = false;
        try {
            shader.m_173363_();
            applied = true;
            BufferUploader.m_231208_();

            ensureIrisVaos();
            glBindVertexArray(irisVaos[variant.floatUv2 ? 1 : 0]);
            variant.setDisabledConstants();
            int baseSlot = uploadParticleInstances(count);

            if (variant.bindAndSync(TangyuanWorldContext.mainFrameId(),
                    camRightX, camRightY, camRightZ, camUpX, camUpY, camUpZ)) {
                winFastUniformHits++;
            }
            glDrawArraysInstancedBaseInstance(GL_TRIANGLE_STRIP, 0, 4, count, baseSlot);
            return true;
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindVertexArray(0);
            BufferUploader.m_231208_();
            if (applied) {
                shader.m_173362_();
            }
            ProgramManager.m_85578_(0);
            ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
            ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
        }
    }

    private static void drawInstanced(ParticleRenderType rt, int count) {
        applySheetState(rt);

        int tex0 = RenderSystem.getShaderTexture(0);
        int tex2 = RenderSystem.getShaderTexture(2);

        BufferUploader.m_231208_();
        int prevActiveTex = GlStateManager._getActiveTexture();
        GlStateManager._activeTexture(GL_TEXTURE0);
        GlStateManager._bindTexture(tex0);
        GlStateManager._activeTexture(GL_TEXTURE2);
        GlStateManager._bindTexture(tex2);
        GlStateManager._activeTexture(prevActiveTex);

        try {
            glBindVertexArray(vao);
            int baseSlot = uploadParticleInstances(count);

            glUseProgram(prog);
            Matrix4f mv = RenderSystem.getModelViewMatrix();
            mv.get(MAT4_TMP);
            glUniformMatrix4fv(locModelViewMat, false, MAT4_TMP);
            Matrix4f prj = RenderSystem.getProjectionMatrix();
            prj.get(MAT4_TMP);
            glUniformMatrix4fv(locProjMat, false, MAT4_TMP);
            glUniform3f(locCamRight, camRightX, camRightY, camRightZ);
            glUniform3f(locCamUp, camUpX, camUpY, camUpZ);
            var fogShape = RenderSystem.getShaderFogShape();
            glUniform1i(locFogShape, fogShape != null ? fogShape.m_202324_() : 0);
            float[] cm = RenderSystem.getShaderColor();
            glUniform4f(locColorModulator, cm[0], cm[1], cm[2], cm[3]);
            glUniform1f(locFogStart, RenderSystem.getShaderFogStart());
            glUniform1f(locFogEnd, RenderSystem.getShaderFogEnd());
            float[] fc = RenderSystem.getShaderFogColor();
            glUniform4f(locFogColor, fc[0], fc[1], fc[2], fc[3]);

            glDrawArraysInstancedBaseInstance(GL_TRIANGLE_STRIP, 0, 4, count, baseSlot);
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            glBindVertexArray(0);
            BufferUploader.m_231208_();
            ProgramManager.m_85578_(0);
            ShaderInstanceAccessor.tangyuan$setLastProgramId(-1);
            ShaderInstanceAccessor.tangyuan$setLastAppliedShader(null);
        }
    }

    // ---- GL initialization & teardown ----

    private static void ensureStagingCapacity(int neededSlots) {
        if (stagingBuf != null && stagingCapSlots >= neededSlots) return;
        int nextCap = Math.max(1024, stagingCapSlots == 0 ? 4096 : stagingCapSlots);
        while (nextCap < neededSlots) nextCap <<= 1;
        if (stagingBuf != null) {
            MemoryUtil.memFree(stagingBuf);
            stagingBuf = null;
        }
        stagingBuf = MemoryUtil.memAlloc(nextCap * INSTANCE_STRIDE);
        stagingCapSlots = nextCap;
    }

    private static boolean ensureGl() {
        if (glReady) return true;
        if (!GlCapabilitiesGuard.isSupported()) return false;

        int vs = 0, fs = 0, p = 0;
        int prevVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int prevArr = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int prevProg = glGetInteger(GL_CURRENT_PROGRAM);
        try {
            vs = compileShader(GL_VERTEX_SHADER, "ParticleVS", VERT_SHADER);
            fs = compileShader(GL_FRAGMENT_SHADER, "ParticleFS", FRAG_SHADER);
            p = glCreateProgram();
            if (p == 0) throw new IllegalStateException("glCreateProgram returned 0");
            glAttachShader(p, vs);
            glAttachShader(p, fs);
            glLinkProgram(p);
            if (glGetProgrami(p, GL_LINK_STATUS) == 0) {
                throw new IllegalStateException("Particle program link failed: " + glGetProgramInfoLog(p));
            }
            prog = p;
            p = 0;

            locModelViewMat = glGetUniformLocation(prog, "uModelViewMat");
            locProjMat = glGetUniformLocation(prog, "uProjMat");
            locCamRight = glGetUniformLocation(prog, "uCamRight");
            locCamUp = glGetUniformLocation(prog, "uCamUp");
            locFogShape = glGetUniformLocation(prog, "uFogShape");
            locSampler0 = glGetUniformLocation(prog, "uSampler0");
            locSampler2 = glGetUniformLocation(prog, "uSampler2");
            locColorModulator = glGetUniformLocation(prog, "uColorModulator");
            locFogStart = glGetUniformLocation(prog, "uFogStart");
            locFogEnd = glGetUniformLocation(prog, "uFogEnd");
            locFogColor = glGetUniformLocation(prog, "uFogColor");

            glUseProgram(prog);
            glUniform1i(locSampler0, 0);
            glUniform1i(locSampler2, 2);

            vao = glGenVertexArrays();
            vbo = glGenBuffers();
            vboCapSlots = INITIAL_CAP_SLOTS;
            long capBytes = (long) vboCapSlots * INSTANCE_STRIDE;

            glBindVertexArray(vao);
            glBindBuffer(GL_ARRAY_BUFFER, vbo);
            glBufferData(GL_ARRAY_BUFFER, capBytes, GL_STREAM_DRAW);

            glEnableVertexAttribArray(0);
            glVertexAttribPointer(0, 4, GL_FLOAT, false, INSTANCE_STRIDE, 0L);
            glVertexAttribDivisor(0, 1);

            glEnableVertexAttribArray(1);
            glVertexAttribPointer(1, 4, GL_FLOAT, false, INSTANCE_STRIDE, 16L);
            glVertexAttribDivisor(1, 1);

            glEnableVertexAttribArray(2);
            glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, INSTANCE_STRIDE, 32L);
            glVertexAttribDivisor(2, 1);

            glEnableVertexAttribArray(3);
            glVertexAttribIPointer(3, 2, GL_UNSIGNED_SHORT, INSTANCE_STRIDE, 36L);
            glVertexAttribDivisor(3, 1);

            glEnableVertexAttribArray(4);
            glVertexAttribPointer(4, 1, GL_FLOAT, false, INSTANCE_STRIDE, 40L);
            glVertexAttribDivisor(4, 1);

            vboCursorSlots = 0;
            vramBytesTotal = capBytes;
            ensureStagingCapacity(4096);
            glReady = true;
            return true;
        } catch (Throwable t) {
            liveErrors++;
            winErrors++;
            latched = true;
            Tangyuan.LOG.warn("[Tangyuan] Particle GPU pipeline init failed; latched", t);
            close();
            return false;
        } finally {
            if (p != 0) glDeleteProgram(p);
            if (vs != 0) glDeleteShader(vs);
            if (fs != 0) glDeleteShader(fs);
            glBindVertexArray(prevVao);
            glBindBuffer(GL_ARRAY_BUFFER, prevArr);
            glUseProgram(prevProg);
        }
    }

    private static int compileShader(int type, String name, String src) {
        int s = glCreateShader(type);
        if (s == 0) throw new IllegalStateException("glCreateShader returned 0 for " + name);
        glShaderSource(s, src);
        glCompileShader(s);
        if (glGetShaderi(s, GL_COMPILE_STATUS) == 0) {
            String log = glGetShaderInfoLog(s);
            glDeleteShader(s);
            throw new IllegalStateException(name + " compile failed: " + log);
        }
        return s;
    }

    public static void close() {
        if (!RenderSystem.isOnRenderThread()) {
            Minecraft mc = Minecraft.m_91087_();
            if (mc != null) {
                RenderSystem.recordRenderCall(ParticleGpuPipeline::close);
            }
            return;
        }
        callActive = false;
        callShaderActive = false;
        activeFrustum = null;
        FALLBACK_QUEUE.clear();
        clearIrisVariants();
        lastIrisPipeline = null;
        lastIrisPipelineVersion = -1;
        for (int i = 0; i < irisVaos.length; i++) {
            if (irisVaos[i] != 0) {
                glDeleteVertexArrays(irisVaos[i]);
                irisVaos[i] = 0;
            }
        }
        if (vbo != 0) {
            glDeleteBuffers(vbo);
            vbo = 0;
        }
        if (vao != 0) {
            glDeleteVertexArrays(vao);
            vao = 0;
        }
        if (prog != 0) {
            glDeleteProgram(prog);
            prog = 0;
        }
        if (stagingBuf != null) {
            MemoryUtil.memFree(stagingBuf);
            stagingBuf = null;
        }
        stagingCapSlots = 0;
        vboCapSlots = 0;
        vboCursorSlots = 0;
        vramBytesTotal = 0L;
        glReady = false;
    }
}
