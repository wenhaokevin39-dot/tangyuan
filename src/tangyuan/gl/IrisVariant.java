package tangyuan.gl;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Private GL 4.3 instanced shader variant derived from an active Oculus / Iris
 * {@code ExtendedShader} or {@code FallbackShader} program.
 *
 * Key guarantees:
 * - Preserves 100% of MRT fragment output locations via GL_PROGRAM_OUTPUT / glBindFragDataLocation
 *   plus post-link verification.
 * - Uses global-scope patched variables (tyPos, tyNormal, tyTangent, tyUv2) with declaration-safe
 *   whole-file renaming so helper functions declared before main() (such as ftransform() and
 *   GetLightMapCoordinates() in BSL & Complementary) receive exact instanced attributes.
 * - Supports all standard GLSL uniform types (float/int/uint/bool scalars, vec2-4, mat2-4,
 *   arrays, UBO block bindings, and cached one-time sampler/image unit copies).
 */
final class IrisVariant {
    static final int SLOT_POS = 0;
    static final int SLOT_COLOR = 1;
    static final int SLOT_UV0 = 2;
    static final int SLOT_UV1 = 3;
    static final int SLOT_UV2 = 4;
    static final int SLOT_NORMAL = 5;
    static final int SLOT_POSE = 6; // occupies 6, 7, 8, 9
    static final int SLOT_TANGENT = 10;
    static final int SLOT_MID_TEX = 11;
    static final int SLOT_IRIS_ENTITY = 12;
    static final int SLOT_BONE_ID = 13;
    static final int SLOT_MID_BLOCK = 13; // rigid-only disabled constant (0,0,0) for shadow.vsh at_midBlock
    static final int SLOT_VERT_LIGHT = SLOT_MID_BLOCK; // rigid-only packed 8-bit lightmap (mutually exclusive with at_midBlock)
    static final int SLOT_BONE_BASE = 14;
    static final int SLOT_VERT_COLOR = 14; // rigid-only normalized RGBA8 per-vertex color
    static final int SLOT_MC_ENTITY = 15;

    enum DynKind {
        NONE,
        TEXTURE_MAT, COLOR_MODULATOR, GLINT_ALPHA,
        FOG_START, FOG_END, FOG_COLOR, FOG_COLOR3, FOG_SHAPE,
        GTEXTURE_SIZE, ATLAS_SIZE, BLEND_FUNC, RENDER_STAGE,
        ENTITY_ID, BLOCK_ENTITY_ID, ITEM_ID
    }

