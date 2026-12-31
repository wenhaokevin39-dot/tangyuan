package tangyuan.gl;

import com.mojang.blaze3d.shaders.Program;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4f;

/**
 * Single authoritative zero-compile-dependency bridge for Oculus / Iris runtime state:
 * - {@link #isShaderPackInUse()} via {@code net.irisshaders.iris.api.v0.IrisApi}
 * - {@link #isShadowPassActive()} via {@code net.irisshaders.iris.shadows.ShadowRenderingState}
 * - {@link #isExtendedShader(ShaderInstance)} & {@link #hasExtraStages(ShaderInstance)} via {@code ExtendedShader}
 * - {@link #unwrapRenderType(RenderType)} via {@code WrappableRenderType}
 * - {@link #currentEntityId()}, {@link #currentBlockEntityId()}, {@link #currentRenderedItemId()} via {@code CapturedRenderingState}
 * - ExtendedShader resident fast-bind helpers (ProgramUniforms, IrisRenderSystem, BlendModeStorage,
 *   TextureInfoCache, TextureTracker, GbufferPrograms, IrisRenderingPipeline.isBeforeTranslucent)
 */
public final class IrisBridge {
    private static final int GL_TEXTURE_2D = 3553;

    private static final boolean IRIS_PRESENT;
    private static final boolean IRIS_UNKNOWN;
    private static final Object IRIS_API;
    private static final MethodHandle SHADER_PACK_IN_USE;
    private static final MethodHandle SHADOWS_RENDERING;

    private static final Class<?> EXTENDED_SHADER_CLS;
    private static final MethodHandle EXT_GET_GEOMETRY;
    private static final MethodHandle EXT_GET_TESS_CONTROL;
    private static final MethodHandle EXT_GET_TESS_EVAL;
    private static final MethodHandle EXT_IS_INTENSITY_SWIZZLE;
    private static final MethodHandle EXT_HAS_ACTIVE_IMAGES;

    private static final Class<?> WRAPPABLE_RT_CLS;
    private static final MethodHandle UNWRAP_RT;

    private static final Object CAPTURED_STATE;
    private static final MethodHandle GET_ENTITY_ID;
    private static final MethodHandle GET_BE_ID;
    private static final MethodHandle GET_ITEM_ID;

    private static final MethodHandle GET_PIPELINE_MANAGER;
    private static final MethodHandle GET_PIPELINE_NULLABLE;
    private static final MethodHandle GET_PIPELINE_VERSION;
    private static final Class<?> IRIS_PIPELINE_CLS;
    private static final MethodHandle GET_IS_BEFORE_TRANSLUCENT;
    private static final MethodHandle GET_RENDER_TARGETS;
    private static final MethodHandle RT_GET_DEPTH_TEX;
    private static final MethodHandle RT_GET_WIDTH;
    private static final MethodHandle RT_GET_HEIGHT;
    private static final boolean DEPTH_TEX_SUPPORTED;

    private static final MethodHandle GET_SHADOW_PROJECTION;
    private static final MethodHandle GET_SHADOW_MODELVIEW;

    private static final MethodHandle CLEAR_ACTIVE_UNIFORMS;
    private static final MethodHandle BIND_TEXTURE_TO_UNIT;

    private static final MethodHandle IS_BLEND_LOCKED;
    private static final MethodHandle GET_ORIG_BLEND_ENABLE;
    private static final MethodHandle GET_ORIG_BLEND;
    private static final MethodHandle BLEND_SRC_RGB;
    private static final MethodHandle BLEND_DST_RGB;
    private static final MethodHandle BLEND_SRC_ALPHA;
    private static final MethodHandle BLEND_DST_ALPHA;

    private static final Object TEX_INFO_CACHE;
    private static final MethodHandle TEX_INFO_GET;
    private static final MethodHandle TEX_INFO_WIDTH;
    private static final MethodHandle TEX_INFO_HEIGHT;

    private static final Object TEX_TRACKER;
    private static final MethodHandle TEX_TRACKER_GET;

    private static final MethodHandle GET_CURRENT_PHASE;
    private static final MethodHandle GET_PARTICLE_TRANS_SHADER;

    private static final Object WORLD_RENDERING_SETTINGS;
    private static final MethodHandle SHOULD_SEPARATE_ENTITY_DRAWS;
    private static final Class<?> BLENDING_HOLDER_CLS;
    private static final MethodHandle GET_TRANSPARENCY_TYPE;
    private static final Object TRANSPARENCY_OPAQUE;
    private static final Object TRANSPARENCY_OPAQUE_DECAL;
    private static final IdentityHashMap<RenderType, Boolean> TRANSLUCENT_RT_CACHE = new IdentityHashMap<>(64);

    private static final MethodHandle GL_GET_BLEND_STATE;
    private static final MethodHandle GL_BLEND_GET_MODE;
    private static final MethodHandle GL_BOOL_ENABLED;
    private static final MethodHandle GL_BLEND_SRC_RGB;
    private static final MethodHandle GL_BLEND_DST_RGB;
    private static final MethodHandle GL_BLEND_SRC_ALPHA;
    private static final MethodHandle GL_BLEND_DST_ALPHA;
    private static Object cachedGlBlendState;
    private static Object cachedGlBlendBool;

    private static final Class<?> COMPOSITE_RT_CLS;
    private static final MethodHandle COMPOSITE_GET_STATE;
    private static final MethodHandle STATE_GET_OUTPUT;
    private static final MethodHandle STATE_GET_SHADER;
    private static final MethodHandle STATE_GET_TRANSPARENCY;
    private static final MethodHandle GET_MAIN_TARGET_SHARD;
    private static Object cachedMainTargetShard;

    private static final MethodHandle RSS_GET_NAME;
    private static final MethodHandle[] OPAQUE_ENTITY_SHADER_GETTERS;
    private static Object[] cachedOpaqueEntityShaderShards;

    private static final MethodHandle RENDERED_BUFFER_RELEASED;
    private static final MethodHandle BUFFER_SEGMENT_RENDERED_BUFFER;
    private static long leakedOculusSegmentsReleased;

    private static final boolean FAST_BIND_SUPPORTED;

