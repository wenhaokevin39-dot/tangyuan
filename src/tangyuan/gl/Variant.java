package tangyuan.gl;

import java.nio.*;
import java.util.*;
import java.util.regex.*;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL43C.*;

/** Derive a private vertex stage from the actually linked NEW_ENTITY program.
 * Never relink or write uniforms to Minecraft's program. */
final class Variant {
    private static final String[] ATTR = {"Position", "Color", "UV0", "UV1", "UV2", "Normal", "tyPose"};
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)\\s*\\{");
    private static final Pattern VERSION = Pattern.compile("(?m)^\\s*#version\\s+(\\d+)[^\\r\\n]*");

    enum Kind {
        MODEL_VIEW_MAT, PROJ_MAT, IVIEW_ROT_MAT, TEXTURE_MAT,
        COLOR_MODULATOR, FOG_START, FOG_END, FOG_COLOR, FOG_SHAPE,
        LIGHT0, LIGHT1, GLINT_ALPHA, SAMPLER, CUSTOM
    }

    interface UniformSource {
        boolean upload(Kind kind, int dstLoc, float[] mat4Tmp, float[] mat3Tmp);
        default float[] colorModulator() { return null; }
    }

    private static final class Binding {
        final int src, dst, type;
        final Kind kind;
        final int samplerIndex;
        boolean initialized;
        int cachedUnit = -1;
        Binding(int src, int dst, int type, Kind kind, int samplerIndex) {
            this.src = src; this.dst = dst; this.type = type; this.kind = kind; this.samplerIndex = samplerIndex;
        }
    }

    private static int parseSamplerIndex(String name) {
        if (name.length() < 8 || !name.startsWith("Sampler")) return -1;
        int val = 0;
        for (int i = 7; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < '0' || ch > '9') return -1;
            val = val * 10 + (ch - '0');
            if (val >= 12) return -1;
        }
        return val;
    }

    private static Kind classifyUniform(String name, int type) {
        if (type == GL_SAMPLER_2D) {
            return parseSamplerIndex(name) >= 0 ? Kind.SAMPLER : Kind.CUSTOM;
        }
        return switch (name) {
            case "ModelViewMat" -> type == GL_FLOAT_MAT4 ? Kind.MODEL_VIEW_MAT : Kind.CUSTOM;
            case "ProjMat" -> type == GL_FLOAT_MAT4 ? Kind.PROJ_MAT : Kind.CUSTOM;
            case "IViewRotMat" -> type == GL_FLOAT_MAT3 ? Kind.IVIEW_ROT_MAT : Kind.CUSTOM;
            case "TextureMat" -> type == GL_FLOAT_MAT4 ? Kind.TEXTURE_MAT : Kind.CUSTOM;
            case "ColorModulator" -> type == GL_FLOAT_VEC4 ? Kind.COLOR_MODULATOR : Kind.CUSTOM;
            case "FogStart" -> type == GL_FLOAT ? Kind.FOG_START : Kind.CUSTOM;
            case "FogEnd" -> type == GL_FLOAT ? Kind.FOG_END : Kind.CUSTOM;
            case "FogColor" -> type == GL_FLOAT_VEC4 ? Kind.FOG_COLOR : Kind.CUSTOM;
            case "FogShape" -> type == GL_INT ? Kind.FOG_SHAPE : Kind.CUSTOM;
            case "Light0_Direction" -> type == GL_FLOAT_VEC3 ? Kind.LIGHT0 : Kind.CUSTOM;
            case "Light1_Direction" -> type == GL_FLOAT_VEC3 ? Kind.LIGHT1 : Kind.CUSTOM;
            case "GlintAlpha" -> type == GL_FLOAT ? Kind.GLINT_ALPHA : Kind.CUSTOM;
            default -> Kind.CUSTOM;
        };
    }

    private final List<Binding> bindings = new ArrayList<>();
    private Binding[] samplers;
    boolean hasCustomUniforms;
    boolean usesLights;
    boolean samplersInitialized;
    private long lastEpoch;
    private float lastCr = Float.NaN, lastCg, lastCb, lastCa;
    boolean fastBindable() { return !hasCustomUniforms && samplersInitialized; }
    int samplerCount() { return samplers.length; }
    int samplerIndex(int i) { return samplers[i].samplerIndex; }
    int samplerUnit(int i) { return samplers[i].cachedUnit; }
    private final float[] temp = new float[16];
    private final float[] mat3 = new float[9];
    final int source, id;
    final boolean borrowed;
    final boolean transformNormal;
    final boolean rigged;
    boolean floatUv1;

    @FunctionalInterface
    interface Stages {
        void attach(int original, int scratch);
    }

    private static int[] stages(int program, Stages provider, int attached) {
        int[] shaders = new int[2];
        if (attached == 2) glGetAttachedShaders(program, (int[]) null, shaders);
        else if (attached == 0 && provider != null) {
            // Binary cache hits have no attached stages. Only attach to our own
            // unlinked handle, then discard it. Minecraft owns both shader IDs.
            int scratch = glCreateProgram();
            if (scratch == 0) throw new IllegalStateException("scratch program unavailable");
            try {
                provider.attach(program, scratch);
                if (glGetProgrami(scratch, GL_ATTACHED_SHADERS) != 2)
                    throw new IllegalArgumentException("missing ShaderInstance stages");
                glGetAttachedShaders(scratch, (int[]) null, shaders);
            } finally { glDeleteProgram(scratch); }
        } else throw new IllegalArgumentException("unsupported attached count " + attached);
        return shaders;
    }

    Variant(int program, Stages provider) {
        this(program, provider, false, false);
    }

    Variant(int program, Stages provider, boolean transformNormal) {
        this(program, provider, transformNormal, false);
    }

    private static boolean containsWord(String src, String word) {
        return Pattern.compile("\\b" + word + "\\b").matcher(src).find();
    }

    Variant(int program, Stages provider, boolean transformNormal, boolean rigged) {
        source = program;
        this.transformNormal = transformNormal;
        this.rigged = rigged;
        int attached = glGetProgrami(program, GL_ATTACHED_SHADERS);
        borrowed = attached == 0;
        int[] shaders = stages(program, provider, attached);
        int vs = 0, fs = 0;
        for (int shader : shaders) {
            if (!glIsShader(shader) || glGetShaderi(shader, GL_COMPILE_STATUS) == 0)
                throw new IllegalArgumentException("invalid shader object");
            int type = glGetShaderi(shader, GL_SHADER_TYPE);
            if (type == GL_VERTEX_SHADER) vs = shader;
            if (type == GL_FRAGMENT_SHADER) fs = shader;
        }
        if (vs == 0 || fs == 0 || glGetFragDataLocation(program, "fragColor") != 0)
            throw new IllegalArgumentException("unsupported output");
        String v = glGetShaderSource(vs);
        Matcher match = MAIN.matcher(v);
        if (!match.find() || !v.matches("(?s).*\\bin\\s+vec3\\s+Position\\s*;.*") ||
                v.contains("gl_VertexID") || v.contains("gl_InstanceID") || v.contains("tyPose"))
            throw new IllegalArgumentException("unsupported vertex input");
        if (rigged && (v.contains("tyBoneId") || v.contains("tyBoneBase") || v.contains("tyBones")))
            throw new IllegalArgumentException("unsupported vertex input (bone identifier conflict)");
        if (!rigged && (containsWord(v, "tyVertColor") || containsWord(v, "tyColor")
                || containsWord(v, "tyUv0") || containsWord(v, "tyUvOff") || containsWord(v, "tyP")
                || containsWord(v, "tyVertLight") || containsWord(v, "tyUv2")))
            throw new IllegalArgumentException("unsupported vertex input (rigid identifier conflict)");
        boolean hasNormal = v.matches("(?s).*\\bin\\s+vec3\\s+Normal\\s*;.*");
        boolean hasColor = v.matches("(?s).*\\bin\\s+vec4\\s+Color\\s*;.*");
        boolean hasUv0 = v.matches("(?s).*\\bin\\s+vec2\\s+UV0\\s*;.*");
        boolean hasUv2 = v.matches("(?s).*\\bin\\s+ivec2\\s+UV2\\s*;.*");
        floatUv1 = v.matches("(?s).*\\bin\\s+vec2\\s+UV1\\s*;.*");

        String prefix = v.substring(0, match.start());
        String body = v.substring(match.end()).replaceAll("\\bPosition\\b", "tyWorld");
        String decls;
        String inject;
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
            decls = "\nlayout(std430, binding = 7) readonly buffer TyBoneBuf { mat4 tyBones[]; };\n"
                    + "in mat4 tyPose;\n"
                    + "in int tyBoneId;\n"
                    + "in int tyBoneBase;\n";
            inject = "\nmat4 tyB = tyBones[tyBoneBase + tyBoneId];\n"
                    + "bool tyGlow = tyB[0][3] > 0.5;\n"
                    + "tyB[0][3] = 0.0;\n"
                    + "mat4 tySkin = tyPose * tyB;\n"
                    + "vec3 tyWorld = (tySkin * vec4(Position, 1.0)).xyz;\n";
            if (transformNormal && hasNormal) {
                inject += "mat3 tyM3 = mat3(tySkin);\n"
                        + "float tyDet = determinant(tyM3);\n"
                        + "vec3 tyNormRaw = abs(tyDet) > 1e-8 ? (transpose(inverse(tyM3)) * Normal) : Normal;\n"
                        + "float tyNormLen = length(tyNormRaw);\n"
                        + "vec3 tyNormal = tyNormLen > 1e-6 ? (tyNormRaw / tyNormLen) : Normal;\n";
                body = body.replaceAll("\\bNormal\\b", "tyNormal");
            }
            if (hasUv2) {
                inject += "ivec2 tyUv2 = tyGlow ? ivec2(240, 240) : UV2;\n";
                body = body.replaceAll("\\bUV2\\b", "tyUv2");
            }
        } else {
            decls = "\nin mat4 tyPose;\n"
                    + (hasColor ? "in vec4 tyVertColor;\n" : "")
                    + (hasUv2 ? "in int tyVertLight;\n" : "");
            inject = "\nvec2 tyUvOff = vec2(tyPose[0][3], tyPose[1][3]);\n"
                    + "mat4 tyP = tyPose;\n"
                    + "tyP[0][3] = 0.0;\n"
                    + "tyP[1][3] = 0.0;\n"
                    + "vec3 tyWorld = (tyP * vec4(Position, 1.0)).xyz;\n";
            if (transformNormal && hasNormal) {
                inject += "mat3 tyM3 = mat3(tyP);\n"
                        + "float tyDet = determinant(tyM3);\n"
                        + "vec3 tyNormRaw = abs(tyDet) > 1e-8 ? (transpose(inverse(tyM3)) * Normal) : Normal;\n"
                        + "float tyNormLen = length(tyNormRaw);\n"
                        + "vec3 tyNormal = tyNormLen > 1e-6 ? (tyNormRaw / tyNormLen) : Normal;\n";
                body = body.replaceAll("\\bNormal\\b", "tyNormal");
            }
            if (hasColor) {
                inject += "vec4 tyColor = Color * tyVertColor;\n";
                body = body.replaceAll("\\bColor\\b", "tyColor");
            }
            if (hasUv0) {
                inject += "vec2 tyUv0 = UV0 + tyUvOff;\n";
                body = body.replaceAll("\\bUV0\\b", "tyUv0");
            }
            if (hasUv2) {
                inject += "ivec2 tyUv2 = max(UV2, ivec2((tyVertLight & 15) << 4, ((tyVertLight >> 4) & 15) << 4));\n";
                body = body.replaceAll("\\bUV2\\b", "tyUv2");
            }
        }
        String variant = prefix + decls + match.group() + inject + body;
        int vertex = glCreateShader(GL_VERTEX_SHADER);
        id = glCreateProgram();
        try {
            glShaderSource(vertex, variant);
            glCompileShader(vertex);
            if (glGetShaderi(vertex, GL_COMPILE_STATUS) == 0)
                throw new IllegalStateException(glGetShaderInfoLog(vertex));
            glAttachShader(id, vertex);
            glAttachShader(id, fs);
            for (int i = 0; i < ATTR.length; i++) glBindAttribLocation(id, i, ATTR[i]);
            if (rigged) {
                glBindAttribLocation(id, 10, "tyBoneId");
                glBindAttribLocation(id, 11, "tyBoneBase");
            } else {
                if (hasColor) glBindAttribLocation(id, 10, "tyVertColor");
                if (hasUv2) glBindAttribLocation(id, 11, "tyVertLight");
            }
            glBindFragDataLocation(id, 0, "fragColor");
            glLinkProgram(id);
            if (glGetProgrami(id, GL_LINK_STATUS) == 0)
                throw new IllegalStateException(glGetProgramInfoLog(id));
            validate();
        } catch (RuntimeException ex) { glDeleteProgram(id); throw ex; }
        finally { glDeleteShader(vertex); }
    }

    private void validate() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer type = stack.mallocInt(1), size = stack.mallocInt(1);
            Map<String, Integer> original = new HashMap<>();
            for (int i = 0; i < glGetProgrami(source, GL_ACTIVE_UNIFORMS); i++) {
                String name = glGetActiveUniform(source, i, size, type);
                if (size.get(0) == 1) original.put(name, type.get(0));
            }
            int[] expected = {GL_FLOAT_VEC3, GL_FLOAT_VEC4, GL_FLOAT_VEC2, GL_INT_VEC2, GL_INT_VEC2, GL_FLOAT_VEC3, GL_FLOAT_MAT4};
            for (int i = 0; i < glGetProgrami(id, GL_ACTIVE_ATTRIBUTES); i++) {
                String name = glGetActiveAttrib(id, i, size, type);
                int slot = glGetAttribLocation(id, name);
                int actual = type.get(0);
                if (rigged && slot == 10 && "tyBoneId".equals(name) && actual == GL_INT) {
                    continue;
                }
                if (rigged && slot == 11 && "tyBoneBase".equals(name) && actual == GL_INT) {
                    continue;
                }
                if (!rigged && slot == 10 && "tyVertColor".equals(name) && actual == GL_FLOAT_VEC4) {
                    continue;
                }
                if (!rigged && slot == 11 && "tyVertLight".equals(name) && actual == GL_INT) {
                    continue;
                }
                boolean okType = (slot == 3)
                    ? (actual == GL_INT_VEC2 || actual == GL_FLOAT_VEC2)
                    : (slot >= 0 && slot < ATTR.length && actual == expected[slot]);
                if (slot < 0 || slot >= ATTR.length || !ATTR[slot].equals(name) || !okType)
                    throw new IllegalArgumentException("attribute " + name);
                if (slot == 3 && actual == GL_FLOAT_VEC2) floatUv1 = true;
            }
            if (glGetAttribLocation(id, "tyPose") != 6)
                throw new IllegalArgumentException("no matrix input");
            if (rigged) {
                if (glGetAttribLocation(id, "tyBoneId") != 10)
                    throw new IllegalArgumentException("missing tyBoneId at slot 10");
                if (glGetAttribLocation(id, "tyBoneBase") != 11)
                    throw new IllegalArgumentException("missing tyBoneBase at slot 11");
            }
            List<Binding> samplerList = new ArrayList<>(4);
            for (int i = 0; i < glGetProgrami(id, GL_ACTIVE_UNIFORMS); i++) {
                String name = glGetActiveUniform(id, i, size, type);
                int src = glGetUniformLocation(source, name), dst = glGetUniformLocation(id, name);
                if (size.get(0) != 1 || src < 0 || dst < 0 || original.getOrDefault(name, -1) != type.get(0))
                    throw new IllegalArgumentException("incompatible uniform " + name);
                switch (type.get(0)) {
                    case GL_FLOAT, GL_FLOAT_VEC2, GL_FLOAT_VEC3, GL_FLOAT_VEC4, GL_FLOAT_MAT3, GL_FLOAT_MAT4,
                         GL_INT, GL_BOOL, GL_SAMPLER_2D -> {
                        Kind k = classifyUniform(name, type.get(0));
                        int sIdx = (k == Kind.SAMPLER) ? parseSamplerIndex(name) : -1;
                        Binding b = new Binding(src, dst, type.get(0), k, sIdx);
                        bindings.add(b);
                        if (k == Kind.CUSTOM) hasCustomUniforms = true;
                        else if (k == Kind.LIGHT0 || k == Kind.LIGHT1) usesLights = true;
                        else if (k == Kind.SAMPLER) samplerList.add(b);
                    }
                    default -> throw new IllegalArgumentException("uniform " + name);
                }
            }
            samplers = samplerList.toArray(new Binding[0]);
            samplersInitialized = (samplers.length == 0);
        }
    }

    void bind() {
        bind(null, 0L);
    }

    void bind(UniformSource provider) {
        bind(provider, 0L);
    }

    void bind(UniformSource provider, long flushEpoch) {
        glUseProgram(id);
        if (flushEpoch != 0L && lastEpoch == flushEpoch && provider != null && fastBindable()) {
            for (int i = 0; i < bindings.size(); i++) {
                Binding b = bindings.get(i);
                if (b.kind == Kind.TEXTURE_MAT) {
                    provider.upload(Kind.TEXTURE_MAT, b.dst, temp, mat3);
                } else if (b.kind == Kind.COLOR_MODULATOR) {
                    float[] c = provider.colorModulator();
                    if (c != null) {
                        if (c[0] != lastCr || c[1] != lastCg || c[2] != lastCb || c[3] != lastCa) {
                            glUniform4f(b.dst, c[0], c[1], c[2], c[3]);
                            lastCr = c[0]; lastCg = c[1]; lastCb = c[2]; lastCa = c[3];
                        }
                    } else {
                        provider.upload(Kind.COLOR_MODULATOR, b.dst, temp, mat3);
                    }
                }
            }
            return;
        }
        for (int i = 0; i < bindings.size(); i++) {
            Binding b = bindings.get(i);
            if (provider != null) {
                if (b.kind == Kind.SAMPLER) {
                    if (!b.initialized) {
                        b.cachedUnit = glGetUniformi(source, b.src);
                        glUniform1i(b.dst, b.cachedUnit);
                        b.initialized = true;
                    }
                    continue;
                }
                if (b.kind == Kind.MODEL_VIEW_MAT) {
                    if (b.initialized) continue;
                    if (provider.upload(Kind.MODEL_VIEW_MAT, b.dst, temp, mat3)) {
                        b.initialized = true;
                        continue;
                    }
                } else if (b.kind == Kind.COLOR_MODULATOR) {
                    float[] c = provider.colorModulator();
                    if (c != null) {
                        glUniform4f(b.dst, c[0], c[1], c[2], c[3]);
                        lastCr = c[0]; lastCg = c[1]; lastCb = c[2]; lastCa = c[3];
                        continue;
                    }
                    if (provider.upload(b.kind, b.dst, temp, mat3)) {
                        continue;
                    }
                } else if (b.kind != Kind.CUSTOM && provider.upload(b.kind, b.dst, temp, mat3)) {
                    continue;
                }
            }
            int loc = b.dst;
            switch (b.type) {
                case GL_INT, GL_BOOL, GL_SAMPLER_2D -> glUniform1i(loc, glGetUniformi(source, b.src));
                default -> {
                    glGetUniformfv(source, b.src, temp);
                    switch (b.type) {
                        case GL_FLOAT -> glUniform1f(loc, temp[0]);
                        case GL_FLOAT_VEC2 -> glUniform2f(loc, temp[0], temp[1]);
                        case GL_FLOAT_VEC3 -> glUniform3f(loc, temp[0], temp[1], temp[2]);
                        case GL_FLOAT_VEC4 -> glUniform4f(loc, temp[0], temp[1], temp[2], temp[3]);
                        case GL_FLOAT_MAT3 -> {
                            System.arraycopy(temp, 0, mat3, 0, 9);
                            glUniformMatrix3fv(loc, false, mat3);
                        }
                        case GL_FLOAT_MAT4 -> glUniformMatrix4fv(loc, false, temp);
                    }
                }
            }
        }
        if (provider != null && !samplersInitialized) {
            samplersInitialized = true;
        }
        if (flushEpoch != 0L && provider != null && fastBindable()) {
            lastEpoch = flushEpoch;
        }
    }

    void close() { glDeleteProgram(id); }
}