    interface DynamicUniformProvider {
        boolean fogChanged();
        void uploadTextureMat(int loc, float[] mat4Tmp);
        void uploadColorModulator(int loc);
        void uploadGlintAlpha(int loc);
        void uploadFogStart(int loc);
        void uploadFogEnd(int loc);
        void uploadFogColor(int loc);
        void uploadFogColor3(int loc);
        void uploadFogShape(int loc);
        void uploadGtextureSize(int loc, int[] iTmp);
        void uploadAtlasSize(int loc, int[] iTmp);
        void uploadBlendFunc(int loc, int[] iTmp);
        void uploadRenderStage(int loc);
        void uploadEntityId(int loc);
        void uploadBlockEntityId(int loc);
        void uploadItemId(int loc);
    }

    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)\\s*\\{");
    private static final Pattern VERSION = Pattern.compile("(?m)^\\s*#version\\s+(\\d+)[^\\r\\n]*");

    private static final String SENTINEL_POS = "__TY_DECL_POS_9831__";
    private static final String SENTINEL_NORM = "__TY_DECL_NORM_9831__";
    private static final String SENTINEL_TAN = "__TY_DECL_TAN_9831__";
    private static final String SENTINEL_UV2 = "__TY_DECL_UV2_9831__";
    private static final String SENTINEL_COLOR = "__TY_DECL_COLOR_9831__";
    private static final String SENTINEL_UV0 = "__TY_DECL_UV0_9831__";
    private static final String SENTINEL_MIDTEX = "__TY_DECL_MIDTEX_9831__";

    /** Pure-Java GLSL patch result so IrisShaderCheck can test real shaderpacks without a GL context. */
    static final class PatchResult {
        final String source;
        final boolean irisPrefix;
        final boolean hasNormal;
        final boolean hasTangent;
        final boolean hasUv2;
        final boolean floatUv1;
        final boolean floatUv2;
        final boolean hasVertLight;

        PatchResult(String source, boolean irisPrefix, boolean hasNormal, boolean hasTangent,
                    boolean hasUv2, boolean floatUv1, boolean floatUv2, boolean hasVertLight) {
            this.source = source;
            this.irisPrefix = irisPrefix;
            this.hasNormal = hasNormal;
            this.hasTangent = hasTangent;
            this.hasUv2 = hasUv2;
            this.floatUv1 = floatUv1;
            this.floatUv2 = floatUv2;
            this.hasVertLight = hasVertLight;
        }
    }

    private static Pattern declPattern(String typeAlternation, String name) {
        return Pattern.compile(
                "(?:layout\\s*\\([^)]*\\)\\s*)?\\b(?:in|attribute)\\s+(?:(?:highp|mediump|lowp)\\s+)?("
                        + typeAlternation + ")\\s+" + name + "\\s*;");
    }

    private static boolean containsWord(String src, String word) {
        return Pattern.compile("\\b" + word + "\\b").matcher(src).find();
    }

    /**
     * Patches a compiled Iris/Oculus vertex shader source for hardware instancing (rigid or rigged).
     * Pure Java (zero GL calls) so it is exhaustively testable offline.
     */
    static PatchResult patchVertexSource(String src, boolean transformNormal, boolean rigged) {
        if (src == null || src.isEmpty()) {
            throw new IllegalArgumentException("empty vertex shader source");
        }
        if (containsWord(src, "gl_VertexID") || containsWord(src, "gl_InstanceID")
                || containsWord(src, "tyPose") || containsWord(src, "tyPos")
                || containsWord(src, "tyNormal") || containsWord(src, "tyTangent")) {
            throw new IllegalArgumentException("unsupported vertex shader identifier");
        }
        if (rigged && (containsWord(src, "tyBoneId") || containsWord(src, "tyBoneBase")
                || containsWord(src, "tyBones") || containsWord(src, "tySkin")
                || containsWord(src, "tyUv2") || containsWord(src, "tyGlow"))) {
            throw new IllegalArgumentException("unsupported rigged vertex shader identifier");
        }
        if (!rigged && (containsWord(src, "tyVertColor") || containsWord(src, "tyColor")
                || containsWord(src, "tyUv0") || containsWord(src, "tyMidTex")
                || containsWord(src, "tyUvOff") || containsWord(src, "tyP")
                || containsWord(src, "tyVertLight") || containsWord(src, "tyVb")
                || containsWord(src, "tyVs"))) {
            throw new IllegalArgumentException("unsupported rigid vertex shader identifier");
        }
        if (!MAIN.matcher(src).find()) {
            throw new IllegalArgumentException("missing main() in vertex shader");
        }

        Matcher irisPosM = declPattern("vec3", "iris_Position").matcher(src);
        Matcher vanPosM = declPattern("vec3", "Position").matcher(src);
        boolean irisPrefix;
        String posDecl;
        if (irisPosM.find()) {
            irisPrefix = true;
            posDecl = irisPosM.group(0);
        } else if (vanPosM.find()) {
            irisPrefix = false;
            posDecl = vanPosM.group(0);
        } else {
            throw new IllegalArgumentException("missing iris_Position / Position vertex input");
        }

        String posName = irisPrefix ? "iris_Position" : "Position";
        String colorName = irisPrefix ? "iris_Color" : "Color";
        String uv0Name = irisPrefix ? "iris_UV0" : "UV0";
        String normName = irisPrefix ? "iris_Normal" : "Normal";
        String uv1Name = irisPrefix ? "iris_UV1" : "UV1";
        String uv2Name = irisPrefix ? "iris_UV2" : "UV2";

        Matcher colorM = declPattern("vec4", colorName).matcher(src);
        boolean hasColor = colorM.find();
        String colorDecl = hasColor ? colorM.group(0) : null;

        Matcher uv0M = declPattern("vec2", uv0Name).matcher(src);
        boolean hasUv0 = uv0M.find();
        String uv0Decl = hasUv0 ? uv0M.group(0) : null;

        Matcher midTexM = declPattern("vec4|vec2", "mc_midTexCoord").matcher(src);
        boolean hasMidTex = midTexM.find();
        String midTexDecl = hasMidTex ? midTexM.group(0) : null;
        boolean midTexVec4 = hasMidTex && "vec4".equals(midTexM.group(1));

        Matcher normM = declPattern("vec3", normName).matcher(src);
        boolean hasNormal = normM.find();
        String normDecl = hasNormal ? normM.group(0) : null;
        if (transformNormal && !hasNormal && containsWord(src, normName)) {
            throw new IllegalArgumentException("unsupported " + normName + " declaration");
        }

        Matcher tanM = declPattern("vec4", "at_tangent").matcher(src);
        boolean hasTangent = tanM.find();
        String tanDecl = hasTangent ? tanM.group(0) : null;
        if (transformNormal && !hasTangent && containsWord(src, "at_tangent")) {
            throw new IllegalArgumentException("unsupported at_tangent declaration");
        }

        Matcher uv1M = declPattern("ivec2|vec2", uv1Name).matcher(src);
        boolean floatUv1 = uv1M.find() && "vec2".equals(uv1M.group(1));

        Matcher uv2M = declPattern("ivec2|vec2", uv2Name).matcher(src);
        boolean hasUv2 = uv2M.find();
        String uv2Decl = hasUv2 ? uv2M.group(0) : null;
        boolean floatUv2 = hasUv2 && "vec2".equals(uv2M.group(1));
        if (rigged && !hasUv2 && containsWord(src, uv2Name)) {
            throw new IllegalArgumentException("unsupported " + uv2Name + " declaration");
        }
        boolean hasMidBlock = declPattern("vec3|ivec3|vec4|ivec4", "at_midBlock").matcher(src).find();
        boolean wantVertLight = !rigged && hasUv2 && !hasMidBlock;
        if (wantVertLight && containsWord(src, "tyUv2")) {
            throw new IllegalArgumentException("unsupported rigid vertex shader identifier tyUv2");
        }
        boolean patchUv2 = (rigged && hasUv2) || wantVertLight;

        // Declaration-safe whole-file identifier replacement so helper functions before main()
        // (e.g. ftransform(), GetLightMapCoordinates()) also read the instanced transformed values.
        String patched = src.replace(posDecl, SENTINEL_POS);
        if (transformNormal && hasNormal) {
            patched = patched.replace(normDecl, SENTINEL_NORM);
        }
        if (transformNormal && hasTangent) {
            patched = patched.replace(tanDecl, SENTINEL_TAN);
        }
        if (patchUv2) {
            patched = patched.replace(uv2Decl, SENTINEL_UV2);
        }
        if (!rigged && hasColor) {
            patched = patched.replace(colorDecl, SENTINEL_COLOR);
        }
        if (!rigged && hasUv0) {
            patched = patched.replace(uv0Decl, SENTINEL_UV0);
        }
        if (!rigged && hasMidTex) {
            patched = patched.replace(midTexDecl, SENTINEL_MIDTEX);
        }

        patched = patched.replaceAll("\\b" + posName + "\\b", "tyPos");
        if (transformNormal && hasNormal) {
            patched = patched.replaceAll("\\b" + normName + "\\b", "tyNormal");
        }
        if (transformNormal && hasTangent) {
            patched = patched.replaceAll("\\bat_tangent\\b", "tyTangent");
        }
        if (patchUv2) {
            patched = patched.replaceAll("\\b" + uv2Name + "\\b", "tyUv2");
        }
        if (!rigged && hasColor) {
            patched = patched.replaceAll("\\b" + colorName + "\\b", "tyColor");
        }
        if (!rigged && hasUv0) {
            patched = patched.replaceAll("\\b" + uv0Name + "\\b", "tyUv0");
        }
        if (!rigged && hasMidTex) {
            patched = patched.replaceAll("\\bmc_midTexCoord\\b", "tyMidTex");
        }

        patched = patched.replace(SENTINEL_POS, posDecl + "\nvec3 tyPos;");
        if (transformNormal && hasNormal) {
            patched = patched.replace(SENTINEL_NORM, normDecl + "\nvec3 tyNormal;");
        }
        if (transformNormal && hasTangent) {
            patched = patched.replace(SENTINEL_TAN, tanDecl + "\nvec4 tyTangent;");
        }
        if (patchUv2) {
            patched = patched.replace(SENTINEL_UV2, uv2Decl + "\n" + (floatUv2 ? "vec2" : "ivec2") + " tyUv2;");
        }
        if (!rigged && hasColor) {
            patched = patched.replace(SENTINEL_COLOR, colorDecl + "\nvec4 tyColor;");
        }
        if (!rigged && hasUv0) {
            patched = patched.replace(SENTINEL_UV0, uv0Decl + "\nvec2 tyUv0;");
        }
        if (!rigged && hasMidTex) {
            patched = patched.replace(SENTINEL_MIDTEX, midTexDecl + "\n" + (midTexVec4 ? "vec4" : "vec2") + " tyMidTex;");
        }

        Matcher mainM = MAIN.matcher(patched);
        if (!mainM.find()) {
            throw new IllegalStateException("main() vanished during Iris shader patch");
        }
        String prefix = patched.substring(0, mainM.start());
        String mainHeader = mainM.group();
        String body = patched.substring(mainM.end());

        if (rigged) {
            Matcher ver = VERSION.matcher(prefix);
            if (ver.find()) {
                int glslVer = Integer.parseInt(ver.group(1));
                if (glslVer < 430) {
                    int end = ver.end();
                    prefix = prefix.substring(0, end)
                            + "\n#extension GL_ARB_shader_storage_buffer_object : require\n"
                            + "#extension GL_ARB_shading_language_420pack : require\n"
                            + prefix.substring(end);
                }
            }
        }

        String invariantDecl = (!containsWord(src, "gl_PerVertex") && !containsWord(src, "invariant"))
                ? "\ninvariant gl_Position;\n"
                : "\n";
        String decls;
        StringBuilder inject = new StringBuilder(384);
        String matVar;
        if (rigged) {
            decls = invariantDecl
                    + "layout(std430, binding = 7) readonly buffer TyBoneBuf { mat4 tyBones[]; };\n"
                    + "in mat4 tyPose;\n"
                    + "in int tyBoneId;\n"
                    + "in int tyBoneBase;\n";
            inject.append("\nmat4 tyB = tyBones[tyBoneBase + tyBoneId];\n")
                    .append("bool tyGlow = tyB[0][3] > 0.5;\n")
                    .append("tyB[0][3] = 0.0;\n")
                    .append("mat4 tySkin = tyPose * tyB;\n");
            matVar = "tySkin";
        } else {
            decls = invariantDecl
                    + "in mat4 tyPose;\n"
                    + (hasColor ? "in vec4 tyVertColor;\n" : "")
                    + (wantVertLight ? "in int tyVertLight;\n" : "");
            inject.append("\nvec2 tyUvOff = vec2(tyPose[0][3], tyPose[1][3]);\n")
                    .append("mat4 tyP = tyPose;\n")
                    .append("tyP[0][3] = 0.0;\n")
                    .append("tyP[1][3] = 0.0;\n");
            matVar = "tyP";
        }

        inject.append("tyPos = (").append(matVar).append(" * vec4(").append(posName).append(", 1.0)).xyz;\n");
        if (!rigged && hasColor) {
            inject.append("tyColor = ").append(colorName).append(" * tyVertColor;\n");
        }
        if (!rigged && hasUv0) {
            inject.append("tyUv0 = ").append(uv0Name).append(" + tyUvOff;\n");
        }
        if (!rigged && hasMidTex) {
            if (midTexVec4) {
                inject.append("tyMidTex = mc_midTexCoord + vec4(tyUvOff, 0.0, 0.0);\n");
            } else {
                inject.append("tyMidTex = mc_midTexCoord + tyUvOff;\n");
            }
        }
        if (transformNormal && (hasNormal || hasTangent)) {
            inject.append("mat3 tyM3 = mat3(").append(matVar).append(");\n")
                    .append("float tyDet = determinant(tyM3);\n");
            if (hasNormal) {
                inject.append("vec3 tyNormRaw = abs(tyDet) > 1e-8 ? (transpose(inverse(tyM3)) * ")
                        .append(normName).append(") : ").append(normName).append(";\n")
                        .append("float tyNormLen = length(tyNormRaw);\n")
                        .append("tyNormal = tyNormLen > 1e-6 ? (tyNormRaw / tyNormLen) : ")
                        .append(normName).append(";\n");
            }
            if (hasTangent) {
                inject.append("vec3 tyTanRaw = tyM3 * at_tangent.xyz;\n")
                        .append("float tyTanLen = length(tyTanRaw);\n")
                        .append("tyTangent = vec4(tyTanLen > 1e-6 ? (tyTanRaw / tyTanLen) : at_tangent.xyz, ")
                        .append("tyDet < 0.0 ? -at_tangent.w : at_tangent.w);\n");
            }
        }
        if (rigged && hasUv2) {
            if (floatUv2) {
                inject.append("tyUv2 = tyGlow ? vec2(240.0, 240.0) : ").append(uv2Name).append(";\n");
            } else {
                inject.append("tyUv2 = tyGlow ? ivec2(240, 240) : ").append(uv2Name).append(";\n");
            }
        } else if (wantVertLight) {
            inject.append("int tyVb = (tyVertLight & 15) << 4;\n")
                    .append("int tyVs = ((tyVertLight >> 4) & 15) << 4;\n");
            if (floatUv2) {
                inject.append("tyUv2 = max(").append(uv2Name).append(", vec2(float(tyVb), float(tyVs)));\n");
            } else {
                inject.append("tyUv2 = max(").append(uv2Name).append(", ivec2(tyVb, tyVs));\n");
            }
        }

        String finalSrc = prefix + decls + mainHeader + inject + body;
        return new PatchResult(finalSrc, irisPrefix, hasNormal, hasTangent, hasUv2, floatUv1, floatUv2, wantVertLight);
    }

    private static boolean isOpaqueSamplerOrImage(int type) {
        return switch (type) {
            case GL_SAMPLER_1D, GL_SAMPLER_2D, GL_SAMPLER_3D, GL_SAMPLER_CUBE,
                 GL_SAMPLER_1D_SHADOW, GL_SAMPLER_2D_SHADOW,
                 GL_SAMPLER_1D_ARRAY, GL_SAMPLER_2D_ARRAY,
                 GL_SAMPLER_1D_ARRAY_SHADOW, GL_SAMPLER_2D_ARRAY_SHADOW,
                 GL_SAMPLER_2D_MULTISAMPLE, GL_SAMPLER_2D_MULTISAMPLE_ARRAY,
                 GL_SAMPLER_CUBE_SHADOW, GL_SAMPLER_BUFFER, GL_SAMPLER_2D_RECT, GL_SAMPLER_2D_RECT_SHADOW,
                 GL_INT_SAMPLER_1D, GL_INT_SAMPLER_2D, GL_INT_SAMPLER_3D, GL_INT_SAMPLER_CUBE,
                 GL_INT_SAMPLER_1D_ARRAY, GL_INT_SAMPLER_2D_ARRAY,
                 GL_INT_SAMPLER_2D_MULTISAMPLE, GL_INT_SAMPLER_2D_MULTISAMPLE_ARRAY,
                 GL_INT_SAMPLER_BUFFER, GL_INT_SAMPLER_2D_RECT,
                 GL_UNSIGNED_INT_SAMPLER_1D, GL_UNSIGNED_INT_SAMPLER_2D, GL_UNSIGNED_INT_SAMPLER_3D, GL_UNSIGNED_INT_SAMPLER_CUBE,
                 GL_UNSIGNED_INT_SAMPLER_1D_ARRAY, GL_UNSIGNED_INT_SAMPLER_2D_ARRAY,
                 GL_UNSIGNED_INT_SAMPLER_2D_MULTISAMPLE, GL_UNSIGNED_INT_SAMPLER_2D_MULTISAMPLE_ARRAY,
                 GL_UNSIGNED_INT_SAMPLER_BUFFER, GL_UNSIGNED_INT_SAMPLER_2D_RECT,
                 GL_IMAGE_1D, GL_IMAGE_2D, GL_IMAGE_3D, GL_IMAGE_2D_RECT, GL_IMAGE_CUBE,
                 GL_IMAGE_BUFFER, GL_IMAGE_1D_ARRAY, GL_IMAGE_2D_ARRAY, GL_IMAGE_2D_MULTISAMPLE, GL_IMAGE_2D_MULTISAMPLE_ARRAY,
                 GL_INT_IMAGE_1D, GL_INT_IMAGE_2D, GL_INT_IMAGE_3D, GL_INT_IMAGE_2D_RECT, GL_INT_IMAGE_CUBE,
                 GL_INT_IMAGE_BUFFER, GL_INT_IMAGE_1D_ARRAY, GL_INT_IMAGE_2D_ARRAY,
                 GL_UNSIGNED_INT_IMAGE_1D, GL_UNSIGNED_INT_IMAGE_2D, GL_UNSIGNED_INT_IMAGE_3D, GL_UNSIGNED_INT_IMAGE_2D_RECT,
                 GL_UNSIGNED_INT_IMAGE_CUBE, GL_UNSIGNED_INT_IMAGE_BUFFER, GL_UNSIGNED_INT_IMAGE_1D_ARRAY, GL_UNSIGNED_INT_IMAGE_2D_ARRAY -> true;
            default -> false;
        };
    }

    static boolean isSupportedMcEntityType(int glType) {
        return glType == GL_FLOAT_VEC4 || glType == GL_INT_VEC4
                || glType == GL_FLOAT_VEC3 || glType == GL_INT_VEC3
                || glType == GL_FLOAT_VEC2 || glType == GL_INT_VEC2
                || glType == GL_FLOAT || glType == GL_INT;
    }

    static boolean isIntMcEntityType(int glType) {
        return glType == GL_INT_VEC4 || glType == GL_INT_VEC3
                || glType == GL_INT_VEC2 || glType == GL_INT;
    }

    static boolean canOmitDeadSourceUniform(int glType) {
        return !isOpaqueSamplerOrImage(glType);
    }

    static DynKind classifyDynamicUniform(String name, int type) {
        return switch (name) {
            case "iris_TextureMat", "TextureMat" -> type == GL_FLOAT_MAT4 ? DynKind.TEXTURE_MAT : DynKind.NONE;
            case "iris_ColorModulator", "ColorModulator" -> type == GL_FLOAT_VEC4 ? DynKind.COLOR_MODULATOR : DynKind.NONE;
            case "iris_GlintAlpha", "GlintAlpha" -> type == GL_FLOAT ? DynKind.GLINT_ALPHA : DynKind.NONE;
            case "iris_FogStart", "FogStart", "fogStart" -> type == GL_FLOAT ? DynKind.FOG_START : DynKind.NONE;
            case "iris_FogEnd", "FogEnd", "fogEnd" -> type == GL_FLOAT ? DynKind.FOG_END : DynKind.NONE;
            case "iris_FogColor", "FogColor" -> type == GL_FLOAT_VEC4 ? DynKind.FOG_COLOR : DynKind.NONE;
            case "fogColor" -> type == GL_FLOAT_VEC3 ? DynKind.FOG_COLOR3 : DynKind.NONE;
            case "iris_FogShape", "FogShape", "fogShape" -> type == GL_INT ? DynKind.FOG_SHAPE : DynKind.NONE;
            case "gtextureSize" -> type == GL_INT_VEC2 ? DynKind.GTEXTURE_SIZE : DynKind.NONE;
            case "atlasSize" -> type == GL_INT_VEC2 ? DynKind.ATLAS_SIZE : DynKind.NONE;
            case "blendFunc" -> type == GL_INT_VEC4 ? DynKind.BLEND_FUNC : DynKind.NONE;
            case "renderStage" -> type == GL_INT ? DynKind.RENDER_STAGE : DynKind.NONE;
            case "entityId" -> type == GL_INT ? DynKind.ENTITY_ID : DynKind.NONE;
            case "blockEntityId" -> type == GL_INT ? DynKind.BLOCK_ENTITY_ID : DynKind.NONE;
            case "currentRenderedItemId" -> type == GL_INT ? DynKind.ITEM_ID : DynKind.NONE;
            default -> DynKind.NONE;
        };
    }

    private static boolean isFogKind(DynKind k) {
        return k == DynKind.FOG_START || k == DynKind.FOG_END
                || k == DynKind.FOG_COLOR || k == DynKind.FOG_COLOR3 || k == DynKind.FOG_SHAPE;
    }

    private static final class UniformCopy {
        final int src, dst, type;
        final boolean opaque;
        final DynKind dynKind;
        boolean opaqueInitialized;

        UniformCopy(int src, int dst, int type, boolean opaque, DynKind dynKind) {
            this.src = src;
            this.dst = dst;
            this.type = type;
            this.opaque = opaque;
            this.dynKind = dynKind;
        }
    }

    private static final class UboBinding {
        final int srcIndex, dstIndex;

        UboBinding(int srcIndex, int dstIndex) {
            this.srcIndex = srcIndex;
            this.dstIndex = dstIndex;
        }
    }

    final Object sourceOwner;
    final int source;
    final int id;
    final boolean transformNormal;
    final boolean rigged;
    final boolean irisPrefix;
    final boolean floatUv1;
    final boolean floatUv2;
    final boolean hasMcEntity;
    final boolean mcEntityInt;
    final boolean hasMidBlock;
    final boolean midBlockInt;
    final boolean hasVertLight;

    private final UniformCopy[] uniforms;
    private final UniformCopy[] dynamicUniforms;
    private final UboBinding[] uboBindings;
    private final float[] fTmp = new float[16];
    private final int[] iTmp = new int[4];
    private long lastSyncEpoch;

    IrisVariant(Object sourceOwner, int program, Variant.Stages provider, boolean transformNormal, boolean rigged) {
        this.sourceOwner = sourceOwner;
        this.source = program;
        this.transformNormal = transformNormal;
        this.rigged = rigged;

        int attached = glGetProgrami(program, GL_ATTACHED_SHADERS);
        int[] shaders = fetchTwoStages(program, provider, attached);
        int vs = 0, fs = 0;
        for (int shader : shaders) {
            if (!glIsShader(shader) || glGetShaderi(shader, GL_COMPILE_STATUS) == 0) {
                throw new IllegalArgumentException("invalid shader object");
            }
            int type = glGetShaderi(shader, GL_SHADER_TYPE);
            if (type == GL_VERTEX_SHADER) vs = shader;
            else if (type == GL_FRAGMENT_SHADER) fs = shader;
            else throw new IllegalArgumentException("unsupported extra shader stage type=" + type);
        }
        if (vs == 0 || fs == 0) {
            throw new IllegalArgumentException("missing vertex or fragment stage");
        }

        String origVsSrc = glGetShaderSource(vs);
        PatchResult patch = patchVertexSource(origVsSrc, transformNormal, rigged);
        this.irisPrefix = patch.irisPrefix;

        // Collect all MRT fragment outputs from source before linking so colortex0..15 match bit-for-bit.
        Map<String, Integer> fragOutputs = readFragOutputs(program);

        int vertex = glCreateShader(GL_VERTEX_SHADER);
        int prog = glCreateProgram();
        if (vertex == 0 || prog == 0) {
            if (vertex != 0) glDeleteShader(vertex);
            if (prog != 0) glDeleteProgram(prog);
            throw new IllegalStateException("failed to allocate IrisVariant GL objects");
        }

        boolean localFloatUv1 = patch.floatUv1;
        boolean localFloatUv2 = patch.floatUv2;
        boolean localHasMcEntity = false;
        boolean localMcEntityInt = false;
        boolean localHasMidBlock = false;
        boolean localMidBlockInt = false;
        boolean localHasVertLight = false;
        List<UniformCopy> copyList = new ArrayList<>(32);
        List<UniformCopy> dynList = new ArrayList<>(8);
        List<UboBinding> uboList = new ArrayList<>(2);
        try {
            glShaderSource(vertex, patch.source);
            glCompileShader(vertex);
            if (glGetShaderi(vertex, GL_COMPILE_STATUS) == 0) {
                throw new IllegalStateException("IrisVariant VS compile failed: " + glGetShaderInfoLog(vertex));
            }
            glAttachShader(prog, vertex);
            glAttachShader(prog, fs);

            // Bind attribute slots deterministically
            glBindAttribLocation(prog, SLOT_POS, irisPrefix ? "iris_Position" : "Position");
            glBindAttribLocation(prog, SLOT_COLOR, irisPrefix ? "iris_Color" : "Color");
            glBindAttribLocation(prog, SLOT_UV0, irisPrefix ? "iris_UV0" : "UV0");
            glBindAttribLocation(prog, SLOT_UV1, irisPrefix ? "iris_UV1" : "UV1");
            glBindAttribLocation(prog, SLOT_UV2, irisPrefix ? "iris_UV2" : "UV2");
            glBindAttribLocation(prog, SLOT_NORMAL, irisPrefix ? "iris_Normal" : "Normal");
            glBindAttribLocation(prog, SLOT_POSE, "tyPose");
            glBindAttribLocation(prog, SLOT_TANGENT, "at_tangent");
            glBindAttribLocation(prog, SLOT_MID_TEX, "mc_midTexCoord");
            glBindAttribLocation(prog, SLOT_IRIS_ENTITY, "iris_Entity");
            if (rigged) {
                glBindAttribLocation(prog, SLOT_BONE_ID, "tyBoneId");
                glBindAttribLocation(prog, SLOT_BONE_BASE, "tyBoneBase");
            } else {
                if (patch.hasVertLight) {
                    glBindAttribLocation(prog, SLOT_VERT_LIGHT, "tyVertLight");
                } else {
                    glBindAttribLocation(prog, SLOT_MID_BLOCK, "at_midBlock");
                }
                glBindAttribLocation(prog, SLOT_VERT_COLOR, "tyVertColor");
            }
            glBindAttribLocation(prog, SLOT_MC_ENTITY, "mc_Entity");

            for (Map.Entry<String, Integer> e : fragOutputs.entrySet()) {
                glBindFragDataLocation(prog, e.getValue(), e.getKey());
            }

            glLinkProgram(prog);
            int linkOk = glGetProgrami(prog, GL_LINK_STATUS);
            // Detach both shader objects immediately after link so Oculus's fs handle has zero lingering refs.
            glDetachShader(prog, vertex);
            glDetachShader(prog, fs);
            if (linkOk == 0) {
                throw new IllegalStateException("IrisVariant link failed: " + glGetProgramInfoLog(prog));
            }

            // Verify MRT fragment output locations are 100% preserved
            for (Map.Entry<String, Integer> e : fragOutputs.entrySet()) {
                int actualLoc = glGetFragDataLocation(prog, e.getKey());
                if (actualLoc != e.getValue()) {
                    throw new IllegalStateException("MRT output mismatch for " + e.getKey()
                            + ": expected=" + e.getValue() + " actual=" + actualLoc);
                }
            }

            // Validate active vertex attributes & resolve exact UV1/UV2 float/int types
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer typeBuf = stack.mallocInt(1);
                IntBuffer sizeBuf = stack.mallocInt(1);
                int attrCount = glGetProgrami(prog, GL_ACTIVE_ATTRIBUTES);
                for (int i = 0; i < attrCount; i++) {
                    String name = glGetActiveAttrib(prog, i, sizeBuf, typeBuf);
                    if (name.startsWith("gl_")) continue;
                    int slot = glGetAttribLocation(prog, name);
                    int t = typeBuf.get(0);
                    if (slot == SLOT_POS && (name.equals("iris_Position") || name.equals("Position")) && t == GL_FLOAT_VEC3) {
                        continue;
                    }
                    if (slot == SLOT_COLOR && (name.equals("iris_Color") || name.equals("Color")) && t == GL_FLOAT_VEC4) {
                        continue;
                    }
                    if (slot == SLOT_UV0 && (name.equals("iris_UV0") || name.equals("UV0")) && t == GL_FLOAT_VEC2) {
                        continue;
                    }
                    if (slot == SLOT_UV1 && (name.equals("iris_UV1") || name.equals("UV1"))
                            && (t == GL_INT_VEC2 || t == GL_FLOAT_VEC2)) {
                        localFloatUv1 = (t == GL_FLOAT_VEC2);
                        continue;
                    }
                    if (slot == SLOT_UV2 && (name.equals("iris_UV2") || name.equals("UV2"))
                            && (t == GL_INT_VEC2 || t == GL_FLOAT_VEC2)) {
                        localFloatUv2 = (t == GL_FLOAT_VEC2);
                        continue;
                    }
                    if (slot == SLOT_NORMAL && (name.equals("iris_Normal") || name.equals("Normal")) && t == GL_FLOAT_VEC3) {
                        continue;
                    }
                    if (slot == SLOT_POSE && name.equals("tyPose") && t == GL_FLOAT_MAT4) {
                        continue;
                    }
                    if (slot == SLOT_TANGENT && name.equals("at_tangent") && t == GL_FLOAT_VEC4) {
                        continue;
                    }
                    if (slot == SLOT_MID_TEX && name.equals("mc_midTexCoord")
                            && (t == GL_FLOAT_VEC2 || t == GL_FLOAT_VEC4)) {
                        continue;
                    }
                    if (slot == SLOT_IRIS_ENTITY && name.equals("iris_Entity")
                            && (t == GL_INT_VEC3 || t == GL_FLOAT_VEC3)) {
                        if (t == GL_FLOAT_VEC3) {
                            throw new IllegalArgumentException("unsupported float iris_Entity");
                        }
                        continue;
                    }
                    if (rigged && slot == SLOT_BONE_ID && name.equals("tyBoneId") && t == GL_INT) {
                        continue;
                    }
                    if (rigged && slot == SLOT_BONE_BASE && name.equals("tyBoneBase") && t == GL_INT) {
                        continue;
                    }
                    if (slot == SLOT_MC_ENTITY && name.equals("mc_Entity") && isSupportedMcEntityType(t)) {
                        localHasMcEntity = true;
                        localMcEntityInt = isIntMcEntityType(t);
                        continue;
                    }
                    if (!rigged && slot == SLOT_VERT_LIGHT && name.equals("tyVertLight") && t == GL_INT) {
                        localHasVertLight = true;
                        continue;
                    }
                    if (!rigged && slot == SLOT_MID_BLOCK && name.equals("at_midBlock")
                            && (t == GL_FLOAT_VEC3 || t == GL_INT_VEC3 || t == GL_FLOAT_VEC4 || t == GL_INT_VEC4)) {
                        localHasMidBlock = true;
                        localMidBlockInt = (t == GL_INT_VEC3 || t == GL_INT_VEC4);
                        continue;
                    }
                    if (!rigged && slot == SLOT_VERT_COLOR && name.equals("tyVertColor") && t == GL_FLOAT_VEC4) {
                        continue;
                    }
                    throw new IllegalArgumentException("unsupported active attribute name=" + name + " slot=" + slot + " type=" + t);
                }

                if (glGetAttribLocation(prog, "tyPose") != SLOT_POSE) {
                    throw new IllegalArgumentException("tyPose missing at slot 6");
                }
                if (rigged) {
                    if (glGetAttribLocation(prog, "tyBoneId") != SLOT_BONE_ID) {
                        throw new IllegalArgumentException("tyBoneId missing at slot 13");
                    }
                    if (glGetAttribLocation(prog, "tyBoneBase") != SLOT_BONE_BASE) {
                        throw new IllegalArgumentException("tyBoneBase missing at slot 14");
                    }
                }

                // Collect active uniforms from source & map every active uniform in prog
                Map<String, Integer> srcUniformTypes = new HashMap<>();
                int srcUniformCount = glGetProgrami(source, GL_ACTIVE_UNIFORMS);
                for (int i = 0; i < srcUniformCount; i++) {
                    String uName = glGetActiveUniform(source, i, sizeBuf, typeBuf);
                    srcUniformTypes.put(uName, typeBuf.get(0));
                }

                int dstUniformCount = glGetProgrami(prog, GL_ACTIVE_UNIFORMS);
                IntBuffer idxBuf = stack.mallocInt(1);
                IntBuffer blockBuf = stack.mallocInt(1);
                for (int i = 0; i < dstUniformCount; i++) {
                    String uName = glGetActiveUniform(prog, i, sizeBuf, typeBuf);
                    int uSize = sizeBuf.get(0);
                    int uType = typeBuf.get(0);

                    idxBuf.put(0, i);
                    glGetActiveUniformsiv(prog, idxBuf, GL_UNIFORM_BLOCK_INDEX, blockBuf);
                    if (blockBuf.get(0) >= 0) {
                        // Uniform belongs to a UBO block (handled via glUniformBlockBinding below)
                        continue;
                    }

                    Integer srcType = srcUniformTypes.get(uName);
                    if (srcType == null) {
                        validateUniformTypeSupported(uName, uType);
                        if (!canOmitDeadSourceUniform(uType)) {
                            throw new IllegalArgumentException("uniform type mismatch for " + uName);
                        }
                        DynKind dk = classifyDynamicUniform(uName, uType);
                        if (dk != DynKind.NONE && uSize <= 1) {
                            int dstLoc = glGetUniformLocation(prog, uName);
                            if (dstLoc < 0) {
                                throw new IllegalArgumentException("uniform location missing for " + uName);
                            }
                            UniformCopy uc = new UniformCopy(-1, dstLoc, uType, false, dk);
                            copyList.add(uc);
                            dynList.add(uc);
                        }
                        continue;
                    }
                    if (srcType != uType) {
                        throw new IllegalArgumentException("uniform type mismatch for " + uName);
                    }
                    validateUniformTypeSupported(uName, uType);
                    boolean opaque = isOpaqueSamplerOrImage(uType);
                    DynKind dk = opaque ? DynKind.NONE : classifyDynamicUniform(uName, uType);
                    if (uSize <= 1) {
                        int srcLoc = glGetUniformLocation(source, uName);
                        int dstLoc = glGetUniformLocation(prog, uName);
                        if (srcLoc < 0 || dstLoc < 0) {
                            throw new IllegalArgumentException("uniform location missing for " + uName);
                        }
                        UniformCopy uc = new UniformCopy(srcLoc, dstLoc, uType, opaque, dk);
                        copyList.add(uc);
                        if (dk != DynKind.NONE) dynList.add(uc);
                    } else {
                        String base = uName.endsWith("[0]") ? uName.substring(0, uName.length() - 3) : uName;
                        for (int k = 0; k < uSize; k++) {
                            String elemName = base + "[" + k + "]";
                            int srcLoc = glGetUniformLocation(source, elemName);
                            int dstLoc = glGetUniformLocation(prog, elemName);
                            if (srcLoc < 0 || dstLoc < 0) {
                                throw new IllegalArgumentException("uniform array location missing for " + elemName);
                            }
                            UniformCopy uc = new UniformCopy(srcLoc, dstLoc, uType, opaque, DynKind.NONE);
                            copyList.add(uc);
                        }
                    }
                }

                // Map uniform buffer blocks if any
                int blockCount = glGetProgrami(prog, GL_ACTIVE_UNIFORM_BLOCKS);
                for (int b = 0; b < blockCount; b++) {
                    String blockName = glGetActiveUniformBlockName(prog, b);
                    int srcBlock = glGetUniformBlockIndex(source, blockName);
                    if (srcBlock == GL_INVALID_INDEX) {
                        throw new IllegalArgumentException("missing source UBO block " + blockName);
                    }
                    uboList.add(new UboBinding(srcBlock, b));
                }
            }
        } catch (RuntimeException ex) {
            glDeleteProgram(prog);
            throw ex;
        } finally {
            glDeleteShader(vertex);
        }

        this.id = prog;
        this.floatUv1 = localFloatUv1;
        this.floatUv2 = localFloatUv2;
        this.hasMcEntity = localHasMcEntity;
        this.mcEntityInt = localMcEntityInt;
        this.hasMidBlock = localHasMidBlock;
        this.midBlockInt = localMidBlockInt;
        this.hasVertLight = localHasVertLight;
        this.uniforms = copyList.toArray(new UniformCopy[0]);
        this.dynamicUniforms = dynList.toArray(new UniformCopy[0]);
        this.uboBindings = uboList.toArray(new UboBinding[0]);
    }

    private static int[] fetchTwoStages(int program, Variant.Stages provider, int attached) {
        int[] shaders = new int[2];
        if (attached == 2) {
            glGetAttachedShaders(program, (int[]) null, shaders);
            return shaders;
        }
        if (attached == 0 && provider != null) {
            int scratch = glCreateProgram();
            if (scratch == 0) throw new IllegalStateException("scratch program unavailable");
            try {
                provider.attach(program, scratch);
                if (glGetProgrami(scratch, GL_ATTACHED_SHADERS) != 2) {
                    throw new IllegalArgumentException("unsupported ShaderInstance stage count");
                }
                glGetAttachedShaders(scratch, (int[]) null, shaders);
                return shaders;
            } finally {
                glDeleteProgram(scratch);
            }
        }
        throw new IllegalArgumentException("unsupported attached stage count=" + attached);
    }

    private static Map<String, Integer> readFragOutputs(int program) {
        Map<String, Integer> out = new HashMap<>();
        int count = glGetProgramInterfacei(program, GL_PROGRAM_OUTPUT, GL_ACTIVE_RESOURCES);
        int[] prop = { GL_LOCATION };
        int[] val = new int[1];
        for (int i = 0; i < count; i++) {
            String name = glGetProgramResourceName(program, GL_PROGRAM_OUTPUT, i);
            if (name == null || name.isEmpty() || name.startsWith("gl_")) continue;
            int bracket = name.indexOf('[');
            String base = bracket > 0 ? name.substring(0, bracket) : name;
            glGetProgramResourceiv(program, GL_PROGRAM_OUTPUT, i, prop, null, val);
            int loc = val[0];
            if (loc >= 0) {
                out.putIfAbsent(base, loc);
            }
        }
        return out;
    }

    private static void validateUniformTypeSupported(String name, int type) {
        if (isOpaqueSamplerOrImage(type)) return;
        switch (type) {
            case GL_FLOAT, GL_FLOAT_VEC2, GL_FLOAT_VEC3, GL_FLOAT_VEC4,
                 GL_INT, GL_INT_VEC2, GL_INT_VEC3, GL_INT_VEC4,
                 GL_UNSIGNED_INT, GL_UNSIGNED_INT_VEC2, GL_UNSIGNED_INT_VEC3, GL_UNSIGNED_INT_VEC4,
                 GL_BOOL, GL_BOOL_VEC2, GL_BOOL_VEC3, GL_BOOL_VEC4,
                 GL_FLOAT_MAT2, GL_FLOAT_MAT3, GL_FLOAT_MAT4,
                 GL_FLOAT_MAT2x3, GL_FLOAT_MAT2x4, GL_FLOAT_MAT3x2, GL_FLOAT_MAT3x4, GL_FLOAT_MAT4x2, GL_FLOAT_MAT4x3 -> {
            }
            default -> throw new IllegalArgumentException("unsupported uniform type=" + type + " name=" + name);
        }
    }

    private void uploadDynamicUniform(UniformCopy u, DynamicUniformProvider dyn, boolean fogDirty) {
        switch (u.dynKind) {
            case TEXTURE_MAT -> dyn.uploadTextureMat(u.dst, fTmp);
            case COLOR_MODULATOR -> dyn.uploadColorModulator(u.dst);
            case GLINT_ALPHA -> dyn.uploadGlintAlpha(u.dst);
            case FOG_START -> { if (fogDirty) dyn.uploadFogStart(u.dst); }
            case FOG_END -> { if (fogDirty) dyn.uploadFogEnd(u.dst); }
            case FOG_COLOR -> { if (fogDirty) dyn.uploadFogColor(u.dst); }
            case FOG_COLOR3 -> { if (fogDirty) dyn.uploadFogColor3(u.dst); }
            case FOG_SHAPE -> { if (fogDirty) dyn.uploadFogShape(u.dst); }
            case GTEXTURE_SIZE -> dyn.uploadGtextureSize(u.dst, iTmp);
            case ATLAS_SIZE -> dyn.uploadAtlasSize(u.dst, iTmp);
            case BLEND_FUNC -> dyn.uploadBlendFunc(u.dst, iTmp);
            case RENDER_STAGE -> dyn.uploadRenderStage(u.dst);
            case ENTITY_ID -> dyn.uploadEntityId(u.dst);
            case BLOCK_ENTITY_ID -> dyn.uploadBlockEntityId(u.dst);
            case ITEM_ID -> dyn.uploadItemId(u.dst);
            default -> {
            }
        }
    }

    /**
     * Binds this variant program and synchronizes uniforms.
     * Within the same non-zero {@code flushEpoch}, skips all ~50 frame/flush-invariant uniforms
     * (gbufferModelView, shadowModelView, cameraPosition, CustomUniforms, etc.) and updates only
     * dynamic per-draw uniforms directly from RenderSystem/IrisBridge with zero glGetUniformfv calls.
     *
     * @return true when the fast flush-coalesced path was used.
     */
    boolean bindAndSyncUniforms(long flushEpoch, DynamicUniformProvider dyn) {
        glUseProgram(id);
        boolean fogDirty = dyn != null && dyn.fogChanged();
        if (flushEpoch != 0L && lastSyncEpoch == flushEpoch && dyn != null) {
            for (int i = 0; i < dynamicUniforms.length; i++) {
                uploadDynamicUniform(dynamicUniforms[i], dyn, fogDirty);
            }
            return true;
        }
        for (int i = 0; i < uboBindings.length; i++) {
            UboBinding ub = uboBindings[i];
            int bindingPoint = glGetActiveUniformBlocki(source, ub.srcIndex, GL_UNIFORM_BLOCK_BINDING);
            glUniformBlockBinding(id, ub.dstIndex, bindingPoint);
        }
        for (int i = 0; i < uniforms.length; i++) {
            UniformCopy u = uniforms[i];
            if (u.opaque) {
                if (!u.opaqueInitialized) {
                    glUniform1i(u.dst, glGetUniformi(source, u.src));
                    u.opaqueInitialized = true;
                }
                continue;
            }
            // Non-fog dynamic uniforms are uploaded directly from RenderSystem/IrisBridge so even
            // a first-sync variant switch (e.g. rigid -> rigged) under a resident ExtendedShader
            // receives Draw #2's exact dynamic state without touching source. Fog uniforms copy
            // from source on Draw #1 so FogMode.OFF shaders retain exact 0 values.
            if (dyn != null && u.dynKind != DynKind.NONE && (!isFogKind(u.dynKind) || fogDirty)) {
                uploadDynamicUniform(u, dyn, fogDirty);
                continue;
            }
            if (u.src < 0) {
                continue;
            }
            copySingleUniform(u);
        }
        if (flushEpoch != 0L) {
            lastSyncEpoch = flushEpoch;
        }
        return false;
    }

    private void copySingleUniform(UniformCopy u) {
        int loc = u.dst;
        switch (u.type) {
            case GL_FLOAT -> glUniform1f(loc, glGetUniformf(source, u.src));
            case GL_FLOAT_VEC2 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniform2f(loc, fTmp[0], fTmp[1]);
            }
            case GL_FLOAT_VEC3 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniform3f(loc, fTmp[0], fTmp[1], fTmp[2]);
            }
            case GL_FLOAT_VEC4 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniform4f(loc, fTmp[0], fTmp[1], fTmp[2], fTmp[3]);
            }
            case GL_INT, GL_BOOL -> glUniform1i(loc, glGetUniformi(source, u.src));
            case GL_INT_VEC2, GL_BOOL_VEC2 -> {
                glGetUniformiv(source, u.src, iTmp);
                glUniform2i(loc, iTmp[0], iTmp[1]);
            }
            case GL_INT_VEC3, GL_BOOL_VEC3 -> {
                glGetUniformiv(source, u.src, iTmp);
                glUniform3i(loc, iTmp[0], iTmp[1], iTmp[2]);
            }
            case GL_INT_VEC4, GL_BOOL_VEC4 -> {
                glGetUniformiv(source, u.src, iTmp);
                glUniform4i(loc, iTmp[0], iTmp[1], iTmp[2], iTmp[3]);
            }
            case GL_UNSIGNED_INT -> glUniform1ui(loc, glGetUniformui(source, u.src));
            case GL_UNSIGNED_INT_VEC2 -> {
                glGetUniformuiv(source, u.src, iTmp);
                glUniform2ui(loc, iTmp[0], iTmp[1]);
            }
            case GL_UNSIGNED_INT_VEC3 -> {
                glGetUniformuiv(source, u.src, iTmp);
                glUniform3ui(loc, iTmp[0], iTmp[1], iTmp[2]);
            }
            case GL_UNSIGNED_INT_VEC4 -> {
                glGetUniformuiv(source, u.src, iTmp);
                glUniform4ui(loc, iTmp[0], iTmp[1], iTmp[2], iTmp[3]);
            }
            case GL_FLOAT_MAT2 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix2fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT3 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix3fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT4 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix4fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT2x3 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix2x3fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT2x4 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix2x4fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT3x2 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix3x2fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT3x4 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix3x4fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT4x2 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix4x2fv(loc, false, fTmp);
            }
            case GL_FLOAT_MAT4x3 -> {
                glGetUniformfv(source, u.src, fTmp);
                glUniformMatrix4x3fv(loc, false, fTmp);
            }
        }
    }

    int vaoMask() {
        return (floatUv1 ? 1 : 0) | (floatUv2 ? 2 : 0) | (hasVertLight ? 4 : 0);
    }

    void close() {
        glDeleteProgram(id);
    }
}