    static {
        boolean present = false;
        boolean unknown = false;
        Object api = null;
        MethodHandle inUse = null;
        MethodHandle shadows = null;
        Class<?> extCls = null;
        MethodHandle getGeo = null;
        MethodHandle getTcs = null;
        MethodHandle getTes = null;
        MethodHandle isSwizzle = null;
        MethodHandle hasImages = null;
        Class<?> wrapCls = null;
        MethodHandle unwrap = null;
        Object capState = null;
        MethodHandle getEnt = null;
        MethodHandle getBe = null;
        MethodHandle getItem = null;
        MethodHandle getPm = null;
        MethodHandle getPipe = null;
        MethodHandle getPipeVer = null;
        Class<?> irisPipeCls = null;
        MethodHandle getBeforeTrans = null;
        MethodHandle getRenderTargets = null;
        MethodHandle rtGetDepthTex = null;
        MethodHandle rtGetWidth = null;
        MethodHandle rtGetHeight = null;
        MethodHandle getShadowProj = null;
        MethodHandle getShadowMv = null;
        MethodHandle clearActiveUni = null;
        MethodHandle bindTexUnit = null;
        MethodHandle isBlendLocked = null;
        MethodHandle getOrigBlendEnable = null;
        MethodHandle getOrigBlend = null;
        MethodHandle bmSrcRgb = null;
        MethodHandle bmDstRgb = null;
        MethodHandle bmSrcAlpha = null;
        MethodHandle bmDstAlpha = null;
        Object texInfoCache = null;
        MethodHandle texInfoGet = null;
        MethodHandle texInfoW = null;
        MethodHandle texInfoH = null;
        Object texTracker = null;
        MethodHandle texTrackerGet = null;
        MethodHandle getCurPhase = null;
        MethodHandle getParticleTrans = null;
        Object worldSettings = null;
        MethodHandle shouldSeparate = null;
        Class<?> blendHolderCls = null;
        MethodHandle getTransType = null;
        Object transOpaque = null;
        Object transOpaqueDecal = null;

        MethodHandle glGetBlendState = null;
        MethodHandle glBlendGetMode = null;
        MethodHandle glBoolEnabled = null;
        MethodHandle glSrcRgb = null;
        MethodHandle glDstRgb = null;
        MethodHandle glSrcAlpha = null;
        MethodHandle glDstAlpha = null;

        Class<?> compRtCls = null;
        MethodHandle compGetState = null;
        MethodHandle stateGetOutput = null;
        MethodHandle stateGetShader = null;
        MethodHandle stateGetTransparency = null;
        MethodHandle getMainTarget = null;
        MethodHandle rssGetName = null;
        MethodHandle[] opaqueEntityShaderGetters = null;
        MethodHandle rbReleased = null;
        MethodHandle segRenderedBuffer = null;

        ClassLoader cl = IrisBridge.class.getClassLoader();
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        MethodHandles.Lookup privLookup = MethodHandles.lookup();

        // MC GlStateManager.BLEND + RenderType$CompositeRenderType.outputState (initialize=false so we never trigger early <clinit>)
        try {
            Class<?> gsmCls = Class.forName("com.mojang.blaze3d.platform.GlStateManager", false, cl);
            Field blendField = gsmCls.getDeclaredField("BLEND");
            blendField.setAccessible(true);
            glGetBlendState = privLookup.unreflectGetter(blendField);
            Class<?> bsCls = blendField.getType();
            Field modeField = bsCls.getDeclaredField("f_84577_");
            modeField.setAccessible(true);
            glBlendGetMode = privLookup.unreflectGetter(modeField);
            Field enabledField = modeField.getType().getDeclaredField("f_84586_");
            enabledField.setAccessible(true);
            glBoolEnabled = privLookup.unreflectGetter(enabledField);
            Field fSrcRgb = bsCls.getDeclaredField("f_84578_");
            Field fDstRgb = bsCls.getDeclaredField("f_84579_");
            Field fSrcA = bsCls.getDeclaredField("f_84580_");
            Field fDstA = bsCls.getDeclaredField("f_84581_");
            fSrcRgb.setAccessible(true);
            fDstRgb.setAccessible(true);
            fSrcA.setAccessible(true);
            fDstA.setAccessible(true);
            glSrcRgb = privLookup.unreflectGetter(fSrcRgb);
            glDstRgb = privLookup.unreflectGetter(fDstRgb);
            glSrcAlpha = privLookup.unreflectGetter(fSrcA);
            glDstAlpha = privLookup.unreflectGetter(fDstA);
        } catch (Throwable ignored) {
            glGetBlendState = glBlendGetMode = glBoolEnabled = glSrcRgb = glDstRgb = glSrcAlpha = glDstAlpha = null;
        }

        try {
            compRtCls = Class.forName("net.minecraft.client.renderer.RenderType$CompositeRenderType", false, cl);
            Field fState = compRtCls.getDeclaredField("f_110511_");
            fState.setAccessible(true);
            compGetState = privLookup.unreflectGetter(fState);

            Class<?> csCls = Class.forName("net.minecraft.client.renderer.RenderType$CompositeState", false, cl);
            Field fOut = csCls.getDeclaredField("f_110587_");
            fOut.setAccessible(true);
            stateGetOutput = privLookup.unreflectGetter(fOut);

            Field fShader = csCls.getDeclaredField("f_173274_");
            fShader.setAccessible(true);
            stateGetShader = privLookup.unreflectGetter(fShader);

            Field fTrans = csCls.getDeclaredField("f_110577_");
            fTrans.setAccessible(true);
            stateGetTransparency = privLookup.unreflectGetter(fTrans);

            Class<?> rssCls = Class.forName("net.minecraft.client.renderer.RenderStateShard", false, cl);
            Field fMain = rssCls.getDeclaredField("f_110123_");
            fMain.setAccessible(true);
            getMainTarget = privLookup.unreflectGetter(fMain);
        } catch (Throwable ignored) {
            compRtCls = null;
            compGetState = stateGetOutput = stateGetShader = stateGetTransparency = getMainTarget = null;
        }

        // Separate reflection block for opaque entity G-buffer ShaderStateShard singletons + name fallback
        // (initialize=false so we never trigger early <clinit> of RenderStateShard)
        try {
            Class<?> rssCls = Class.forName("net.minecraft.client.renderer.RenderStateShard", false, cl);
            try {
                Field fName = rssCls.getDeclaredField("f_110133_");
                fName.setAccessible(true);
                rssGetName = privLookup.unreflectGetter(fName);
            } catch (Throwable ignored) {
                try {
                    Field fName = rssCls.getDeclaredField("name");
                    fName.setAccessible(true);
                    rssGetName = privLookup.unreflectGetter(fName);
                } catch (Throwable ignored2) {
                    rssGetName = null;
                }
            }
            String[] opaqueShaderFields = {
                "f_173111_", // RENDERTYPE_ARMOR_CUTOUT_NO_CULL_SHADER
                "f_173112_", // RENDERTYPE_ENTITY_SOLID_SHADER
                "f_173113_", // RENDERTYPE_ENTITY_CUTOUT_SHADER
                "f_173114_", // RENDERTYPE_ENTITY_CUTOUT_NO_CULL_SHADER
                "f_173063_", // RENDERTYPE_ENTITY_CUTOUT_NO_CULL_Z_OFFSET_SHADER
                "f_173067_", // RENDERTYPE_ENTITY_SMOOTH_CUTOUT_SHADER
                "f_173069_"  // RENDERTYPE_ENTITY_DECAL_SHADER
            };
            opaqueEntityShaderGetters = new MethodHandle[opaqueShaderFields.length];
            for (int i = 0; i < opaqueShaderFields.length; i++) {
                try {
                    Field f = rssCls.getDeclaredField(opaqueShaderFields[i]);
                    f.setAccessible(true);
                    opaqueEntityShaderGetters[i] = privLookup.unreflectGetter(f);
                } catch (Throwable ignored) {
                    opaqueEntityShaderGetters[i] = null;
                }
            }
        } catch (Throwable ignored) {
            rssGetName = null;
            opaqueEntityShaderGetters = null;
        }

        // BufferBuilder$RenderedBuffer.released guard (initialize=false so we never trigger early <clinit>)
        try {
            Class<?> rbCls = Class.forName("com.mojang.blaze3d.vertex.BufferBuilder$RenderedBuffer", false, cl);
            Field fRel;
            try {
                fRel = rbCls.getDeclaredField("f_231191_");
            } catch (NoSuchFieldException ignored) {
                fRel = rbCls.getDeclaredField("released");
            }
            fRel.setAccessible(true);
            rbReleased = privLookup.unreflectGetter(fRel);
        } catch (Throwable ignored) {
            rbReleased = null;
        }

        try {
            Class<?> apiCls = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            present = true;
            api = apiCls.getMethod("getInstance").invoke(null);
            inUse = lookup.findVirtual(apiCls, "isShaderPackInUse", MethodType.methodType(boolean.class));
        } catch (ClassNotFoundException absent) {
            present = false;
        } catch (Throwable t) {
            unknown = true;
        }

        if (present) {
            try {
                Class<?> shadowCls = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState");
                shadows = lookup.findStatic(shadowCls, "areShadowsCurrentlyBeingRendered", MethodType.methodType(boolean.class));
            } catch (Throwable ignored) {
            }
            try {
                extCls = Class.forName("net.irisshaders.iris.pipeline.programs.ExtendedShader");
                MethodType progType = MethodType.methodType(Program.class);
                getGeo = lookup.findVirtual(extCls, "getGeometry", progType);
                getTcs = lookup.findVirtual(extCls, "getTessControl", progType);
                getTes = lookup.findVirtual(extCls, "getTessEval", progType);
                isSwizzle = lookup.findVirtual(extCls, "isIntensitySwizzle", MethodType.methodType(boolean.class));
                hasImages = lookup.findVirtual(extCls, "hasActiveImages", MethodType.methodType(boolean.class));
            } catch (Throwable ignored) {
                extCls = null;
                getGeo = getTcs = getTes = isSwizzle = hasImages = null;
            }
            try {
                wrapCls = Class.forName("net.irisshaders.batchedentityrendering.impl.WrappableRenderType");
                unwrap = lookup.findVirtual(wrapCls, "unwrap", MethodType.methodType(RenderType.class));
            } catch (Throwable ignored) {
                wrapCls = null;
                unwrap = null;
            }
            try {
                Class<?> capCls = Class.forName("net.irisshaders.iris.uniforms.CapturedRenderingState");
                capState = capCls.getField("INSTANCE").get(null);
                MethodType intType = MethodType.methodType(int.class);
                getEnt = lookup.findVirtual(capCls, "getCurrentRenderedEntity", intType);
                getBe = lookup.findVirtual(capCls, "getCurrentRenderedBlockEntity", intType);
                getItem = lookup.findVirtual(capCls, "getCurrentRenderedItem", intType);
            } catch (Throwable ignored) {
                capState = null;
                getEnt = getBe = getItem = null;
            }
            try {
                Class<?> irisCls = Class.forName("net.irisshaders.iris.Iris", false, cl);
                Class<?> pmCls = Class.forName("net.irisshaders.iris.pipeline.PipelineManager", false, cl);
                Class<?> wrpCls = Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPipeline", false, cl);
                getPm = lookup.findStatic(irisCls, "getPipelineManager", MethodType.methodType(pmCls));
                getPipe = lookup.findVirtual(pmCls, "getPipelineNullable", MethodType.methodType(wrpCls));
                getPipeVer = lookup.findVirtual(pmCls, "getVersionCounterForSodiumShaderReload", MethodType.methodType(int.class));
            } catch (Throwable ignored) {
                getPm = getPipe = getPipeVer = null;
            }
            try {
                irisPipeCls = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline", false, cl);
                getBeforeTrans = lookup.findGetter(irisPipeCls, "isBeforeTranslucent", boolean.class);
                try {
                    Field fRt = irisPipeCls.getDeclaredField("renderTargets");
                    fRt.setAccessible(true);
                    getRenderTargets = privLookup.unreflectGetter(fRt);
                    Class<?> rtCls = fRt.getType();
                    MethodType intT = MethodType.methodType(int.class);
                    rtGetDepthTex = lookup.findVirtual(rtCls, "getDepthTexture", intT);
                    rtGetWidth = lookup.findVirtual(rtCls, "getCurrentWidth", intT);
                    rtGetHeight = lookup.findVirtual(rtCls, "getCurrentHeight", intT);
                } catch (Throwable ignored2) {
                    getRenderTargets = rtGetDepthTex = rtGetWidth = rtGetHeight = null;
                }
            } catch (Throwable ignored) {
                irisPipeCls = null;
                getBeforeTrans = null;
                getRenderTargets = rtGetDepthTex = rtGetWidth = rtGetHeight = null;
            }
            try {
                Class<?> srCls = Class.forName("net.irisshaders.iris.shadows.ShadowRenderer", false, cl);
                getShadowProj = lookup.findStaticGetter(srCls, "PROJECTION", Matrix4f.class);
                getShadowMv = lookup.findStaticGetter(srCls, "MODELVIEW", Matrix4f.class);
            } catch (Throwable ignored) {
                getShadowProj = getShadowMv = null;
            }
            try {
                Class<?> puCls = Class.forName("net.irisshaders.iris.gl.program.ProgramUniforms", false, cl);
                clearActiveUni = lookup.findStatic(puCls, "clearActiveUniforms", MethodType.methodType(void.class));
            } catch (Throwable ignored) {
                clearActiveUni = null;
            }
            try {
                Class<?> irsCls = Class.forName("net.irisshaders.iris.gl.IrisRenderSystem", false, cl);
                bindTexUnit = lookup.findStatic(irsCls, "bindTextureToUnit",
                        MethodType.methodType(void.class, int.class, int.class, int.class));
            } catch (Throwable ignored) {
                bindTexUnit = null;
            }
            try {
                Class<?> bmsCls = Class.forName("net.irisshaders.iris.gl.blending.BlendModeStorage", false, cl);
                Class<?> bmCls = Class.forName("net.irisshaders.iris.gl.blending.BlendMode", false, cl);
                isBlendLocked = lookup.findStatic(bmsCls, "isBlendLocked", MethodType.methodType(boolean.class));
                Field fOrigEn = bmsCls.getDeclaredField("originalBlendEnable");
                Field fOrigBm = bmsCls.getDeclaredField("originalBlend");
                fOrigEn.setAccessible(true);
                fOrigBm.setAccessible(true);
                getOrigBlendEnable = privLookup.unreflectGetter(fOrigEn);
                getOrigBlend = privLookup.unreflectGetter(fOrigBm);
                MethodType intT = MethodType.methodType(int.class);
                bmSrcRgb = lookup.findVirtual(bmCls, "srcRgb", intT);
                bmDstRgb = lookup.findVirtual(bmCls, "dstRgb", intT);
                bmSrcAlpha = lookup.findVirtual(bmCls, "srcAlpha", intT);
                bmDstAlpha = lookup.findVirtual(bmCls, "dstAlpha", intT);
            } catch (Throwable ignored) {
                isBlendLocked = getOrigBlendEnable = getOrigBlend = null;
                bmSrcRgb = bmDstRgb = bmSrcAlpha = bmDstAlpha = null;
            }
            try {
                Class<?> ticCls = Class.forName("net.irisshaders.iris.texture.TextureInfoCache");
                Class<?> tiCls = Class.forName("net.irisshaders.iris.texture.TextureInfoCache$TextureInfo");
                texInfoCache = ticCls.getField("INSTANCE").get(null);
                texInfoGet = lookup.findVirtual(ticCls, "getInfo", MethodType.methodType(tiCls, int.class));
                texInfoW = lookup.findVirtual(tiCls, "getWidth", MethodType.methodType(int.class));
                texInfoH = lookup.findVirtual(tiCls, "getHeight", MethodType.methodType(int.class));
            } catch (Throwable ignored) {
                texInfoCache = null;
                texInfoGet = texInfoW = texInfoH = null;
            }
            try {
                Class<?> ttCls = Class.forName("net.irisshaders.iris.texture.TextureTracker");
                texTracker = ttCls.getField("INSTANCE").get(null);
                texTrackerGet = lookup.findVirtual(ttCls, "getTexture",
                        MethodType.methodType(net.minecraft.client.renderer.texture.AbstractTexture.class, int.class));
            } catch (Throwable ignored) {
                texTracker = null;
                texTrackerGet = null;
            }
            try {
                Class<?> gpCls = Class.forName("net.irisshaders.iris.layer.GbufferPrograms");
                Class<?> wrPhaseCls = Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPhase");
                getCurPhase = lookup.findStatic(gpCls, "getCurrentPhase", MethodType.methodType(wrPhaseCls));
            } catch (Throwable ignored) {
                getCurPhase = null;
            }
            try {
                Class<?> saCls = Class.forName("net.irisshaders.iris.pipeline.programs.ShaderAccess");
                getParticleTrans = lookup.findStatic(saCls, "getParticleTranslucentShader",
                        MethodType.methodType(ShaderInstance.class));
            } catch (Throwable ignored) {
                getParticleTrans = null;
            }
            try {
                Class<?> wrsCls = Class.forName("net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings");
                worldSettings = wrsCls.getField("INSTANCE").get(null);
                shouldSeparate = lookup.findVirtual(wrsCls, "shouldSeparateEntityDraws", MethodType.methodType(boolean.class));
                blendHolderCls = Class.forName("net.irisshaders.batchedentityrendering.impl.BlendingStateHolder");
                Class<?> ttCls = Class.forName("net.irisshaders.batchedentityrendering.impl.TransparencyType");
                getTransType = lookup.findVirtual(blendHolderCls, "getTransparencyType", MethodType.methodType(ttCls));
                transOpaque = ttCls.getField("OPAQUE").get(null);
                transOpaqueDecal = ttCls.getField("OPAQUE_DECAL").get(null);
            } catch (Throwable ignored) {
                worldSettings = null;
                shouldSeparate = null;
                blendHolderCls = null;
                getTransType = null;
                transOpaque = null;
                transOpaqueDecal = null;
            }
            try {
                Class<?> segCls = Class.forName("net.irisshaders.batchedentityrendering.impl.BufferSegment", false, cl);
                try {
                    segRenderedBuffer = lookup.findVirtual(segCls, "renderedBuffer",
                            MethodType.methodType(BufferBuilder.RenderedBuffer.class));
                } catch (Throwable ignored) {
                    Field fRb = segCls.getDeclaredField("renderedBuffer");
                    fRb.setAccessible(true);
                    segRenderedBuffer = privLookup.unreflectGetter(fRb);
                }
            } catch (Throwable ignored) {
                segRenderedBuffer = null;
            }
        }

        IRIS_PRESENT = present;
        IRIS_UNKNOWN = unknown;
        IRIS_API = api;
        SHADER_PACK_IN_USE = inUse;
        SHADOWS_RENDERING = shadows;
        EXTENDED_SHADER_CLS = extCls;
        EXT_GET_GEOMETRY = getGeo;
        EXT_GET_TESS_CONTROL = getTcs;
        EXT_GET_TESS_EVAL = getTes;
        EXT_IS_INTENSITY_SWIZZLE = isSwizzle;
        EXT_HAS_ACTIVE_IMAGES = hasImages;
        WRAPPABLE_RT_CLS = wrapCls;
        UNWRAP_RT = unwrap;
        CAPTURED_STATE = capState;
        GET_ENTITY_ID = getEnt;
        GET_BE_ID = getBe;
        GET_ITEM_ID = getItem;
        GET_PIPELINE_MANAGER = getPm;
        GET_PIPELINE_NULLABLE = getPipe;
        GET_PIPELINE_VERSION = getPipeVer;
        IRIS_PIPELINE_CLS = irisPipeCls;
        GET_IS_BEFORE_TRANSLUCENT = getBeforeTrans;
        GET_RENDER_TARGETS = getRenderTargets;
        RT_GET_DEPTH_TEX = rtGetDepthTex;
        RT_GET_WIDTH = rtGetWidth;
        RT_GET_HEIGHT = rtGetHeight;
        DEPTH_TEX_SUPPORTED = present
                && irisPipeCls != null
                && getRenderTargets != null
                && rtGetDepthTex != null
                && rtGetWidth != null
                && rtGetHeight != null;
        GET_SHADOW_PROJECTION = getShadowProj;
        GET_SHADOW_MODELVIEW = getShadowMv;
        CLEAR_ACTIVE_UNIFORMS = clearActiveUni;
        BIND_TEXTURE_TO_UNIT = bindTexUnit;
        IS_BLEND_LOCKED = isBlendLocked;
        GET_ORIG_BLEND_ENABLE = getOrigBlendEnable;
        GET_ORIG_BLEND = getOrigBlend;
        BLEND_SRC_RGB = bmSrcRgb;
        BLEND_DST_RGB = bmDstRgb;
        BLEND_SRC_ALPHA = bmSrcAlpha;
        BLEND_DST_ALPHA = bmDstAlpha;
        TEX_INFO_CACHE = texInfoCache;
        TEX_INFO_GET = texInfoGet;
        TEX_INFO_WIDTH = texInfoW;
        TEX_INFO_HEIGHT = texInfoH;
        TEX_TRACKER = texTracker;
        TEX_TRACKER_GET = texTrackerGet;
        GET_CURRENT_PHASE = getCurPhase;
        GET_PARTICLE_TRANS_SHADER = getParticleTrans;
        WORLD_RENDERING_SETTINGS = worldSettings;
        SHOULD_SEPARATE_ENTITY_DRAWS = shouldSeparate;
        BLENDING_HOLDER_CLS = blendHolderCls;
        GET_TRANSPARENCY_TYPE = getTransType;
        TRANSPARENCY_OPAQUE = transOpaque;
        TRANSPARENCY_OPAQUE_DECAL = transOpaqueDecal;
        GL_GET_BLEND_STATE = glGetBlendState;
        GL_BLEND_GET_MODE = glBlendGetMode;
        GL_BOOL_ENABLED = glBoolEnabled;
        GL_BLEND_SRC_RGB = glSrcRgb;
        GL_BLEND_DST_RGB = glDstRgb;
        GL_BLEND_SRC_ALPHA = glSrcAlpha;
        GL_BLEND_DST_ALPHA = glDstAlpha;
        COMPOSITE_RT_CLS = compRtCls;
        COMPOSITE_GET_STATE = compGetState;
        STATE_GET_OUTPUT = stateGetOutput;
        STATE_GET_SHADER = stateGetShader;
        STATE_GET_TRANSPARENCY = stateGetTransparency;
        GET_MAIN_TARGET_SHARD = getMainTarget;
        RSS_GET_NAME = rssGetName;
        OPAQUE_ENTITY_SHADER_GETTERS = opaqueEntityShaderGetters;
        RENDERED_BUFFER_RELEASED = rbReleased;
        BUFFER_SEGMENT_RENDERED_BUFFER = segRenderedBuffer;

        FAST_BIND_SUPPORTED = present
                && extCls != null
                && isSwizzle != null
                && hasImages != null
                && clearActiveUni != null
                && bindTexUnit != null
                && isBlendLocked != null
                && getOrigBlendEnable != null
                && getOrigBlend != null
                && bmSrcRgb != null
                && getBeforeTrans != null
                && compGetState != null
                && stateGetOutput != null
                && getMainTarget != null;
    }

