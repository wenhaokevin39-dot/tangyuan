package tangyuan.gl;

import com.mojang.blaze3d.systems.RenderSystem;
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
 * Private GL 4.3 hardware-instanced billboard particle shader variant derived from
 * Oculus / Iris's active {@code gbuffers_textured} / {@code gbuffers_textured_lit} /
 * {@code PARTICLES_TRANSLUCENT} {@code ExtendedShader} program.
 *
 * Expands 48-byte per-particle instances (aCenterSize, aUvRect, color, uv2, roll) into
 * camera-facing quads via {@code gl_VertexID} (0..3 GL_TRIANGLE_STRIP) directly inside
 * the shaderpack's own vertex shader while preserving 100% of MRT fragment outputs,
 * ProgramSamplers, CustomUniforms, and TAA jitter.
 */
final class IrisParticleVariant {
    static final int SLOT_POS = 0;          // unused disabled attribute (computed into tyPos)
    static final int SLOT_COLOR = 1;        // instanced iris_Color / Color (ubyte4 norm, off 32)
    static final int SLOT_UV0 = 2;          // unused disabled attribute (computed into tyUv0)
    static final int SLOT_UV1 = 3;          // disabled constant (0, 10)
    static final int SLOT_UV2 = 4;          // instanced iris_UV2 / UV2 (ushort2, off 36)
    static final int SLOT_NORMAL = 5;       // disabled constant unit normal (0, 1, 0)
    static final int SLOT_TANGENT = 6;      // disabled constant (1, 0, 0, 1)
    static final int SLOT_MID_TEX = 7;      // unused disabled attribute (computed into tyMidTex if declared)
    static final int SLOT_MID_BLOCK = 8;    // disabled constant (0, 0, 0)
    static final int SLOT_IRIS_ENTITY = 9;  // disabled constant (0, 0, 0)
    static final int SLOT_CENTER_SIZE = 10; // instanced vec4 tyCenterSize (off 0)
    static final int SLOT_UV_RECT = 11;     // instanced vec4 tyUvRect (off 16)
    static final int SLOT_ROLL = 12;        // instanced float tyRoll (off 40)
    static final int SLOT_MC_ENTITY = 15;   // disabled constant (0, 0, 0, 0)

    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)\\s*\\{");
    private static final String SENTINEL_POS = "__TY_PART_POS_7412__";
    private static final String SENTINEL_UV0 = "__TY_PART_UV0_7412__";
    private static final String SENTINEL_MID = "__TY_PART_MID_7412__";

    static final class PatchResult {
        final String source;
        final boolean irisPrefix;
        final boolean hasUv0;
        final boolean hasMidTex;
        final boolean midTexVec4;
        final boolean floatUv2;

        PatchResult(String source, boolean irisPrefix, boolean hasUv0, boolean hasMidTex,
                    boolean midTexVec4, boolean floatUv2) {
            this.source = source;
            this.irisPrefix = irisPrefix;
            this.hasUv0 = hasUv0;
            this.hasMidTex = hasMidTex;
            this.midTexVec4 = midTexVec4;
            this.floatUv2 = floatUv2;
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

    static PatchResult patchVertexSource(String src) {
        if (src == null || src.isEmpty()) {
            throw new IllegalArgumentException("empty particle vertex shader source");
        }
        if (containsWord(src, "gl_VertexID") || containsWord(src, "gl_InstanceID")
                || containsWord(src, "tyCenterSize") || containsWord(src, "tyUvRect")
                || containsWord(src, "tyRoll") || containsWord(src, "tyPos")
                || containsWord(src, "tyUv0") || containsWord(src, "uTyCamRight")) {
            throw new IllegalArgumentException("unsupported particle vertex shader identifier");
        }
        if (!MAIN.matcher(src).find()) {
            throw new IllegalArgumentException("missing main() in particle vertex shader");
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
            throw new IllegalArgumentException("missing iris_Position / Position in particle shader");
        }

        String posName = irisPrefix ? "iris_Position" : "Position";
        String uv0Name = irisPrefix ? "iris_UV0" : "UV0";
        String uv2Name = irisPrefix ? "iris_UV2" : "UV2";

        Matcher uv0M = declPattern("vec2", uv0Name).matcher(src);
        boolean hasUv0 = uv0M.find();
        String uv0Decl = hasUv0 ? uv0M.group(0) : null;
        if (!hasUv0 && containsWord(src, uv0Name)) {
            throw new IllegalArgumentException("unsupported " + uv0Name + " declaration");
        }

        Matcher midM = declPattern("vec4|vec2", "mc_midTexCoord").matcher(src);
        boolean hasMidTex = midM.find();
        String midDecl = hasMidTex ? midM.group(0) : null;
        boolean midTexVec4 = hasMidTex && "vec4".equals(midM.group(1));

        Matcher uv2M = declPattern("ivec2|vec2", uv2Name).matcher(src);
        boolean floatUv2 = uv2M.find() && "vec2".equals(uv2M.group(1));

        String patched = src.replace(posDecl, SENTINEL_POS);
        if (hasUv0) {
            patched = patched.replace(uv0Decl, SENTINEL_UV0);
        }
        if (hasMidTex) {
            patched = patched.replace(midDecl, SENTINEL_MID);
        }

        patched = patched.replaceAll("\\b" + posName + "\\b", "tyPos");
        if (hasUv0) {
            patched = patched.replaceAll("\\b" + uv0Name + "\\b", "tyUv0");
        }
        if (hasMidTex) {
            patched = patched.replaceAll("\\bmc_midTexCoord\\b", "tyMidTex");
        }

        patched = patched.replace(SENTINEL_POS, posDecl + "\nvec3 tyPos;");
        if (hasUv0) {
            patched = patched.replace(SENTINEL_UV0, uv0Decl + "\nvec2 tyUv0;");
        }
        if (hasMidTex) {
            patched = patched.replace(SENTINEL_MID, midDecl + "\n" + (midTexVec4 ? "vec4" : "vec2") + " tyMidTex;");
        }

        Matcher mainM = MAIN.matcher(patched);
        if (!mainM.find()) {
            throw new IllegalStateException("main() vanished during particle shader patch");
        }
        String prefix = patched.substring(0, mainM.start());
        String mainHeader = mainM.group();
        String body = patched.substring(mainM.end());

        String decls = "\nin vec4 tyCenterSize;\n"
                + "in vec4 tyUvRect;\n"
                + "in float tyRoll;\n"
                + "uniform vec3 uTyCamRight;\n"
                + "uniform vec3 uTyCamUp;\n";

        StringBuilder inject = new StringBuilder(512);
        inject.append("\nvec2 tyC;\n");
        if (hasUv0) inject.append("vec2 tyCornerUv;\n");
        inject.append("if (gl_VertexID == 0) { tyC = vec2(-1.0, -1.0);");
        if (hasUv0) inject.append(" tyCornerUv = vec2(tyUvRect.z, tyUvRect.w);");
        inject.append(" } else if (gl_VertexID == 1) { tyC = vec2(-1.0, 1.0);");
        if (hasUv0) inject.append(" tyCornerUv = vec2(tyUvRect.z, tyUvRect.y);");
        inject.append(" } else if (gl_VertexID == 2) { tyC = vec2(1.0, -1.0);");
        if (hasUv0) inject.append(" tyCornerUv = vec2(tyUvRect.x, tyUvRect.w);");
        inject.append(" } else { tyC = vec2(1.0, 1.0);");
        if (hasUv0) inject.append(" tyCornerUv = vec2(tyUvRect.x, tyUvRect.y);");
        inject.append(" }\n");
        inject.append("if (tyRoll != 0.0) {\n")
                .append("    float tyCs = cos(tyRoll);\n")
                .append("    float tySn = sin(tyRoll);\n")
                .append("    tyC = vec2(tyC.x * tyCs - tyC.y * tySn, tyC.x * tySn + tyC.y * tyCs);\n")
                .append("}\n");
        inject.append("tyPos = tyCenterSize.xyz + (uTyCamRight * tyC.x + uTyCamUp * tyC.y) * tyCenterSize.w;\n");
        if (hasUv0) {
            inject.append("tyUv0 = tyCornerUv;\n");
        }
        if (hasMidTex) {
            if (midTexVec4) {
                inject.append("tyMidTex = vec4(0.5 * (tyUvRect.x + tyUvRect.z), 0.5 * (tyUvRect.y + tyUvRect.w), 0.0, 1.0);\n");
            } else {
                inject.append("tyMidTex = vec2(0.5 * (tyUvRect.x + tyUvRect.z), 0.5 * (tyUvRect.y + tyUvRect.w));\n");
            }
        }

        return new PatchResult(prefix + decls + mainHeader + inject + body,
                irisPrefix, hasUv0, hasMidTex, midTexVec4, floatUv2);
    }

    private enum PartDynKind {
        NONE,
        MODEL_VIEW_MAT,
        PROJ_MAT,
        TEXTURE_MAT,
        COLOR_MODULATOR,
        FOG_START,
        FOG_END,
        FOG_COLOR,
        FOG_COLOR3,
        FOG_SHAPE,
        GTEXTURE_SIZE,
        ATLAS_SIZE,
        BLEND_FUNC,
        RENDER_STAGE
    }

    private static PartDynKind classifyParticleDynamic(String name, int type) {
        return switch (name) {
            case "iris_ModelViewMat", "ModelViewMat" -> type == GL_FLOAT_MAT4 ? PartDynKind.MODEL_VIEW_MAT : PartDynKind.NONE;
            case "iris_ProjMat", "ProjMat" -> type == GL_FLOAT_MAT4 ? PartDynKind.PROJ_MAT : PartDynKind.NONE;
            case "iris_TextureMat", "TextureMat" -> type == GL_FLOAT_MAT4 ? PartDynKind.TEXTURE_MAT : PartDynKind.NONE;
            case "iris_ColorModulator", "ColorModulator" -> type == GL_FLOAT_VEC4 ? PartDynKind.COLOR_MODULATOR : PartDynKind.NONE;
            case "iris_FogStart", "FogStart", "fogStart" -> type == GL_FLOAT ? PartDynKind.FOG_START : PartDynKind.NONE;
            case "iris_FogEnd", "FogEnd", "fogEnd" -> type == GL_FLOAT ? PartDynKind.FOG_END : PartDynKind.NONE;
            case "iris_FogColor", "FogColor" -> type == GL_FLOAT_VEC4 ? PartDynKind.FOG_COLOR : PartDynKind.NONE;
            case "fogColor" -> type == GL_FLOAT_VEC3 ? PartDynKind.FOG_COLOR3 : PartDynKind.NONE;
            case "iris_FogShape", "FogShape", "fogShape" -> type == GL_INT ? PartDynKind.FOG_SHAPE : PartDynKind.NONE;
            case "gtextureSize" -> type == GL_INT_VEC2 ? PartDynKind.GTEXTURE_SIZE : PartDynKind.NONE;
            case "atlasSize" -> type == GL_INT_VEC2 ? PartDynKind.ATLAS_SIZE : PartDynKind.NONE;
            case "blendFunc" -> type == GL_INT_VEC4 ? PartDynKind.BLEND_FUNC : PartDynKind.NONE;
            case "renderStage" -> type == GL_INT ? PartDynKind.RENDER_STAGE : PartDynKind.NONE;
            default -> PartDynKind.NONE;
        };
    }

    private static final class UniformCopy {
        final int src, dst, type;
        final boolean opaque;
        final PartDynKind dynKind;
        boolean opaqueInitialized;

        UniformCopy(int src, int dst, int type, boolean opaque, PartDynKind dynKind) {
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
    final boolean floatUv2;
    final boolean hasNormal;
    final boolean hasTangent;
    final boolean hasUv1;
    final boolean floatUv1;
    final boolean hasIrisEntity;
    final boolean hasMcEntity;
    final boolean mcEntityInt;
    final boolean hasMidBlock;
    final boolean midBlockInt;

    private final int locCamRight;
    private final int locCamUp;
    private final UniformCopy[] uniforms;
    private final UniformCopy[] dynamicUniforms;
    private final UboBinding[] uboBindings;
    private long lastSyncFrameId = Long.MIN_VALUE;
    private final float[] fTmp = new float[16];
    private final int[] iTmp = new int[4];

    IrisParticleVariant(Object sourceOwner, int program, Variant.Stages provider) {
        this.sourceOwner = sourceOwner;
        this.source = program;

        int attached = glGetProgrami(program, GL_ATTACHED_SHADERS);
        int[] shaders = fetchTwoStages(program, provider, attached);
        int vs = 0, fs = 0;
        for (int shader : shaders) {
            if (!glIsShader(shader) || glGetShaderi(shader, GL_COMPILE_STATUS) == 0) {
                throw new IllegalArgumentException("invalid particle shader object");
            }
            int type = glGetShaderi(shader, GL_SHADER_TYPE);
            if (type == GL_VERTEX_SHADER) vs = shader;
            else if (type == GL_FRAGMENT_SHADER) fs = shader;
            else throw new IllegalArgumentException("unsupported extra particle shader stage type=" + type);
        }
        if (vs == 0 || fs == 0) {
            throw new IllegalArgumentException("missing vertex or fragment stage in particle shader");
        }

        String origVsSrc = glGetShaderSource(vs);
        PatchResult patch = patchVertexSource(origVsSrc);
        Map<String, Integer> fragOutputs = readFragOutputs(program);

        int vertex = glCreateShader(GL_VERTEX_SHADER);
        int prog = glCreateProgram();
        if (vertex == 0 || prog == 0) {
            if (vertex != 0) glDeleteShader(vertex);
            if (prog != 0) glDeleteProgram(prog);
            throw new IllegalStateException("failed to allocate IrisParticleVariant GL objects");
        }

        boolean localFloatUv2 = patch.floatUv2;
        boolean localHasNormal = false;
        boolean localHasTangent = false;
        boolean localHasUv1 = false;
        boolean localFloatUv1 = false;
        boolean localHasIrisEntity = false;
        boolean localHasMcEntity = false;
        boolean localMcEntityInt = false;
        boolean localHasMidBlock = false;
        boolean localMidBlockInt = false;
        List<UniformCopy> copyList = new ArrayList<>(32);
        List<UboBinding> uboList = new ArrayList<>(2);
        try {
            glShaderSource(vertex, patch.source);
            glCompileShader(vertex);
            if (glGetShaderi(vertex, GL_COMPILE_STATUS) == 0) {
                throw new IllegalStateException("IrisParticleVariant VS compile failed: " + glGetShaderInfoLog(vertex));
            }
            glAttachShader(prog, vertex);
            glAttachShader(prog, fs);

            glBindAttribLocation(prog, SLOT_POS, patch.irisPrefix ? "iris_Position" : "Position");
            glBindAttribLocation(prog, SLOT_COLOR, patch.irisPrefix ? "iris_Color" : "Color");
            glBindAttribLocation(prog, SLOT_UV0, patch.irisPrefix ? "iris_UV0" : "UV0");
            glBindAttribLocation(prog, SLOT_UV1, patch.irisPrefix ? "iris_UV1" : "UV1");
            glBindAttribLocation(prog, SLOT_UV2, patch.irisPrefix ? "iris_UV2" : "UV2");
            glBindAttribLocation(prog, SLOT_NORMAL, patch.irisPrefix ? "iris_Normal" : "Normal");
            glBindAttribLocation(prog, SLOT_TANGENT, "at_tangent");
            glBindAttribLocation(prog, SLOT_MID_TEX, "mc_midTexCoord");
            glBindAttribLocation(prog, SLOT_MID_BLOCK, "at_midBlock");
            glBindAttribLocation(prog, SLOT_IRIS_ENTITY, "iris_Entity");
            glBindAttribLocation(prog, SLOT_CENTER_SIZE, "tyCenterSize");
            glBindAttribLocation(prog, SLOT_UV_RECT, "tyUvRect");
            glBindAttribLocation(prog, SLOT_ROLL, "tyRoll");
            glBindAttribLocation(prog, SLOT_MC_ENTITY, "mc_Entity");

            for (Map.Entry<String, Integer> e : fragOutputs.entrySet()) {
                glBindFragDataLocation(prog, e.getValue(), e.getKey());
            }

            glLinkProgram(prog);
            int linkOk = glGetProgrami(prog, GL_LINK_STATUS);
            glDetachShader(prog, vertex);
            glDetachShader(prog, fs);
            if (linkOk == 0) {
                throw new IllegalStateException("IrisParticleVariant link failed: " + glGetProgramInfoLog(prog));
            }

            for (Map.Entry<String, Integer> e : fragOutputs.entrySet()) {
                int actualLoc = glGetFragDataLocation(prog, e.getKey());
                if (actualLoc != e.getValue()) {
                    throw new IllegalStateException("Particle MRT mismatch for " + e.getKey()
                            + ": expected=" + e.getValue() + " actual=" + actualLoc);
                }
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer typeBuf = stack.mallocInt(1);
                IntBuffer sizeBuf = stack.mallocInt(1);
                int attrCount = glGetProgrami(prog, GL_ACTIVE_ATTRIBUTES);
                for (int i = 0; i < attrCount; i++) {
                    String name = glGetActiveAttrib(prog, i, sizeBuf, typeBuf);
                    if (name.startsWith("gl_")) continue;
                    int slot = glGetAttribLocation(prog, name);
                    int t = typeBuf.get(0);
                    if (slot == SLOT_CENTER_SIZE && name.equals("tyCenterSize") && t == GL_FLOAT_VEC4) continue;
                    if (slot == SLOT_UV_RECT && name.equals("tyUvRect") && t == GL_FLOAT_VEC4) continue;
                    if (slot == SLOT_ROLL && name.equals("tyRoll") && t == GL_FLOAT) continue;
                    if (slot == SLOT_COLOR && (name.equals("iris_Color") || name.equals("Color")) && t == GL_FLOAT_VEC4) continue;
                    if (slot == SLOT_UV2 && (name.equals("iris_UV2") || name.equals("UV2"))
                            && (t == GL_INT_VEC2 || t == GL_FLOAT_VEC2)) {
                        localFloatUv2 = (t == GL_FLOAT_VEC2);
                        continue;
                    }
                    if (slot == SLOT_NORMAL && (name.equals("iris_Normal") || name.equals("Normal")) && t == GL_FLOAT_VEC3) {
                        localHasNormal = true;
                        continue;
                    }
                    if (slot == SLOT_TANGENT && name.equals("at_tangent") && t == GL_FLOAT_VEC4) {
                        localHasTangent = true;
                        continue;
                    }
                    if (slot == SLOT_UV1 && (name.equals("iris_UV1") || name.equals("UV1"))
                            && (t == GL_INT_VEC2 || t == GL_FLOAT_VEC2)) {
                        localHasUv1 = true;
                        localFloatUv1 = (t == GL_FLOAT_VEC2);
                        continue;
                    }
                    if (slot == SLOT_IRIS_ENTITY && name.equals("iris_Entity") && t == GL_INT_VEC3) {
                        localHasIrisEntity = true;
                        continue;
                    }
                    if (slot == SLOT_MC_ENTITY && name.equals("mc_Entity")
                            && (t == GL_FLOAT_VEC4 || t == GL_INT_VEC4 || t == GL_FLOAT_VEC2 || t == GL_INT_VEC2)) {
                        localHasMcEntity = true;
                        localMcEntityInt = (t == GL_INT_VEC4 || t == GL_INT_VEC2);
                        continue;
                    }
                    if (slot == SLOT_MID_BLOCK && name.equals("at_midBlock")
                            && (t == GL_FLOAT_VEC3 || t == GL_INT_VEC3 || t == GL_FLOAT_VEC4 || t == GL_INT_VEC4)) {
                        localHasMidBlock = true;
                        localMidBlockInt = (t == GL_INT_VEC3 || t == GL_INT_VEC4);
                        continue;
                    }
                    throw new IllegalArgumentException("unsupported active particle attribute name=" + name + " slot=" + slot + " type=" + t);
                }

                if (glGetAttribLocation(prog, "tyCenterSize") != SLOT_CENTER_SIZE) {
                    throw new IllegalArgumentException("tyCenterSize missing at slot 10");
                }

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
                    if (uName.equals("uTyCamRight") || uName.equals("uTyCamUp")) continue;
                    int uSize = sizeBuf.get(0);
                    int uType = typeBuf.get(0);

                    idxBuf.put(0, i);
                    glGetActiveUniformsiv(prog, idxBuf, GL_UNIFORM_BLOCK_INDEX, blockBuf);
                    if (blockBuf.get(0) >= 0) continue;

                    Integer srcType = srcUniformTypes.get(uName);
                    if (srcType == null || srcType != uType) {
                        throw new IllegalArgumentException("particle uniform type mismatch for " + uName);
                    }
                    boolean opaque = isOpaqueSamplerOrImage(uType);
                    if (!opaque) validateUniformTypeSupported(uName, uType);
                    PartDynKind dynKind = (!opaque && uSize <= 1) ? classifyParticleDynamic(uName, uType) : PartDynKind.NONE;
                    if (uSize <= 1) {
                        int srcLoc = glGetUniformLocation(source, uName);
                        int dstLoc = glGetUniformLocation(prog, uName);
                        if (srcLoc < 0 || dstLoc < 0) {
                            throw new IllegalArgumentException("particle uniform location missing for " + uName);
                        }
                        copyList.add(new UniformCopy(srcLoc, dstLoc, uType, opaque, dynKind));
                    } else {
                        String base = uName.endsWith("[0]") ? uName.substring(0, uName.length() - 3) : uName;
                        for (int k = 0; k < uSize; k++) {
                            String elemName = base + "[" + k + "]";
                            int srcLoc = glGetUniformLocation(source, elemName);
                            int dstLoc = glGetUniformLocation(prog, elemName);
                            if (srcLoc < 0 || dstLoc < 0) {
                                throw new IllegalArgumentException("particle uniform array location missing for " + elemName);
                            }
                            copyList.add(new UniformCopy(srcLoc, dstLoc, uType, opaque, PartDynKind.NONE));
                        }
                    }
                }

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
        this.floatUv2 = localFloatUv2;
        this.hasNormal = localHasNormal;
        this.hasTangent = localHasTangent;
        this.hasUv1 = localHasUv1;
        this.floatUv1 = localFloatUv1;
        this.hasIrisEntity = localHasIrisEntity;
        this.hasMcEntity = localHasMcEntity;
        this.mcEntityInt = localMcEntityInt;
        this.hasMidBlock = localHasMidBlock;
        this.midBlockInt = localMidBlockInt;
        this.locCamRight = glGetUniformLocation(prog, "uTyCamRight");
        this.locCamUp = glGetUniformLocation(prog, "uTyCamUp");
        this.uniforms = copyList.toArray(new UniformCopy[0]);
        List<UniformCopy> dynList = new ArrayList<>(12);
        for (UniformCopy u : copyList) {
            if (u.dynKind != PartDynKind.NONE) dynList.add(u);
        }
        this.dynamicUniforms = dynList.toArray(new UniformCopy[0]);
        this.uboBindings = uboList.toArray(new UboBinding[0]);
    }

    private void uploadDynamic(UniformCopy u) {
        switch (u.dynKind) {
            case MODEL_VIEW_MAT -> {
                RenderSystem.getModelViewMatrix().get(fTmp);
                glUniformMatrix4fv(u.dst, false, fTmp);
            }
            case PROJ_MAT -> {
                RenderSystem.getProjectionMatrix().get(fTmp);
                glUniformMatrix4fv(u.dst, false, fTmp);
            }
            case TEXTURE_MAT -> {
                RenderSystem.getTextureMatrix().get(fTmp);
                glUniformMatrix4fv(u.dst, false, fTmp);
            }
            case COLOR_MODULATOR -> {
                float[] c = RenderSystem.getShaderColor();
                glUniform4f(u.dst, c[0], c[1], c[2], c[3]);
            }
            case FOG_START -> glUniform1f(u.dst, RenderSystem.getShaderFogStart());
            case FOG_END -> glUniform1f(u.dst, RenderSystem.getShaderFogEnd());
            case FOG_COLOR -> {
                float[] c = RenderSystem.getShaderFogColor();
                glUniform4f(u.dst, c[0], c[1], c[2], c[3]);
            }
            case FOG_COLOR3 -> {
                float[] c = RenderSystem.getShaderFogColor();
                glUniform3f(u.dst, c[0], c[1], c[2]);
            }
            case FOG_SHAPE -> {
                var shape = RenderSystem.getShaderFogShape();
                glUniform1i(u.dst, shape != null ? shape.m_202324_() : 0);
            }
            case GTEXTURE_SIZE -> {
                IrisBridge.readTextureSize(RenderSystem.getShaderTexture(0), iTmp);
                glUniform2i(u.dst, iTmp[0], iTmp[1]);
            }
            case ATLAS_SIZE -> {
                IrisBridge.readAtlasSize(RenderSystem.getShaderTexture(0), iTmp);
                glUniform2i(u.dst, iTmp[0], iTmp[1]);
            }
            case BLEND_FUNC -> {
                IrisBridge.readCurrentBlendFunc(iTmp);
                glUniform4i(u.dst, iTmp[0], iTmp[1], iTmp[2], iTmp[3]);
            }
            case RENDER_STAGE -> glUniform1i(u.dst, IrisBridge.currentRenderStage());
            default -> {
            }
        }
    }

    /**
     * Binds this particle variant and syncs uniforms. On Draw #2+ of the same frame,
     * skips all ~35 frame-constant glGetUniform* readbacks and uploads only dynamic
     * per-sheet uniforms directly from RenderSystem/IrisBridge.
     *
     * @return true when the fast per-frame uniform path was used.
     */
    boolean bindAndSync(long frameId, float camRightX, float camRightY, float camRightZ,
                        float camUpX, float camUpY, float camUpZ) {
        glUseProgram(id);
        if (locCamRight >= 0) glUniform3f(locCamRight, camRightX, camRightY, camRightZ);
        if (locCamUp >= 0) glUniform3f(locCamUp, camUpX, camUpY, camUpZ);
        if (frameId != 0L && lastSyncFrameId == frameId) {
            for (int i = 0; i < dynamicUniforms.length; i++) {
                uploadDynamic(dynamicUniforms[i]);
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
            copySingleUniform(u);
        }
        if (frameId != 0L) {
            lastSyncFrameId = frameId;
        }
        return false;
    }

    void setDisabledConstants() {
        if (hasNormal) glVertexAttrib3f(SLOT_NORMAL, 0.0f, 1.0f, 0.0f);
        if (hasTangent) glVertexAttrib4f(SLOT_TANGENT, 1.0f, 0.0f, 0.0f, 1.0f);
        if (hasUv1) {
            if (floatUv1) glVertexAttrib2f(SLOT_UV1, 0.0f, 10.0f);
            else glVertexAttribI2i(SLOT_UV1, 0, 10);
        }
        if (hasIrisEntity) glVertexAttribI3i(SLOT_IRIS_ENTITY, 0, 0, 0);
        if (hasMcEntity) {
            if (mcEntityInt) glVertexAttribI4i(SLOT_MC_ENTITY, 0, 0, 0, 0);
            else glVertexAttrib4f(SLOT_MC_ENTITY, 0.0f, 0.0f, 0.0f, 0.0f);
        }
        if (hasMidBlock) {
            if (midBlockInt) glVertexAttribI4i(SLOT_MID_BLOCK, 0, 0, 0, 0);
            else glVertexAttrib4f(SLOT_MID_BLOCK, 0.0f, 0.0f, 0.0f, 0.0f);
        }
    }

    void close() {
        if (id != 0) glDeleteProgram(id);
    }

    private void copySingleUniform(UniformCopy u) {
        int loc = u.dst;
        switch (u.type) {
            case GL_FLOAT -> glUniform1f(loc, glGetUniformf(source, u.src));
            case GL_FLOAT_VEC2 -> { glGetUniformfv(source, u.src, fTmp); glUniform2f(loc, fTmp[0], fTmp[1]); }
            case GL_FLOAT_VEC3 -> { glGetUniformfv(source, u.src, fTmp); glUniform3f(loc, fTmp[0], fTmp[1], fTmp[2]); }
            case GL_FLOAT_VEC4 -> { glGetUniformfv(source, u.src, fTmp); glUniform4f(loc, fTmp[0], fTmp[1], fTmp[2], fTmp[3]); }
            case GL_INT, GL_BOOL -> glUniform1i(loc, glGetUniformi(source, u.src));
            case GL_INT_VEC2, GL_BOOL_VEC2 -> { glGetUniformiv(source, u.src, iTmp); glUniform2i(loc, iTmp[0], iTmp[1]); }
            case GL_INT_VEC3, GL_BOOL_VEC3 -> { glGetUniformiv(source, u.src, iTmp); glUniform3i(loc, iTmp[0], iTmp[1], iTmp[2]); }
            case GL_INT_VEC4, GL_BOOL_VEC4 -> { glGetUniformiv(source, u.src, iTmp); glUniform4i(loc, iTmp[0], iTmp[1], iTmp[2], iTmp[3]); }
            case GL_UNSIGNED_INT -> glUniform1ui(loc, glGetUniformui(source, u.src));
            case GL_UNSIGNED_INT_VEC2 -> { glGetUniformuiv(source, u.src, iTmp); glUniform2ui(loc, iTmp[0], iTmp[1]); }
            case GL_UNSIGNED_INT_VEC3 -> { glGetUniformuiv(source, u.src, iTmp); glUniform3ui(loc, iTmp[0], iTmp[1], iTmp[2]); }
            case GL_UNSIGNED_INT_VEC4 -> { glGetUniformuiv(source, u.src, iTmp); glUniform4ui(loc, iTmp[0], iTmp[1], iTmp[2], iTmp[3]); }
            case GL_FLOAT_MAT2 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix2fv(loc, false, fTmp); }
            case GL_FLOAT_MAT3 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix3fv(loc, false, fTmp); }
            case GL_FLOAT_MAT4 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix4fv(loc, false, fTmp); }
            case GL_FLOAT_MAT2x3 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix2x3fv(loc, false, fTmp); }
            case GL_FLOAT_MAT2x4 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix2x4fv(loc, false, fTmp); }
            case GL_FLOAT_MAT3x2 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix3x2fv(loc, false, fTmp); }
            case GL_FLOAT_MAT3x4 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix3x4fv(loc, false, fTmp); }
            case GL_FLOAT_MAT4x2 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix4x2fv(loc, false, fTmp); }
            case GL_FLOAT_MAT4x3 -> { glGetUniformfv(source, u.src, fTmp); glUniformMatrix4x3fv(loc, false, fTmp); }
        }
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
                    throw new IllegalArgumentException("unsupported particle ShaderInstance stage count");
                }
                glGetAttachedShaders(scratch, (int[]) null, shaders);
                return shaders;
            } finally {
                glDeleteProgram(scratch);
            }
        }
        throw new IllegalArgumentException("unsupported attached particle stage count=" + attached);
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
            if (loc >= 0) out.putIfAbsent(base, loc);
        }
        return out;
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

    private static void validateUniformTypeSupported(String name, int type) {
        switch (type) {
            case GL_FLOAT, GL_FLOAT_VEC2, GL_FLOAT_VEC3, GL_FLOAT_VEC4,
                 GL_INT, GL_INT_VEC2, GL_INT_VEC3, GL_INT_VEC4,
                 GL_UNSIGNED_INT, GL_UNSIGNED_INT_VEC2, GL_UNSIGNED_INT_VEC3, GL_UNSIGNED_INT_VEC4,
                 GL_BOOL, GL_BOOL_VEC2, GL_BOOL_VEC3, GL_BOOL_VEC4,
                 GL_FLOAT_MAT2, GL_FLOAT_MAT3, GL_FLOAT_MAT4,
                 GL_FLOAT_MAT2x3, GL_FLOAT_MAT2x4, GL_FLOAT_MAT3x2, GL_FLOAT_MAT3x4, GL_FLOAT_MAT4x2, GL_FLOAT_MAT4x3 -> {
            }
            default -> throw new IllegalArgumentException("unsupported particle uniform type=" + type + " name=" + name);
        }
    }
}