    private IrisBridge() {
    }

    public static boolean isIrisPresent() {
        return IRIS_PRESENT;
    }

    public static boolean hasFastBindSupport() {
        return FAST_BIND_SUPPORTED;
    }

    public static boolean hasDepthTextureSupport() {
        return DEPTH_TEX_SUPPORTED;
    }

    private static Object currentRenderTargets() {
        if (!DEPTH_TEX_SUPPORTED) return null;
        Object pipe = currentPipeline();
        if (pipe == null || !IRIS_PIPELINE_CLS.isInstance(pipe)) return null;
        try {
            return GET_RENDER_TARGETS.invoke(pipe);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Returns Oculus G-Buffer opaque depth texture ID (RenderTargets.getDepthTexture()), or 0 if unavailable. */
    public static int currentDepthTexture() {
        Object rt = currentRenderTargets();
        if (rt == null) return 0;
        try {
            return (int) RT_GET_DEPTH_TEX.invoke(rt);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int currentDepthWidth() {
        Object rt = currentRenderTargets();
        if (rt == null) return 0;
        try {
            return (int) RT_GET_WIDTH.invoke(rt);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int currentDepthHeight() {
        Object rt = currentRenderTargets();
        if (rt == null) return 0;
        try {
            return (int) RT_GET_HEIGHT.invoke(rt);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static boolean isShaderPackInUse() {
        if (IRIS_UNKNOWN) return true;
        MethodHandle h = SHADER_PACK_IN_USE;
        if (h == null || IRIS_API == null) return false;
        try {
            return (boolean) h.invoke(IRIS_API);
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean isShadowPassActive() {
        MethodHandle h = SHADOWS_RENDERING;
        if (h == null) return false;
        try {
            return (boolean) h.invokeExact();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isExtendedShader(ShaderInstance shader) {
        return shader != null && EXTENDED_SHADER_CLS != null && EXTENDED_SHADER_CLS.isInstance(shader);
    }

    public static boolean isIntensitySwizzle(ShaderInstance shader) {
        if (shader == null || EXTENDED_SHADER_CLS == null || EXT_IS_INTENSITY_SWIZZLE == null
                || !EXTENDED_SHADER_CLS.isInstance(shader)) {
            return false;
        }
        try {
            return (boolean) EXT_IS_INTENSITY_SWIZZLE.invoke(shader);
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean hasActiveImages(ShaderInstance shader) {
        if (shader == null || EXTENDED_SHADER_CLS == null || EXT_HAS_ACTIVE_IMAGES == null
                || !EXTENDED_SHADER_CLS.isInstance(shader)) {
            return false;
        }
        try {
            return (boolean) EXT_HAS_ACTIVE_IMAGES.invoke(shader);
        } catch (Throwable t) {
            return true;
        }
    }

    /** Returns true if an ExtendedShader uses geometry or tessellation stages (not supported for VS-only instancing). */
    public static boolean hasExtraStages(ShaderInstance shader) {
        if (shader == null || EXTENDED_SHADER_CLS == null || !EXTENDED_SHADER_CLS.isInstance(shader)) {
            return false;
        }
        try {
            if (EXT_GET_GEOMETRY != null && EXT_GET_GEOMETRY.invoke(shader) != null) return true;
            if (EXT_GET_TESS_CONTROL != null && EXT_GET_TESS_CONTROL.invoke(shader) != null) return true;
            if (EXT_GET_TESS_EVAL != null && EXT_GET_TESS_EVAL.invoke(shader) != null) return true;
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /** Unwraps Oculus OuterWrappedRenderType layers for RenderType classification ONLY. */
    public static RenderType unwrapRenderType(RenderType rt) {
        if (rt == null || WRAPPABLE_RT_CLS == null || UNWRAP_RT == null) return rt;
        RenderType cur = rt;
        for (int hops = 0; hops < 4 && WRAPPABLE_RT_CLS.isInstance(cur); hops++) {
            try {
                RenderType inner = (RenderType) UNWRAP_RT.invoke(cur);
                if (inner == null || inner == cur) break;
                cur = inner;
            } catch (Throwable t) {
                break;
            }
        }
        return cur;
    }

    /**
     * Returns true iff the unwrapped RenderType is a standard CompositeRenderType whose
     * OutputStateShard is RenderStateShard.MAIN_TARGET (a no-op that never alters the bound FBO).
     */
    public static boolean isMainOutputTarget(RenderType rt) {
        if (rt == null || COMPOSITE_RT_CLS == null || COMPOSITE_GET_STATE == null
                || STATE_GET_OUTPUT == null || GET_MAIN_TARGET_SHARD == null) {
            return false;
        }
        RenderType unwrapped = unwrapRenderType(rt);
        if (!COMPOSITE_RT_CLS.isInstance(unwrapped)) {
            return false;
        }
        try {
            Object mainShard = cachedMainTargetShard;
            if (mainShard == null) {
                mainShard = GET_MAIN_TARGET_SHARD.invoke();
                cachedMainTargetShard = mainShard;
            }
            if (mainShard == null) return false;
            Object state = COMPOSITE_GET_STATE.invoke(unwrapped);
            if (state == null) return false;
            return STATE_GET_OUTPUT.invoke(state) == mainShard;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Returns a stable shader+transparency group key for an unwrapped CompositeRenderType
     * with zero GL calls, so Order.OPAQUE batches sharing the same ShaderInstance & blend state
     * execute consecutively to maximize ExtendedShader resident fast-bind hits.
     */
    public static int renderTypeGroupKey(RenderType rt) {
        if (rt == null || COMPOSITE_RT_CLS == null || COMPOSITE_GET_STATE == null
                || STATE_GET_SHADER == null || STATE_GET_TRANSPARENCY == null) {
            return 0;
        }
        RenderType unwrapped = unwrapRenderType(rt);
        if (!COMPOSITE_RT_CLS.isInstance(unwrapped)) {
            return System.identityHashCode(unwrapped.getClass());
        }
        try {
            Object state = COMPOSITE_GET_STATE.invoke(unwrapped);
            if (state == null) return 0;
            Object shaderShard = STATE_GET_SHADER.invoke(state);
            Object transShard = STATE_GET_TRANSPARENCY.invoke(state);
            return System.identityHashCode(shaderShard) * 31 + System.identityHashCode(transShard);
        } catch (Throwable t) {
            return 0;
        }
    }
    public static void clearActiveProgramUniforms() {
        MethodHandle h = CLEAR_ACTIVE_UNIFORMS;
        if (h == null) return;
        try {
            h.invokeExact();
        } catch (Throwable ignored) {
        }
    }

    /** Binds RenderSystem shader textures 0, 1, 2 directly through IrisRenderSystem.bindTextureToUnit. */
    public static void bindShaderTextures012() {
        MethodHandle h = BIND_TEXTURE_TO_UNIT;
        if (h == null) return;
        try {
            h.invokeExact(GL_TEXTURE_2D, 0, RenderSystem.getShaderTexture(0));
            h.invokeExact(GL_TEXTURE_2D, 1, RenderSystem.getShaderTexture(1));
            h.invokeExact(GL_TEXTURE_2D, 2, RenderSystem.getShaderTexture(2));
        } catch (Throwable ignored) {
        }
    }

    public static boolean isBeforeTranslucent() {
        Object pipe = currentPipeline();
        if (pipe == null || IRIS_PIPELINE_CLS == null || GET_IS_BEFORE_TRANSLUCENT == null
                || !IRIS_PIPELINE_CLS.isInstance(pipe)) {
            return true;
        }
        try {
            return (boolean) GET_IS_BEFORE_TRANSLUCENT.invoke(pipe);
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean isBlendLocked() {
        MethodHandle h = IS_BLEND_LOCKED;
        if (h == null) return false;
        try {
            return (boolean) h.invokeExact();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Packed 64-bit fingerprint of Oculus BlendModeStorage's deferred blend state
     * (originalBlendEnable + originalBlend src/dst factors).
     */
    public static long deferredBlendKey() {
        if (GET_ORIG_BLEND_ENABLE == null || GET_ORIG_BLEND == null || BLEND_SRC_RGB == null) {
            return 0L;
        }
        try {
            boolean en = (boolean) GET_ORIG_BLEND_ENABLE.invoke();
            if (!en) return 1L;
            Object bm = GET_ORIG_BLEND.invoke();
            if (bm == null) return 2L;
            int sr = (int) BLEND_SRC_RGB.invoke(bm);
            int dr = (int) BLEND_DST_RGB.invoke(bm);
            int sa = (int) BLEND_SRC_ALPHA.invoke(bm);
            int da = (int) BLEND_DST_ALPHA.invoke(bm);
            return (1L << 63)
                    | ((sr & 0x7FFFL) << 45)
                    | ((dr & 0x7FFFL) << 30)
                    | ((sa & 0x7FFFL) << 15)
                    | (da & 0x7FFFL);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** Writes current GL blendFunc (matching Oculus CommonUniforms blendFunc ivec4) into out[0..3]. */
    public static void readCurrentBlendFunc(int[] out) {
        if (GL_GET_BLEND_STATE == null || GL_BLEND_GET_MODE == null || GL_BOOL_ENABLED == null) {
            out[0] = out[1] = out[2] = out[3] = 0;
            return;
        }
        try {
            Object bs = cachedGlBlendState;
            Object bb = cachedGlBlendBool;
            if (bs == null) {
                bs = GL_GET_BLEND_STATE.invoke();
                if (bs == null) {
                    out[0] = out[1] = out[2] = out[3] = 0;
                    return;
                }
                bb = GL_BLEND_GET_MODE.invoke(bs);
                cachedGlBlendState = bs;
                cachedGlBlendBool = bb;
            }
            if (bb == null || !((boolean) GL_BOOL_ENABLED.invoke(bb))) {
                out[0] = out[1] = out[2] = out[3] = 0;
                return;
            }
            out[0] = (int) GL_BLEND_SRC_RGB.invoke(bs);
            out[1] = (int) GL_BLEND_DST_RGB.invoke(bs);
            out[2] = (int) GL_BLEND_SRC_ALPHA.invoke(bs);
            out[3] = (int) GL_BLEND_DST_ALPHA.invoke(bs);
        } catch (Throwable t) {
            out[0] = out[1] = out[2] = out[3] = 0;
        }
    }

    /** Writes (width, height) of texture ID into out[0..1] via Oculus TextureInfoCache. */
    public static void readTextureSize(int texId, int[] out) {
        if (TEX_INFO_CACHE == null || TEX_INFO_GET == null || TEX_INFO_WIDTH == null || TEX_INFO_HEIGHT == null) {
            out[0] = 0;
            out[1] = 0;
            return;
        }
        try {
            Object info = TEX_INFO_GET.invoke(TEX_INFO_CACHE, texId);
            if (info == null) {
                out[0] = 0;
                out[1] = 0;
                return;
            }
            out[0] = (int) TEX_INFO_WIDTH.invoke(info);
            out[1] = (int) TEX_INFO_HEIGHT.invoke(info);
        } catch (Throwable t) {
            out[0] = 0;
            out[1] = 0;
        }
    }

    /** Writes (width, height) into out[0..1] if texId is a TextureAtlas, else (0, 0). */
    public static void readAtlasSize(int texId, int[] out) {
        if (TEX_TRACKER == null || TEX_TRACKER_GET == null) {
            out[0] = 0;
            out[1] = 0;
            return;
        }
        try {
            Object tex = TEX_TRACKER_GET.invoke(TEX_TRACKER, texId);
            if (tex instanceof TextureAtlas) {
                readTextureSize(texId, out);
                return;
            }
        } catch (Throwable ignored) {
        }
        out[0] = 0;
        out[1] = 0;
    }

    /** Returns GbufferPrograms.getCurrentPhase().ordinal() (matching Oculus renderStage uniform). */
    public static int currentRenderStage() {
        MethodHandle h = GET_CURRENT_PHASE;
        if (h == null) return 0;
        try {
            Object phase = h.invoke();
            return (phase instanceof Enum<?> e) ? e.ordinal() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Returns true iff Oculus's active shaderpack enabled {@code separateEntityDraws = true}
     * (e.g. Bliss with Translucent Entities, Photon, Kappa) and BlendingStateHolder is available.
     */
    public static boolean shouldSeparateEntityDraws() {
        if (WORLD_RENDERING_SETTINGS == null || SHOULD_SEPARATE_ENTITY_DRAWS == null
                || BLENDING_HOLDER_CLS == null || GET_TRANSPARENCY_TYPE == null
                || TRANSPARENCY_OPAQUE == null) {
            return false;
        }
        try {
            return (boolean) SHOULD_SEPARATE_ENTITY_DRAWS.invoke(WORLD_RENDERING_SETTINGS);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Returns true iff an Oculus TransparencyType enum constant is an opaque pre-hand pass type. */
    public static boolean isOpaqueTransparencyTypeObj(Object transparencyType) {
        if (transparencyType == null) return true;
        return transparencyType == TRANSPARENCY_OPAQUE || transparencyType == TRANSPARENCY_OPAQUE_DECAL;
    }

    public static String transparencyTypeObjName(Object transparencyType) {
        return transparencyType == null ? "null" : transparencyType.toString();
    }

    public static String transparencyTypeName(RenderType rt) {
        if (rt == null) return "null";
        if (BLENDING_HOLDER_CLS == null || GET_TRANSPARENCY_TYPE == null) return "no-iris";
        RenderType inner = unwrapRenderType(rt);
        if (inner == null) return "null-inner";
        if (!BLENDING_HOLDER_CLS.isInstance(inner)) return "non-holder:" + inner.getClass().getSimpleName();
        try {
            Object tt = GET_TRANSPARENCY_TYPE.invoke(inner);
            return tt == null ? "null-tt" : tt.toString();
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    /**
     * Pure-Java check matching the 7 MC 1.20.1 RenderTypes whose shader is routed by Oculus
     * {@code MixinGameRenderer} to an opaque G-buffer entity shader ({@code gbuffers_entities},
     * blend off) regardless of any mod patching their TransparencyStateShard.
     */
    static boolean isOpaqueEntityRenderTypeName(String name) {
        if (name == null) return false;
        return switch (name) {
            case "armor_cutout_no_cull",
                 "entity_solid",
                 "entity_cutout",
                 "entity_cutout_no_cull",
                 "entity_cutout_no_cull_z_offset",
                 "entity_smooth_cutout",
                 "entity_decal" -> true;
            default -> false;
        };
    }

    private static boolean isOpaqueEntityGbufferRenderType(RenderType inner) {
        if (COMPOSITE_RT_CLS != null && COMPOSITE_GET_STATE != null && STATE_GET_SHADER != null
                && COMPOSITE_RT_CLS.isInstance(inner)) {
            try {
                Object state = COMPOSITE_GET_STATE.invoke(inner);
                Object shaderShard = state != null ? STATE_GET_SHADER.invoke(state) : null;
                if (shaderShard != null && OPAQUE_ENTITY_SHADER_GETTERS != null) {
                    Object[] shards = cachedOpaqueEntityShaderShards;
                    if (shards == null) {
                        shards = new Object[OPAQUE_ENTITY_SHADER_GETTERS.length];
                        for (int i = 0; i < OPAQUE_ENTITY_SHADER_GETTERS.length; i++) {
                            MethodHandle getter = OPAQUE_ENTITY_SHADER_GETTERS[i];
                            if (getter != null) {
                                try {
                                    shards[i] = getter.invoke();
                                } catch (Throwable ignored) {
                                    shards[i] = null;
                                }
                            }
                        }
                        cachedOpaqueEntityShaderShards = shards;
                    }
                    for (Object shard : shards) {
                        if (shaderShard == shard) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (RSS_GET_NAME != null) {
            try {
                String name = (String) RSS_GET_NAME.invoke(inner);
                if (isOpaqueEntityRenderTypeName(name)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * Returns true iff {@code rt} belongs to a non-opaque Oculus {@code TransparencyType}
     * (such as {@code GENERAL_TRANSPARENT} for {@code entity_translucent}/{@code entity_no_outline}/{@code eyes},
     * or {@code DECAL} for glint/decal) and must be deferred until after {@code HandRenderer.renderSolid()}
     * and {@code beginTranslucents()} when {@code separateEntityDraws = true}.
     *
     * <p>Opaque G-buffer entity shaders ({@link #isOpaqueEntityGbufferRenderType(RenderType)}) are never
     * deferred past {@code beginTranslucents()}, even if another mod replaced {@code no_transparency} with
     * {@code translucent_transparency}.
     */
    public static boolean isTranslucentEntityRenderType(RenderType rt) {
        if (rt == null || BLENDING_HOLDER_CLS == null || GET_TRANSPARENCY_TYPE == null
                || TRANSPARENCY_OPAQUE == null) {
            return false;
        }
        RenderType inner = unwrapRenderType(rt);
        if (inner == null) return false;
        Boolean cached = TRANSLUCENT_RT_CACHE.get(inner);
        if (cached != null) return cached;
        boolean translucent = false;
        if (!isOpaqueEntityGbufferRenderType(inner) && BLENDING_HOLDER_CLS.isInstance(inner)) {
            try {
                Object tt = GET_TRANSPARENCY_TYPE.invoke(inner);
                translucent = (tt != null && tt != TRANSPARENCY_OPAQUE && tt != TRANSPARENCY_OPAQUE_DECAL);
            } catch (Throwable ignored) {
                translucent = false;
            }
        }
        if (TRANSLUCENT_RT_CACHE.size() >= 2048) {
            TRANSLUCENT_RT_CACHE.clear();
        }
        TRANSLUCENT_RT_CACHE.put(inner, translucent);
        return translucent;
    }

    public static void clearTranslucentRenderTypeCache() {
        TRANSLUCENT_RT_CACHE.clear();
    }

    static boolean hasRenderedBufferReleaseGuard() {
        return RENDERED_BUFFER_RELEASED != null;
    }

    public static long leakedOculusSegmentsReleased() {
        return leakedOculusSegmentsReleased;
    }

    /**
     * Releases any unreleased {@link BufferBuilder.RenderedBuffer} held by Oculus
     * {@code FullyBufferedMultiBufferSource.typeToSegment} before {@code removeReady()} clears the map.
     * Prevents {@code BufferBuilder.renderedBufferCount} from staying pinned {@code >= 1}, which otherwise
     * grows the native buffer to 2 GiB and crashes with signed int overflow {@code OutOfMemoryError}.
     */
    public static int releaseUnreleasedOculusSegments(Map<?, ?> typeToSegment) {
        if (typeToSegment == null || typeToSegment.isEmpty()
                || BUFFER_SEGMENT_RENDERED_BUFFER == null || RENDERED_BUFFER_RELEASED == null) {
            return 0;
        }
        int released = 0;
        for (Object val : typeToSegment.values()) {
            if (!(val instanceof List<?> list)) {
                continue;
            }
            for (int i = 0, n = list.size(); i < n; i++) {
                Object seg = list.get(i);
                if (seg == null) {
                    continue;
                }
                try {
                    BufferBuilder.RenderedBuffer rb = (BufferBuilder.RenderedBuffer) BUFFER_SEGMENT_RENDERED_BUFFER.invoke(seg);
                    if (rb != null && !((boolean) RENDERED_BUFFER_RELEASED.invoke(rb))) {
                        rb.m_231200_();
                        released++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (released > 0) {
            leakedOculusSegmentsReleased += released;
        }
        return released;
    }

    /**
     * Returns Oculus's translucent particle shader ({@code ShaderAccess.getParticleTranslucentShader()},
     * i.e. {@code ShaderKey.PARTICLES_TRANS} -> {@code gbuffers_textured}), or null if unavailable.
     */
    public static ShaderInstance getParticleTranslucentShader() {
        MethodHandle h = GET_PARTICLE_TRANS_SHADER;
        if (h == null) return null;
        try {
            return (ShaderInstance) h.invokeExact();
        } catch (Throwable t) {
            return null;
        }
    }

    public static int currentEntityId() {
        if (CAPTURED_STATE == null || GET_ENTITY_ID == null) return 0;
        try {
            return (int) GET_ENTITY_ID.invoke(CAPTURED_STATE);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int currentBlockEntityId() {
        if (CAPTURED_STATE == null || GET_BE_ID == null) return 0;
        try {
            return (int) GET_BE_ID.invoke(CAPTURED_STATE);
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int currentRenderedItemId() {
        if (CAPTURED_STATE == null || GET_ITEM_ID == null) return 0;
        try {
            return (int) GET_ITEM_ID.invoke(CAPTURED_STATE);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Returns the active Oculus WorldRenderingPipeline object identity, or null when absent/inactive. */
    public static Object currentPipeline() {
        if (GET_PIPELINE_MANAGER == null || GET_PIPELINE_NULLABLE == null) return null;
        try {
            Object pm = GET_PIPELINE_MANAGER.invoke();
            return pm != null ? GET_PIPELINE_NULLABLE.invoke(pm) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Monotonic counter incremented by Oculus on every shaderpack reload / switch / dimension pipeline rebuild. */
    public static int currentPipelineVersion() {
        if (GET_PIPELINE_MANAGER == null || GET_PIPELINE_VERSION == null) return 0;
        try {
            Object pm = GET_PIPELINE_MANAGER.invoke();
            return pm != null ? (int) GET_PIPELINE_VERSION.invoke(pm) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static Matrix4f shadowProjection() {
        if (GET_SHADOW_PROJECTION == null) return null;
        try {
            return (Matrix4f) GET_SHADOW_PROJECTION.invokeExact();
        } catch (Throwable t) {
            return null;
        }
    }

    public static Matrix4f shadowModelView() {
        if (GET_SHADOW_MODELVIEW == null) return null;
        try {
            return (Matrix4f) GET_SHADOW_MODELVIEW.invokeExact();
        } catch (Throwable t) {
            return null;
        }
    }
}
