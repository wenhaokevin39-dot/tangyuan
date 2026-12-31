package tangyuan.gl;

import java.util.List;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import tangyuan.core.KineticGroupData;
import tangyuan.core.Mesh;
import tangyuan.core.RenderPass;

/**
 * Pure-Java verification for Tangyuan 0.18.0 Oculus/Iris GPU Instancing:
 * 1. Real post-Iris-transformed BSL v10.0 gbuffers_entities VSH (ftransform(), at_tangent, mc_midTexCoord, iris_Entity).
 * 2. Real post-Iris-transformed Complementary Unbound r5.6.1 gbuffers_entities VSH (helper functions before main()).
 * 3. Rigged bone skinning + glow fullbright tyUv2 patching on <430 GLSL version (SSBO extension injection).
 * 4. Oculus FallbackShader (vanilla Position/Normal attribute names) patching.
 * 5. Proper rejection of gl_VertexID (rendertype_lines) and malformed declarations.
 * 6. RenderPass.stampLastIrisIds per-instance entity/blockEntity/item ID propagation.
 */
public final class IrisShaderCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // 1. BSL v10.0 post-Iris-transformed gbuffers_entities VSH
        String bslEntitiesVs = """
                #version 330 compatibility
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in ivec2 iris_UV1;
                in ivec2 iris_UV2;
                in vec3 iris_Normal;
                in vec4 at_tangent;
                in vec4 mc_midTexCoord;
                in ivec3 iris_Entity;
                in vec4 mc_Entity;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat3 iris_NormalMat;
                uniform mat4 iris_TextureMat;
                uniform mat4 iris_LightmapTextureMatrix;
                uniform sampler2D iris_overlay;
                out vec2 texCoord;
                out vec3 normal;
                out vec3 tangent;
                out vec3 binormal;
                out vec4 entityColor;
                flat out ivec3 iris_entityInfo;
                vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(iris_Position, 1.0); }
                void main() {
                    vec4 overlayColor = texelFetch(iris_overlay, iris_UV1, 0);
                    entityColor = vec4(overlayColor.rgb, 1.0 - overlayColor.a);
                    iris_entityInfo = iris_Entity;
                    texCoord = (iris_TextureMat * vec4(iris_UV0, 0.0, 1.0)).xy;
                    normal = normalize(iris_NormalMat * iris_Normal);
                    tangent = normalize(iris_NormalMat * at_tangent.xyz);
                    binormal = normalize(iris_NormalMat * cross(at_tangent.xyz, iris_Normal.xyz) * at_tangent.w);
                    gl_Position = ftransform();
                }
                """;

        IrisVariant.PatchResult bslPatch = IrisVariant.patchVertexSource(bslEntitiesVs, true, false);
        check(bslPatch.irisPrefix, "BSL must detect iris_ prefix");
        check(bslPatch.hasNormal && bslPatch.hasTangent && bslPatch.hasUv2, "BSL attributes detected");
        check(!bslPatch.floatUv1 && !bslPatch.floatUv2, "BSL UV1/UV2 are integer");
        // Verify helper function ftransform() BEFORE main() was patched to use tyPos!
        check(bslPatch.source.contains("vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(tyPos, 1.0); }"),
                "ftransform() helper must use tyPos:\n" + bslPatch.source);
        // Verify original input declarations remain intact
        check(bslPatch.source.contains("in vec3 iris_Position;\nvec3 tyPos;"), "iris_Position decl + tyPos global");
        check(bslPatch.source.contains("in vec3 iris_Normal;\nvec3 tyNormal;"), "iris_Normal decl + tyNormal global");
        check(bslPatch.source.contains("in vec4 at_tangent;\nvec4 tyTangent;"), "at_tangent decl + tyTangent global");
        // Verify normal/tangent/binormal usage inside main() uses tyNormal & tyTangent
        check(bslPatch.source.contains("normal = normalize(iris_NormalMat * tyNormal);"), "main uses tyNormal");
        check(bslPatch.source.contains("tangent = normalize(iris_NormalMat * tyTangent.xyz);"), "main uses tyTangent");
        check(bslPatch.source.contains("cross(tyTangent.xyz, tyNormal.xyz) * tyTangent.w"), "binormal uses tyTangent & tyNormal");
        check(bslPatch.source.contains("tyDet < 0.0 ? -at_tangent.w : at_tangent.w"), "handedness mirror flip");

        // 2. Complementary Unbound r5.6.1 post-Iris-transformed gbuffers_entities VSH with helper GetLightMapCoordinates()
        String compEntitiesVs = """
                #version 330 core
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in ivec2 iris_UV1;
                in ivec2 iris_UV2;
                in vec3 iris_Normal;
                in vec4 at_tangent;
                in vec4 mc_midTexCoord;
                in ivec3 iris_Entity;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat3 iris_NormalMat;
                uniform mat4 iris_LightmapTextureMatrix;
                vec2 GetLightMapCoordinates() { return (iris_LightmapTextureMatrix * vec4(iris_UV2, 0.0, 1.0)).xy; }
                vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(iris_Position, 1.0); }
                void main() {
                    gl_Position = ftransform();
                    vec2 lmCoord = GetLightMapCoordinates();
                    vec3 normal = normalize(iris_NormalMat * iris_Normal);
                    vec3 binormal = normalize(iris_NormalMat * cross(at_tangent.xyz, iris_Normal.xyz) * at_tangent.w);
                }
                """;
        // Test RIGGED patching on Complementary (<430 GLSL -> must inject SSBO extensions + patch GetLightMapCoordinates to tyUv2!)
        IrisVariant.PatchResult compRigged = IrisVariant.patchVertexSource(compEntitiesVs, true, true);
        check(compRigged.source.contains("#extension GL_ARB_shader_storage_buffer_object : require"), "SSBO ext injected");
        check(compRigged.source.contains("#extension GL_ARB_shading_language_420pack : require"), "420pack ext injected");
        check(compRigged.source.contains("layout(std430, binding = 7) readonly buffer TyBoneBuf"), "TyBoneBuf declared");
        check(compRigged.source.contains("vec2 GetLightMapCoordinates() { return (iris_LightmapTextureMatrix * vec4(tyUv2, 0.0, 1.0)).xy; }"),
                "GetLightMapCoordinates() must use tyUv2 for rigged glow:\n" + compRigged.source);
        check(compRigged.source.contains("tyUv2 = tyGlow ? ivec2(240, 240) : iris_UV2;"), "rigged glow UV2 override");

        // 3. Oculus FallbackShader (vanilla Position/Normal/UV2)
        String fallbackVs = """
                #version 150
                in vec3 Position;
                in vec4 Color;
                in vec2 UV0;
                in vec2 UV1;
                in ivec2 UV2;
                in vec3 Normal;
                uniform mat4 ModelViewMat;
                uniform mat4 ProjMat;
                void main() {
                    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                }
                """;
        IrisVariant.PatchResult fbPatch = IrisVariant.patchVertexSource(fallbackVs, true, false);
        check(!fbPatch.irisPrefix, "FallbackShader must detect non-iris prefix");
        check(fbPatch.floatUv1 && !fbPatch.floatUv2, "FallbackShader float UV1 / int UV2");
        check(fbPatch.source.contains("vec4(tyPos, 1.0)"), "FallbackShader uses tyPos");

        // 4. Reject gl_VertexID (e.g. rendertype_lines)
        String linesVs = """
                #version 330 core
                in vec3 iris_Position;
                void main() {
                    if (gl_VertexID % 2 == 0) gl_Position = vec4(iris_Position, 1.0);
                }
                """;
        boolean rejected = false;
        try {
            IrisVariant.patchVertexSource(linesVs, false, false);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check(rejected, "gl_VertexID shader must be rejected cleanly");

        // 5. RenderPass.stampLastIrisIds per-instance ID propagation
        float[] tri = {
            0, 1, 0, 0, 0, 0, 0, 0,
            0, 1, 0, 1, 0, 1, 0, 0,
            0, 1, 0, 0, 1, 0, 0, 1
        };
        Mesh m = Mesh.build(tri);
        final short[] captured = new short[3];
        RenderPass.Backend<String, Object> capBackend = new RenderPass.Backend<>() {
            @Override public Object pack(List<RenderPass.Part> parts, int vertices) { return null; }
            @Override public void draw(String key, Object buffer, int vertices, RenderPass.Stats metrics) {}
            @Override public void release(Object buffer) {}
            @Override
            public boolean tryResident(String key, List<RenderPass.Part> visible, boolean tn, RenderPass.Stats stats) {
                RenderPass.Part p = visible.get(0);
                captured[0] = p.irisEntityId;
                captured[1] = p.irisBlockEntityId;
                captured[2] = p.irisItemId;
                return true;
            }
        };
        RenderPass.PartPool pool = new RenderPass.PartPool();
        RenderPass<String, Object> pass = new RenderPass<>(Runnable::run, capBackend, new Matrix4f(), false, true, RenderPass.Order.OPAQUE, true, pool);
        pass.submit("mat", m, new Matrix4f(), 1, 1, 1, 1, 0x00F000F0);
        pass.stampLastIrisIds(50008, 5008, 123);
        RenderPass.Stats st = pass.finish(1000);
        check(st.errors == 0
                && Short.toUnsignedInt(captured[0]) == 50008
                && Short.toUnsignedInt(captured[1]) == 5008
                && Short.toUnsignedInt(captured[2]) == 123,
                "stampLastIrisIds mismatch: " + Short.toUnsignedInt(captured[0]) + ","
                        + Short.toUnsignedInt(captured[1]) + "," + Short.toUnsignedInt(captured[2]));
        pool.reset();

        // 6. BSL / Complementary Shadow Pass VSH with mc_Entity + at_midBlock + shadowProjectionInverse
        String shadowVs = """
                #version 330 compatibility
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in ivec2 iris_UV2;
                in vec4 mc_Entity;
                in vec4 mc_midTexCoord;
                in vec3 at_midBlock;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat4 shadowModelViewInverse;
                uniform mat4 shadowProjectionInverse;
                vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(iris_Position, 1.0); }
                void main() {
                    vec4 position = shadowModelViewInverse * shadowProjectionInverse * ftransform();
                    gl_Position = ftransform();
                }
                """;
        IrisVariant.PatchResult shadowPatch = IrisVariant.patchVertexSource(shadowVs, true, false);
        check(shadowPatch.irisPrefix && !shadowPatch.hasNormal && !shadowPatch.hasTangent, "shadow VSH attributes");
        check(shadowPatch.source.contains("vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(tyPos, 1.0); }"),
                "shadow ftransform uses tyPos");

        // 7. Dynamic uniform classification for ExtendedShader resident fast-bind (0.20.0)
        check(IrisVariant.classifyDynamicUniform("iris_TextureMat", org.lwjgl.opengl.GL43C.GL_FLOAT_MAT4) == IrisVariant.DynKind.TEXTURE_MAT, "iris_TextureMat");
        check(IrisVariant.classifyDynamicUniform("iris_ColorModulator", org.lwjgl.opengl.GL43C.GL_FLOAT_VEC4) == IrisVariant.DynKind.COLOR_MODULATOR, "iris_ColorModulator");
        check(IrisVariant.classifyDynamicUniform("iris_FogColor", org.lwjgl.opengl.GL43C.GL_FLOAT_VEC4) == IrisVariant.DynKind.FOG_COLOR, "iris_FogColor vec4");
        check(IrisVariant.classifyDynamicUniform("fogColor", org.lwjgl.opengl.GL43C.GL_FLOAT_VEC3) == IrisVariant.DynKind.FOG_COLOR3, "fogColor vec3");
        check(IrisVariant.classifyDynamicUniform("fogColor", org.lwjgl.opengl.GL43C.GL_FLOAT_VEC4) == IrisVariant.DynKind.NONE, "fogColor type guard");
        check(IrisVariant.classifyDynamicUniform("gtextureSize", org.lwjgl.opengl.GL43C.GL_INT_VEC2) == IrisVariant.DynKind.GTEXTURE_SIZE, "gtextureSize");
        check(IrisVariant.classifyDynamicUniform("atlasSize", org.lwjgl.opengl.GL43C.GL_INT_VEC2) == IrisVariant.DynKind.ATLAS_SIZE, "atlasSize");
        check(IrisVariant.classifyDynamicUniform("blendFunc", org.lwjgl.opengl.GL43C.GL_INT_VEC4) == IrisVariant.DynKind.BLEND_FUNC, "blendFunc");
        check(IrisVariant.classifyDynamicUniform("renderStage", org.lwjgl.opengl.GL43C.GL_INT) == IrisVariant.DynKind.RENDER_STAGE, "renderStage");
        check(IrisVariant.classifyDynamicUniform("entityId", org.lwjgl.opengl.GL43C.GL_INT) == IrisVariant.DynKind.ENTITY_ID, "entityId");
        check(IrisVariant.classifyDynamicUniform("gbufferModelView", org.lwjgl.opengl.GL43C.GL_FLOAT_MAT4) == IrisVariant.DynKind.NONE, "frame-invariant gbufferModelView");

        // 8. IrisParticleVariant patching on real BSL v10.0 & Complementary r5.6.1 gbuffers_textured VSH (0.22.0)
        String bslParticleVs = """
                #version 330 compatibility
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in ivec2 iris_UV2;
                in vec3 iris_Normal;
                in vec4 mc_Entity;
                in vec4 mc_midTexCoord;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat4 iris_TextureMat;
                uniform mat4 iris_LightmapTextureMatrix;
                vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(iris_Position, 1.0); }
                void main() {
                    vec2 texCoord = (iris_TextureMat * vec4(iris_UV0, 0.0, 1.0)).xy;
                    vec2 lmCoord = (iris_LightmapTextureMatrix * vec4(iris_UV2, 0.0, 1.0)).xy;
                    vec2 mid = mc_midTexCoord.xy;
                    gl_Position = ftransform();
                }
                """;
        IrisParticleVariant.PatchResult pBsl = IrisParticleVariant.patchVertexSource(bslParticleVs);
        check(pBsl.irisPrefix && pBsl.hasUv0 && pBsl.hasMidTex && pBsl.midTexVec4 && !pBsl.floatUv2, "BSL particle flags");
        check(pBsl.source.contains("vec4 ftransform() { return (iris_ProjMat * iris_ModelViewMat) * vec4(tyPos, 1.0); }"),
                "particle ftransform uses tyPos");
        check(pBsl.source.contains("vec2 texCoord = (iris_TextureMat * vec4(tyUv0, 0.0, 1.0)).xy;"),
                "particle texCoord uses tyUv0");
        check(pBsl.source.contains("vec2 mid = tyMidTex.xy;"), "particle mc_midTexCoord uses tyMidTex");
        check(pBsl.source.contains("uniform vec3 uTyCamRight;") && pBsl.source.contains("in vec4 tyCenterSize;"),
                "particle uniforms and instanced attributes injected");

        // 9. RenderPass Order.OPAQUE stable shader-group sorting (while Order.MATERIAL stays unsorted)
        java.util.ArrayList<String> opaqueOrder = new java.util.ArrayList<>();
        RenderPass.Backend<String, Object> groupBackend = new RenderPass.Backend<>() {
            @Override public Object pack(List<RenderPass.Part> parts, int vertices) { return null; }
            @Override public void draw(String key, Object buffer, int vertices, RenderPass.Stats metrics) {}
            @Override public void release(Object buffer) {}
            @Override public int residentGroupKey(String key) { return key.startsWith("A") ? 10 : 20; }
            @Override
            public boolean tryResident(String key, List<RenderPass.Part> visible, boolean tn, RenderPass.Stats stats) {
                opaqueOrder.add(key);
                return true;
            }
        };
        RenderPass<String, Object> opPass = new RenderPass<>(Runnable::run, groupBackend, new Matrix4f(), false, true, RenderPass.Order.OPAQUE, true, pool);
        opPass.submit("B1", m, new Matrix4f(), 1, 1, 1, 1, 0);
        opPass.submit("A1", m, new Matrix4f(), 1, 1, 1, 1, 0);
        opPass.submit("B2", m, new Matrix4f(), 1, 1, 1, 1, 0);
        opPass.submit("A2", m, new Matrix4f(), 1, 1, 1, 1, 0);
        opPass.finish(1000);
        pool.reset();
        check(opaqueOrder.equals(List.of("A1", "A2", "B1", "B2")), "Order.OPAQUE must stably group by residentGroupKey: " + opaqueOrder);

        opaqueOrder.clear();
        RenderPass<String, Object> matPass = new RenderPass<>(Runnable::run, groupBackend, new Matrix4f(), false, true, RenderPass.Order.MATERIAL, true, pool);
        matPass.submit("B1", m, new Matrix4f(), 1, 1, 1, 1, 0);
        matPass.submit("A1", m, new Matrix4f(), 1, 1, 1, 1, 0);
        matPass.submit("B2", m, new Matrix4f(), 1, 1, 1, 1, 0);
        matPass.finish(1000);
        pool.reset();
        check(opaqueOrder.equals(List.of("B1", "A1", "B2")), "Order.MATERIAL must preserve insertion order: " + opaqueOrder);

        // 10. Tangyuan 0.23.0: Greedy preferredResidentGroupKey continuation across consecutive layers (even N=2)
        int[] lastResidentKey = {0};
        java.util.ArrayList<String> greedyOrder = new java.util.ArrayList<>();
        RenderPass.Backend<String, Object> greedyBackend = new RenderPass.Backend<>() {
            @Override public Object pack(List<RenderPass.Part> parts, int vertices) { return null; }
            @Override public void draw(String key, Object buffer, int vertices, RenderPass.Stats metrics) {}
            @Override public void release(Object buffer) {}
            @Override public int residentGroupKey(String key) { return key.startsWith("A") ? 10 : 20; }
            @Override public int preferredResidentGroupKey() { return lastResidentKey[0]; }
            @Override
            public boolean tryResident(String key, List<RenderPass.Part> visible, boolean tn, RenderPass.Stats stats) {
                greedyOrder.add(key);
                lastResidentKey[0] = residentGroupKey(key);
                return true;
            }
        };
        RenderPass<String, Object> l0 = new RenderPass<>(Runnable::run, greedyBackend, new Matrix4f(), false, true, RenderPass.Order.OPAQUE, true, pool);
        l0.submit("B0", m, new Matrix4f(), 1, 1, 1, 1, 0);
        l0.submit("A0", m, new Matrix4f(), 1, 1, 1, 1, 0);
        l0.finish(1000);
        pool.reset();
        // L0 ended on B0 (key=20); L1 should run B1 first to avoid switching back to A!
        RenderPass<String, Object> l1 = new RenderPass<>(Runnable::run, greedyBackend, new Matrix4f(), false, true, RenderPass.Order.OPAQUE, true, pool);
        l1.submit("A1", m, new Matrix4f(), 1, 1, 1, 1, 0);
        l1.submit("B1", m, new Matrix4f(), 1, 1, 1, 1, 0);
        l1.finish(1000);
        pool.reset();
        check(greedyOrder.equals(List.of("A0", "B0", "B1", "A1")), "greedy continuation failed: " + greedyOrder);

        // 11. Tangyuan 0.23.0: ShadowCuller pure geometric decision rules
        check(ShadowCuller.classifyEntityShadow(true, true, 10000.0, 0.3, 48.0) == ShadowCuller.REASON_KEEP,
                "local player must never be culled");
        check(ShadowCuller.classifyEntityShadow(false, true, 25.0, 0.5, 48.0) == ShadowCuller.REASON_WATER_TINY,
                "tiny underwater fish must be culled in shadow pass");
        check(ShadowCuller.classifyEntityShadow(false, true, 25.0, 1.8, 48.0) == ShadowCuller.REASON_KEEP,
                "humanoid in water nearby must stay");
        check(ShadowCuller.classifyEntityShadow(false, false, 20.0 * 20.0, 0.4, 48.0) == ShadowCuller.REASON_KEEP,
                "tiny land entity within 24m must stay");
        check(ShadowCuller.classifyEntityShadow(false, false, 26.0 * 26.0, 0.4, 48.0) == ShadowCuller.REASON_TINY_DIST,
                "tiny land entity beyond 24m must be culled");
        check(ShadowCuller.classifyEntityShadow(false, false, 40.0 * 40.0, 1.9, 48.0) == ShadowCuller.REASON_KEEP,
                "standard entity within 48m must stay");
        check(ShadowCuller.classifyEntityShadow(false, false, 52.0 * 52.0, 1.9, 48.0) == ShadowCuller.REASON_DIST,
                "standard entity beyond 48m must be culled");
        check(ShadowCuller.classifyEntityShadow(false, false, 80.0 * 80.0, 3.5, 48.0) == ShadowCuller.REASON_KEEP,
                "large vehicle within 96m (2x) must stay");
        check(ShadowCuller.classifyEntityShadow(false, false, 100.0 * 100.0, 3.5, 48.0) == ShadowCuller.REASON_DIST,
                "large vehicle beyond 96m must be culled");
        check(!ShadowCuller.shouldCullBlockEntityShadow(40.0 * 40.0, 48.0), "BE within 48m must stay");
        check(ShadowCuller.shouldCullBlockEntityShadow(50.0 * 50.0, 48.0), "BE beyond 48m must be culled");

        // 12. Tangyuan 0.23.3: invariant gl_Position injected for bit-identical GL_EQUAL armor glint depth
        check(bslPatch.source.contains("invariant gl_Position;"), "BSL entities VS must declare invariant gl_Position");
        check(compRigged.source.contains("invariant gl_Position;"), "Complementary rigged VS must declare invariant gl_Position");
        String compGlintVs = """
                #version 130
                in vec3 iris_Position;
                in vec2 iris_UV0;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat4 iris_TextureMat;
                uniform vec4 iris_ColorModulator;
                out vec2 texCoord;
                flat out vec4 glColor;
                vec4 iris_ftransform() { return iris_ProjMat * iris_ModelViewMat * vec4(iris_Position, 1.0); }
                void main() {
                    gl_Position = iris_ftransform();
                    texCoord = (iris_TextureMat * vec4(iris_UV0, 0.0, 1.0)).xy;
                    glColor = iris_ColorModulator;
                }
                """;
        IrisVariant.PatchResult glintPatch = IrisVariant.patchVertexSource(compGlintVs, true, false);
        check(glintPatch.source.contains("invariant gl_Position;"), "Complementary armor glint VS must declare invariant gl_Position");
        check(glintPatch.source.contains("return iris_ProjMat * iris_ModelViewMat * vec4(tyPos, 1.0);"), "glint iris_ftransform uses tyPos");

        // 13. Tangyuan 0.23.4: Bliss v2.1.2 all_solid.vsh & all_translucent.vsh post-Iris patching (rigid + rigged)
        String blissTranslucentVs = """
                #version 330 compatibility
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in ivec2 iris_UV1;
                in ivec2 iris_UV2;
                in vec3 iris_Normal;
                in vec4 at_tangent;
                in vec4 mc_Entity;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat3 iris_NormalMat;
                uniform mat4 iris_TextureMat;
                out vec4 lmtexcoord;
                out vec4 color;
                out vec4 normalMat;
                out vec4 tangent;
                out vec3 binormal;
                vec4 toClipSpace3(vec3 v) { return vec4(vec3(iris_ProjMat[0].x, iris_ProjMat[1].y, iris_ProjMat[2].z) * v + iris_ProjMat[3].xyz, -v.z); }
                void main() {
                    lmtexcoord.xy = (iris_TextureMat * vec4(iris_UV0, 0.0, 1.0)).xy;
                    lmtexcoord.zw = vec2(iris_UV2) / 240.0;
                    vec3 position = mat3(iris_ModelViewMat) * iris_Position + iris_ModelViewMat[3].xyz;
                    gl_Position = toClipSpace3(position);
                    tangent = vec4(normalize(iris_NormalMat * at_tangent.rgb), at_tangent.w);
                    normalMat = vec4(normalize(iris_NormalMat * iris_Normal), 0.9);
                    vec3 tangent2 = normalize(iris_NormalMat * at_tangent.rgb);
                    binormal = normalize(cross(tangent2.rgb, normalMat.xyz) * at_tangent.w);
                    color = vec4(iris_Color.rgb, 1.0);
                }
                """;
        IrisVariant.PatchResult blissRigid = IrisVariant.patchVertexSource(blissTranslucentVs, true, false);
        check(blissRigid.source.contains("invariant gl_Position;"), "Bliss translucent rigid VS must declare invariant gl_Position");
        check(blissRigid.source.contains("mat3(iris_ModelViewMat) * tyPos"), "Bliss translucent rigid VS must use tyPos");
        check(blissRigid.source.contains("normalize(iris_NormalMat * tyNormal)"), "Bliss translucent rigid VS must use tyNormal");
        check(blissRigid.source.contains("normalize(iris_NormalMat * tyTangent.rgb)"), "Bliss translucent rigid VS must use tyTangent");
        IrisVariant.PatchResult blissRigged = IrisVariant.patchVertexSource(blissTranslucentVs, true, true);
        check(blissRigged.source.contains("invariant gl_Position;"), "Bliss translucent rigged VS must declare invariant gl_Position");
        check(blissRigged.source.contains("vec2(tyUv2) / 240.0"), "Bliss translucent rigged VS must use tyUv2");

        // 14. Tangyuan 0.23.7: opaque G-buffer entity RenderType name guard
        String[] opaqueEntityNames = {
            "armor_cutout_no_cull",
            "entity_solid",
            "entity_cutout",
            "entity_cutout_no_cull",
            "entity_cutout_no_cull_z_offset",
            "entity_smooth_cutout",
            "entity_decal"
        };
        for (String name : opaqueEntityNames) {
            check(IrisBridge.isOpaqueEntityRenderTypeName(name), "must treat as opaque G-buffer entity RT: " + name);
        }
        String[] nonOpaqueEntityNames = {
            null, "",
            "entity_translucent",
            "entity_translucent_cull",
            "entity_translucent_emissive",
            "item_entity_translucent_cull",
            "entity_no_outline",
            "eyes",
            "armor_entity_glint",
            "armor_glint",
            "entity_glint",
            "entity_glint_direct",
            "entity_shadow",
            "entity_alpha"
        };
        for (String name : nonOpaqueEntityNames) {
            check(!IrisBridge.isOpaqueEntityRenderTypeName(name), "must NOT treat as opaque G-buffer entity RT: " + name);
        }

        // 15. Tangyuan 0.23.8: Oculus removeReady() RenderedBuffer release guard
        check(IrisBridge.hasRenderedBufferReleaseGuard(), "BufferBuilder$RenderedBuffer.f_231191_ guard must resolve");
        check(IrisBridge.releaseUnreleasedOculusSegments(null) == 0, "null map must return 0");
        check(IrisBridge.releaseUnreleasedOculusSegments(java.util.Collections.emptyMap()) == 0, "empty map must return 0");
        check(IrisBridge.leakedOculusSegmentsReleased() == 0L, "initial leaked count must be 0");

        // 16. Tangyuan 0.23.9: Photon v1.4 compatibility (vec3 mc_Entity, invariant-preserved dead uniforms, blockEntityId/itemId)
        String photonSolidVs = """
                #version 400 compatibility
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in ivec2 iris_UV1;
                in ivec2 iris_UV2;
                in vec3 iris_Normal;
                in vec4 at_tangent;
                in vec3 mc_Entity;
                uniform mat4 iris_ModelViewMat;
                uniform mat4 iris_ProjMat;
                uniform mat3 iris_NormalMat;
                uniform mat4 iris_TextureMat;
                uniform vec3 cameraPosition;
                out vec2 uv;
                out vec2 light_levels;
                out mat3 tbn;
                mat3 get_tbn_matrix() {
                    vec3 n = normalize(iris_NormalMat * iris_Normal);
                    vec3 t = normalize(iris_NormalMat * at_tangent.xyz);
                    vec3 b = cross(t, n) * at_tangent.w;
                    return mat3(t, b, n);
                }
                vec3 animate_vertex(vec3 pos, vec3 id) { return pos; }
                void main() {
                    uv = (iris_TextureMat * vec4(iris_UV0, 0.0, 1.0)).xy;
                    light_levels = vec2(iris_UV2) / 240.0;
                    tbn = get_tbn_matrix();
                    vec3 pos = iris_Position;
                    pos = pos + cameraPosition;
                    pos = animate_vertex(pos, mc_Entity);
                    pos = pos - cameraPosition;
                    gl_Position = iris_ProjMat * iris_ModelViewMat * vec4(pos, 1.0);
                }
                """;
        IrisVariant.PatchResult photonRigid = IrisVariant.patchVertexSource(photonSolidVs, true, false);
        check(photonRigid.irisPrefix && photonRigid.hasNormal && photonRigid.hasTangent && photonRigid.hasUv2,
                "Photon v1.4 rigid attributes detected");
        check(photonRigid.source.contains("invariant gl_Position;"),
                "Photon v1.4 rigid VS must declare invariant gl_Position");
        check(photonRigid.source.contains("normalize(iris_NormalMat * tyNormal)")
                && photonRigid.source.contains("normalize(iris_NormalMat * tyTangent.xyz)"),
                "Photon v1.4 get_tbn_matrix() helper before main() must use tyNormal and tyTangent");
        check(photonRigid.source.contains("vec3 pos = tyPos;"),
                "Photon v1.4 main() must use tyPos");

        IrisVariant.PatchResult photonRigged = IrisVariant.patchVertexSource(photonSolidVs, true, true);
        check(photonRigged.source.contains("#extension GL_ARB_shader_storage_buffer_object : require"),
                "Photon v1.4 rigged (<430) must inject SSBO extension");
        check(photonRigged.source.contains("light_levels = vec2(tyUv2) / 240.0;"),
                "Photon v1.4 rigged VS must use tyUv2");
        check(photonRigged.source.contains("tyUv2 = tyGlow ? ivec2(240, 240) : iris_UV2;"),
                "Photon v1.4 rigged glow UV2 override");

        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC3), "GL_FLOAT_VEC3 (35665) mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_INT_VEC3), "GL_INT_VEC3 mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC4), "GL_FLOAT_VEC4 mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_INT_VEC4), "GL_INT_VEC4 mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC2), "GL_FLOAT_VEC2 mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_INT_VEC2), "GL_INT_VEC2 mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT), "GL_FLOAT mc_Entity");
        check(IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_INT), "GL_INT mc_Entity");
        check(!IrisVariant.isSupportedMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_MAT4), "GL_FLOAT_MAT4 must be rejected");

        check(!IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC3), "GL_FLOAT_VEC3 is not int");
        check(IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_INT_VEC3), "GL_INT_VEC3 is int");
        check(!IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC4), "GL_FLOAT_VEC4 is not int");
        check(IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_INT_VEC4), "GL_INT_VEC4 is int");
        check(!IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC2), "GL_FLOAT_VEC2 is not int");
        check(IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_INT_VEC2), "GL_INT_VEC2 is int");
        check(!IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_FLOAT), "GL_FLOAT is not int");
        check(IrisVariant.isIntMcEntityType(org.lwjgl.opengl.GL43C.GL_INT), "GL_INT is int");

        check(IrisVariant.canOmitDeadSourceUniform(org.lwjgl.opengl.GL43C.GL_FLOAT_VEC3), "dead vec3 cameraPosition may be omitted");
        check(!IrisVariant.canOmitDeadSourceUniform(org.lwjgl.opengl.GL43C.GL_SAMPLER_2D), "opaque GL_SAMPLER_2D must NOT be omitted");
        check(!IrisVariant.canOmitDeadSourceUniform(org.lwjgl.opengl.GL43C.GL_IMAGE_2D), "opaque GL_IMAGE_2D must NOT be omitted");

        check(IrisVariant.classifyDynamicUniform("blockEntityId", org.lwjgl.opengl.GL43C.GL_INT) == IrisVariant.DynKind.BLOCK_ENTITY_ID,
                "blockEntityId dynamic uniform");
        check(IrisVariant.classifyDynamicUniform("currentRenderedItemId", org.lwjgl.opengl.GL43C.GL_INT) == IrisVariant.DynKind.ITEM_ID,
                "currentRenderedItemId dynamic uniform");

        // 17. Tangyuan 0.24.0: Per-vertex color (RGBA8), per-instance UV scroll offset, and onShadowPassBegin
        // 17a. IrisVariant rigid patching on BSL, Complementary, Bliss, Photon, Fallback, Shadow, Glint
        for (IrisVariant.PatchResult pr : new IrisVariant.PatchResult[]{ bslPatch, fbPatch, shadowPatch, blissRigid, photonRigid }) {
            check(pr.source.contains("in vec4 tyVertColor;"), "rigid shader with Color must declare tyVertColor");
            check(pr.source.contains("vec2 tyUvOff = vec2(tyPose[0][3], tyPose[1][3]);"), "rigid shader must unpack tyUvOff");
            check(pr.source.contains("mat4 tyP = tyPose;"), "rigid shader must construct tyP");
            check(pr.source.contains("tyP[0][3] = 0.0;") && pr.source.contains("tyP[1][3] = 0.0;"), "rigid shader must zero tyP[0][3]/tyP[1][3]");
            check(pr.source.contains("tyPos = (tyP * vec4("), "rigid shader must transform Position with tyP");
            check(pr.source.contains("tyUv0 = "), "rigid shader with UV0 must compute tyUv0");
            check(pr.source.contains("tyColor = "), "rigid shader with Color must compute tyColor");
        }
        check(bslPatch.source.contains("tyM3 = mat3(tyP);"), "BSL rigid normal matrix must use tyP");
        check(bslPatch.source.contains("tyMidTex = mc_midTexCoord + vec4(tyUvOff, 0.0, 0.0);"), "BSL rigid vec4 mc_midTexCoord must scroll by tyUvOff");
        check(bslPatch.source.contains("tyUv0 = iris_UV0 + tyUvOff;"), "BSL rigid iris_UV0 must scroll by tyUvOff");
        check(bslPatch.source.contains("tyColor = iris_Color * tyVertColor;"), "BSL rigid iris_Color must modulate by tyVertColor");
        check(blissRigid.source.contains("color = vec4(tyColor.rgb, 1.0);"), "Bliss rigid must use tyColor");
        check(blissRigid.source.contains("vec4(tyUv0, 0.0, 1.0)"), "Bliss rigid must use tyUv0");
        check(photonRigid.source.contains("vec4(tyUv0, 0.0, 1.0)"), "Photon rigid must use tyUv0");
        check(fbPatch.source.contains("tyColor = Color * tyVertColor;"), "Fallback rigid must modulate Color");
        check(fbPatch.source.contains("tyUv0 = UV0 + tyUvOff;"), "Fallback rigid must scroll UV0");

        // Shaders without Color (e.g. Complementary armor glint) must NOT declare tyVertColor or tyColor
        check(!glintPatch.source.contains("tyVertColor"), "glint VS without Color must NOT declare tyVertColor");
        check(!glintPatch.source.contains("tyColor"), "glint VS without Color must NOT declare tyColor");
        check(glintPatch.source.contains("vec2 tyUvOff = vec2(tyPose[0][3], tyPose[1][3]);"), "glint VS with UV0 must unpack tyUvOff");
        check(glintPatch.source.contains("tyUv0 = iris_UV0 + tyUvOff;"), "glint VS must compute tyUv0");
        check(glintPatch.source.contains("vec4(tyUv0, 0.0, 1.0)"), "glint VS must use tyUv0");

        // Rigged shaders must NOT inject tyVertColor, tyUvOff, or tyP
        for (IrisVariant.PatchResult pr : new IrisVariant.PatchResult[]{ compRigged, blissRigged, photonRigged }) {
            check(!pr.source.contains("tyVertColor"), "rigged shader must NOT declare tyVertColor");
            check(!pr.source.contains("tyUvOff"), "rigged shader must NOT declare tyUvOff");
            check(!pr.source.contains("mat4 tyP ="), "rigged shader must NOT declare tyP");
        }

        // Rigid vec2 mc_midTexCoord + helper before main() reading iris_Color/iris_UV0/mc_midTexCoord
        String helperVs = """
                #version 330 core
                in vec3 iris_Position;
                in vec4 iris_Color;
                in vec2 iris_UV0;
                in vec2 mc_midTexCoord;
                vec4 getCol() { return iris_Color; }
                vec2 getUv() { return iris_UV0 + mc_midTexCoord; }
                void main() { gl_Position = vec4(iris_Position, 1.0) + getCol() + vec4(getUv(), 0.0, 0.0); }
                """;
        IrisVariant.PatchResult helperPatch = IrisVariant.patchVertexSource(helperVs, true, false);
        check(helperPatch.source.contains("vec4 getCol() { return tyColor; }"), "helper before main must read tyColor");
        check(helperPatch.source.contains("vec2 getUv() { return tyUv0 + tyMidTex; }"), "helper before main must read tyUv0/tyMidTex");
        check(helperPatch.source.contains("in vec2 mc_midTexCoord;\nvec2 tyMidTex;"), "vec2 mc_midTexCoord decl");
        check(helperPatch.source.contains("tyMidTex = mc_midTexCoord + tyUvOff;"), "vec2 mc_midTexCoord offset");

        // Rigid identifier conflict guard
        for (String conflict : new String[]{ "tyVertColor", "tyColor", "tyUv0", "tyMidTex", "tyUvOff", "tyP" }) {
            String bad = "#version 330 core\nin vec3 iris_Position;\nvoid main() { float " + conflict + " = 0.0; gl_Position = vec4(iris_Position, 1.0); }";
            boolean threw = false;
            try { IrisVariant.patchVertexSource(bad, false, false); }
            catch (IllegalArgumentException expected) { threw = true; }
            check(threw, "rigid conflict identifier must be rejected: " + conflict);
        }

        // 17b. Mesh.buildColored + TangyuanMesh.fromColoredTriangles + packRgba + equality/matches/bytes
        int c0 = tangyuan.api.TangyuanMesh.packRgba(255, 128, 64, 255);
        int c1 = tangyuan.api.TangyuanMesh.packRgba(0, 200, 100, 128);
        int c2 = tangyuan.api.TangyuanMesh.packRgba(50, 100, 200, 255);
        int[] srcColors = { c0, c1, c2 };
        float[] triCopy = tri.clone();
        Mesh colored = Mesh.buildColored(triCopy, srcColors);
        srcColors[0] = 0; // verify defensive clone
        check(colored.hasVertexColors(), "colored mesh must report hasVertexColors=true");
        check(!m.hasVertexColors(), "standard mesh must report hasVertexColors=false");
        check(colored.vertexColor(0) == c0 && colored.vertexColor(1) == c1 && colored.vertexColor(2) == c2,
                "vertexColor values mismatch");
        check(m.vertexColor(0) == 0xFFFFFFFF && m.vertexColor(2) == 0xFFFFFFFF, "uncolored vertexColor must default white");
        check(!colored.equals(m) && !m.equals(colored), "colored mesh must not equal uncolored mesh");
        check(colored.bytes() == m.bytes() + 12L, "colored mesh bytes must include 4*vertexCount");
        java.nio.FloatBuffer triFb = java.nio.FloatBuffer.wrap(tri);
        check(m.matches(triFb), "standard mesh should match identical FloatBuffer");
        check(!colored.matches(triFb), "colored mesh must NOT match uncolored FloatBuffer");
        Mesh coloredNull = Mesh.buildColored(tri, null);
        check(!coloredNull.hasVertexColors() && coloredNull.equals(m), "buildColored(verts, null) equals build(verts)");
        boolean badLen = false;
        try { Mesh.buildColored(tri, new int[]{ c0, c1 }); }
        catch (IllegalArgumentException expected) { badLen = true; }
        check(badLen, "mismatched vertexColors length must throw");
        tangyuan.api.TangyuanMesh apiColored = tangyuan.api.TangyuanMesh.fromColoredTriangles(tri, new int[]{ c0, c1, c2 });
        check(apiColored.hasVertexColors() && apiColored.vertexCount() == 3, "TangyuanMesh.fromColoredTriangles API");

        // 17c. StreamingBackend.packNewEntity vertex color modulation & UV offset parity + PartPool reset
        float uOff = 0.25f, vOff = -0.125f;
        RenderPass.Backend<String, Object> inspectBackend = new RenderPass.Backend<>() {
            @Override
            public Object pack(List<RenderPass.Part> parts, int vertices) {
                java.nio.ByteBuffer bb = StreamingBackend.packNewEntity(parts, vertices);
                long base = org.lwjgl.system.MemoryUtil.memAddress(bb);
                // Vertex 0: c0=(255,128,64,255) * (0.5,1.0,0.5,1.0) => (128,128,32,255)
                check((org.lwjgl.system.MemoryUtil.memGetByte(base + 12L) & 0xFF) == 128, "packNewEntity v0 r");
                check((org.lwjgl.system.MemoryUtil.memGetByte(base + 13L) & 0xFF) == 128, "packNewEntity v0 g");
                check((org.lwjgl.system.MemoryUtil.memGetByte(base + 14L) & 0xFF) == 32, "packNewEntity v0 b");
                check((org.lwjgl.system.MemoryUtil.memGetByte(base + 15L) & 0xFF) == 255, "packNewEntity v0 a");
                check(org.lwjgl.system.MemoryUtil.memGetFloat(base + 16L) == uOff, "packNewEntity v0 u offset");
                check(org.lwjgl.system.MemoryUtil.memGetFloat(base + 20L) == vOff, "packNewEntity v0 v offset");
                // Vertex 1: c1=(0,200,100,128) * (0.5,1.0,0.5,1.0) => (0,200,50,128), uv=(1+uOff, 0+vOff)
                long v1 = base + StreamingBackend.NEW_ENTITY_STRIDE;
                check((org.lwjgl.system.MemoryUtil.memGetByte(v1 + 12L) & 0xFF) == 0, "packNewEntity v1 r");
                check((org.lwjgl.system.MemoryUtil.memGetByte(v1 + 13L) & 0xFF) == 200, "packNewEntity v1 g");
                check((org.lwjgl.system.MemoryUtil.memGetByte(v1 + 14L) & 0xFF) == 50, "packNewEntity v1 b");
                check((org.lwjgl.system.MemoryUtil.memGetByte(v1 + 15L) & 0xFF) == 128, "packNewEntity v1 a");
                check(org.lwjgl.system.MemoryUtil.memGetFloat(v1 + 16L) == 1.0f + uOff, "packNewEntity v1 u offset");
                check(org.lwjgl.system.MemoryUtil.memGetFloat(v1 + 20L) == vOff, "packNewEntity v1 v offset");
                return bb;
            }
            @Override public void draw(String key, Object buffer, int vertices, RenderPass.Stats metrics) {}
            @Override public void release(Object buffer) {
                if (buffer instanceof java.nio.ByteBuffer bb) StreamingBackend.freePacked(bb);
            }
        };
        RenderPass<String, Object> inspPass = new RenderPass<>(Runnable::run, inspectBackend, new Matrix4f(), false, false, RenderPass.Order.MATERIAL, false, null);
        inspPass.submit("mat", colored, new Matrix4f(), 0.5f, 1.0f, 0.5f, 1.0f, 0x00F000F0, RenderPass.NO_OVERLAY, uOff, vOff);
        RenderPass.Stats inspStats = inspPass.finish(1000);
        check(inspStats.errors == 0 && inspStats.drawn == 1, "packNewEntity colored+uv pass failed");

        // Verify PartPool resets uOffset/vOffset between reused parts
        final float[] capUv = new float[2];
        RenderPass.Backend<String, Object> uvCapBackend = new RenderPass.Backend<>() {
            @Override public Object pack(List<RenderPass.Part> parts, int vertices) { return null; }
            @Override public void draw(String key, Object buffer, int vertices, RenderPass.Stats metrics) {}
            @Override public void release(Object buffer) {}
            @Override
            public boolean tryResident(String key, List<RenderPass.Part> visible, boolean tn, RenderPass.Stats stats) {
                capUv[0] = visible.get(0).uOffset;
                capUv[1] = visible.get(0).vOffset;
                return true;
            }
        };
        RenderPass<String, Object> poolUv1 = new RenderPass<>(Runnable::run, uvCapBackend, new Matrix4f(), false, true, RenderPass.Order.OPAQUE, false, pool);
        poolUv1.submit("mat", colored, new Matrix4f(), 1, 1, 1, 1, 0, RenderPass.NO_OVERLAY, 0.5f, 0.75f);
        poolUv1.finish(1000);
        pool.reset();
        check(capUv[0] == 0.5f && capUv[1] == 0.75f, "pooled part must preserve submitted UV offset");
        RenderPass<String, Object> poolUv2 = new RenderPass<>(Runnable::run, uvCapBackend, new Matrix4f(), false, true, RenderPass.Order.OPAQUE, false, pool);
        poolUv2.submit("mat", m, new Matrix4f(), 1, 1, 1, 1, 0);
        poolUv2.finish(1000);
        pool.reset();
        check(capUv[0] == 0.0f && capUv[1] == 0.0f, "pooled part must reset UV offset to 0 on reuse");

        // 17d. TangyuanEngine API_VERSION 1.3 & TangyuanAdapter.onShadowPassBegin dispatch
        check("1.3".equals(tangyuan.api.TangyuanEngine.API_VERSION), "API_VERSION must be 1.3");
        final long[] shadowFrame = { -1L };
        String testAdapterId = "ty_test_shadow_0240";
        tangyuan.api.TangyuanAdapter testAdapter = new tangyuan.api.TangyuanAdapter() {
            @Override public String id() { return testAdapterId; }
            @Override public String displayName() { return "TestShadow"; }
            @Override public void onShadowPassBegin(long frameId) { shadowFrame[0] = frameId; }
            @Override public tangyuan.api.AdapterStats snapshot() { return null; }
        };
        try {
            tangyuan.api.TangyuanEngine.registerAdapter(testAdapter);
            tangyuan.api.TangyuanEngine.dispatchShadowPassBegin(42L);
            check(shadowFrame[0] == 42L, "onShadowPassBegin must receive frameId=42, got " + shadowFrame[0]);
        } finally {
            tangyuan.api.TangyuanEngine.unregisterAdapter(testAdapterId);
        }

        // 18. Tangyuan 0.25.0 (API 1.2): Zero-extra-VRAM per-vertex smooth lightmap + GPU kinetic group
        // 18a. Mesh.packLight8 / unpackBlockLight / unpackSkyLight / buildLit / fromLitTriangles
        byte l8a = Mesh.packLight8(0x00F0_00E0); // block=14, sky=15
        check(Mesh.unpackBlockLight(l8a) == 0xE0, "unpackBlockLight 14 failed: " + Mesh.unpackBlockLight(l8a));
        check(Mesh.unpackSkyLight(l8a) == 0xF0, "unpackSkyLight 15 failed: " + Mesh.unpackSkyLight(l8a));
        check(tangyuan.api.TangyuanMesh.packLight8(0x0020_0000) == (byte) 0x20, "TangyuanMesh.packLight8 mismatch");
        check(Mesh.packLight8(0x0FF0_0FF0) == (byte) 0xFF, "packLight8 must clamp to 15/15");
        check(Mesh.packLight8(0) == 0, "packLight8(0) must be 0");

        float[] litTri = {
                0, 1, 0, 0, 0, 0, 0, 0,
                0, 1, 0, 1, 0, 1, 0, 0,
                0, 1, 0, 0, 1, 0, 0, 1
        };
        int[] litColors = { 0xFFFFFFFF, 0xFF8080FF, 0xFFFFFFFF };
        byte[] litBytes = { l8a, (byte) 0x35, 0 };
        Mesh litMesh = Mesh.buildLit(litTri, litColors, litBytes);
        check(litMesh.hasVertexLights(), "litMesh must report hasVertexLights()=true");
        check(litMesh.vertexLightByte(0) == l8a && litMesh.vertexLightByte(1) == (byte) 0x35 && litMesh.vertexLightByte(2) == 0,
                "litMesh vertex lights mismatch");
        // Defensive copy check
        litBytes[0] = 0;
        check(litMesh.vertexLightByte(0) == l8a, "Mesh.buildLit must defensively copy vertexLights");
        // All-zero lights normalize to null (zero memory overhead)
        byte[] zeroLights = { 0, 0, 0 };
        Mesh zeroLitMesh = Mesh.buildLit(litTri, null, zeroLights);
        check(!zeroLitMesh.hasVertexLights(), "All-zero vertexLights must normalize to null");
        check(zeroLitMesh.bytes() == Mesh.build(litTri).bytes(), "Zero-light mesh must add 0 bytes");
        check(litMesh.bytes() == Mesh.buildColored(litTri, litColors).bytes() + 3L, "litMesh bytes() must include vertexLights length");
        check(!litMesh.equals(Mesh.buildColored(litTri, litColors)), "litMesh must not equal unlit colored mesh");
        tangyuan.api.TangyuanMesh apiLit = tangyuan.api.TangyuanMesh.fromLitTriangles(litTri, litColors, new byte[]{ l8a, 0, 0 });
        check(apiLit.hasVertexLights(), "TangyuanMesh.fromLitTriangles must preserve hasVertexLights");

        // 18b. StreamingBackend.packNewEntity per-vertex light merging (CPU fallback consistency)
        // base block=0x60 (6), base sky=0x40 (4); vertex 0 has (bl=0xE0, sl=0xF0), vertex 1 has (bl=0x50, sl=0x30), vertex 2 has (0,0)
        java.nio.ByteBuffer packedLit = null;
        try {
            // Note: Part.pos is private; submit through RenderPass pack path using a quick helper backend
            final java.nio.ByteBuffer[] capBuf = { null };
            RenderPass.Backend<String, java.nio.ByteBuffer> packOnly = new RenderPass.Backend<>() {
                @Override public java.nio.ByteBuffer pack(List<RenderPass.Part> parts, int verts) { return StreamingBackend.packNewEntity(parts, verts); }
                @Override public void draw(String key, java.nio.ByteBuffer b, int v, RenderPass.Stats s) { capBuf[0] = b; }
                @Override public void release(java.nio.ByteBuffer b) { /* freed below */ }
            };
            RenderPass<String, java.nio.ByteBuffer> litPass = new RenderPass<>(Runnable::run, packOnly, new Matrix4f(), false, false);
            litPass.submit("mat", litMesh, new Matrix4f(), 1, 1, 1, 1, 0x0040_0060);
            litPass.finish(2000);
            packedLit = capBuf[0];
            check(packedLit != null && packedLit.remaining() == 3 * StreamingBackend.NEW_ENTITY_STRIDE, "packedLit size mismatch");
            // Vertex 0: max(0x60, 0xE0)=0xE0, max(0x40, 0xF0)=0xF0
            check((packedLit.getShort(28) & 0xFFFF) == 0xE0 && (packedLit.getShort(30) & 0xFFFF) == 0xF0, "v0 light merge failed");
            // Vertex 1: max(0x60, 0x50)=0x60, max(0x40, 0x30)=0x40
            int o1 = StreamingBackend.NEW_ENTITY_STRIDE;
            check((packedLit.getShort(o1 + 28) & 0xFFFF) == 0x60 && (packedLit.getShort(o1 + 30) & 0xFFFF) == 0x40, "v1 light merge failed");
            // Vertex 2: max(0x60, 0)=0x60, max(0x40, 0)=0x40
            int o2 = 2 * StreamingBackend.NEW_ENTITY_STRIDE;
            check((packedLit.getShort(o2 + 28) & 0xFFFF) == 0x60 && (packedLit.getShort(o2 + 30) & 0xFFFF) == 0x40, "v2 light merge failed");
        } finally {
            if (packedLit != null) StreamingBackend.freePacked(packedLit);
        }

        // 18c. IrisVariant.patchVertexSource per-vertex smooth lightmap checks across shaderpacks
        check(bslPatch.hasVertLight, "BSL rigid must enable hasVertLight");
        check(bslPatch.source.contains("in int tyVertLight;"), "BSL rigid must declare in int tyVertLight");
        check(bslPatch.source.contains("int tyVb = (tyVertLight & 15) << 4;"), "BSL rigid must unpack tyVb");
        check(bslPatch.source.contains("int tyVs = ((tyVertLight >> 4) & 15) << 4;"), "BSL rigid must unpack tyVs");
        check(bslPatch.source.contains("tyUv2 = max(iris_UV2, ivec2(tyVb, tyVs));"), "BSL rigid must max iris_UV2");

        // Complementary helper function before main() must read tyUv2
        IrisVariant.PatchResult compRigidCheck = IrisVariant.patchVertexSource(compEntitiesVs, true, false);
        check(compRigidCheck.hasVertLight, "Complementary rigid must enable hasVertLight");
        check(compRigidCheck.source.contains("vec2 GetLightMapCoordinates() { return (iris_LightmapTextureMatrix * vec4(tyUv2, 0.0, 1.0)).xy; }"),
                "Complementary rigid GetLightMapCoordinates() must use tyUv2:\n" + compRigidCheck.source);
        check(!compRigged.hasVertLight, "Complementary rigged must NOT enable hasVertLight");

        // Bliss & Photon rigid vs rigged
        IrisVariant.PatchResult blissRigidCheck = IrisVariant.patchVertexSource(blissTranslucentVs, true, false);
        check(blissRigidCheck.hasVertLight && blissRigidCheck.source.contains("vec2(tyUv2) / 240.0"),
                "Bliss rigid must patch tyUv2");
        check(!blissRigged.hasVertLight, "Bliss rigged must NOT enable hasVertLight");
        check(photonRigid.hasVertLight && photonRigid.source.contains("light_levels = vec2(tyUv2) / 240.0;"),
                "Photon v1.4 rigid must enable hasVertLight and patch tyUv2");
        check(!photonRigged.hasVertLight, "Photon v1.4 rigged must NOT enable hasVertLight");

        // Shadow pass contains at_midBlock -> must NOT enable hasVertLight
        IrisVariant.PatchResult shadowCheck = IrisVariant.patchVertexSource(shadowVs, true, false);
        check(!shadowCheck.hasVertLight && !shadowCheck.source.contains("tyVertLight"),
                "shadow.vsh with at_midBlock must NOT inject tyVertLight");

        // Comment mentioning at_midBlock must NOT suppress hasVertLight
        String commentedMidBlockVs = bslEntitiesVs.replace("void main() {", "// note: ignore at_midBlock in comment\nvoid main() {");
        IrisVariant.PatchResult commentCheck = IrisVariant.patchVertexSource(commentedMidBlockVs, true, false);
        check(commentCheck.hasVertLight && commentCheck.source.contains("in int tyVertLight;"),
                "comment mentioning at_midBlock must NOT disable hasVertLight");

        // Explicit declaration in vec3 at_midBlock; MUST suppress hasVertLight
        String explicitMidBlockVs = bslEntitiesVs.replace("void main() {", "in vec3 at_midBlock;\nvoid main() {");
        IrisVariant.PatchResult explicitCheck = IrisVariant.patchVertexSource(explicitMidBlockVs, true, false);
        check(!explicitCheck.hasVertLight && !explicitCheck.source.contains("tyVertLight"),
                "explicit at_midBlock declaration must disable hasVertLight");

        // Conflict checks for tyVertLight / tyVb / tyVs / tyUv2
        for (String badId : new String[]{ "tyVertLight", "tyVb", "tyVs", "tyUv2" }) {
            String conflictVs = bslEntitiesVs.replace("void main() {", "int " + badId + " = 0;\nvoid main() {");
            boolean idRejected = false;
            try {
                IrisVariant.patchVertexSource(conflictVs, true, false);
            } catch (IllegalArgumentException expected) {
                idRejected = true;
            }
            check(idRejected, "IrisVariant must reject shader containing conflicting identifier " + badId);
        }

        // 18d. TangyuanKineticGroup API & KineticGpuDispatcher frustum plane extraction parity with JOML
        tangyuan.api.TangyuanKineticGroup kg = tangyuan.api.TangyuanKineticGroup.create();
        check(kg.instanceCount() == 0 && kg.version() == 0 && !kg.isClosed(), "Fresh kinetic group state mismatch");
        kg.beginWrite(1); // force auto-grow on second write
        kg.writeRotating(1f, 2f, 3f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 45f, 90f, 0xFFFFFFFF, 0x00F000E0, 0x000A0000);
        kg.writeScrolling(4f, 5f, 6f, 0f, 0f, 0f, 1f, 0.1f, 0.2f, 0.3f, 0.4f, 0f, 0f, 1f, 1f, 0xFFFFFFFF, 0x00200010, 0x000A0000);
        kg.endWrite();
        check(kg.instanceCount() == 2 && kg.version() == 1, "Kinetic group after write mismatch");
        kg.close();
        check(kg.isClosed() && kg.instanceCount() == 0, "Closed kinetic group state mismatch");

        // Verify KineticGpuDispatcher.extractFrustumPlanes matches JOML FrustumIntersection.testSphere (perspective + ortho)
        Matrix4f vp = new Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f)
                .rotateXYZ(0.3f, -0.8f, 0.1f);
        Matrix4f orthoVp = new Matrix4f().ortho(-32f, 32f, -16f, 16f, 0.5f, 128f);
        float[][] testSpheres = {
                { 0f, 0f, -10f, 1.0f },
                { 0f, 0f, 10f, 1.0f },
                { 20f, 5f, -30f, 2.0f },
                { -50f, -40f, -20f, 1.5f },
                { 5f, -3f, -12f, 0.5f },
                { 100f, 100f, -50f, 3.0f },
                { 0f, 0f, -300f, 5.0f },
                { 0f, 0f, -250f, 2.0f }
        };
        float[] planes = new float[24];
        for (Matrix4f testVp : new Matrix4f[]{ vp, orthoVp }) {
            FrustumIntersection jomlFrustum = new FrustumIntersection(testVp);
            KineticGpuDispatcher.extractFrustumPlanes(testVp, planes);
            for (float[] sp : testSpheres) {
                boolean expVis = jomlFrustum.testSphere(sp[0], sp[1], sp[2], sp[3]);
                boolean gotVis = true;
                for (int k = 0; k < 6; k++) {
                    int o = k * 4;
                    if (planes[o] * sp[0] + planes[o + 1] * sp[1] + planes[o + 2] * sp[2] + planes[o + 3] < -sp[3]) {
                        gotVis = false;
                        break;
                    }
                }
                check(gotVis == expVis, "Frustum plane mismatch for sphere (" + sp[0] + "," + sp[1] + "," + sp[2] + ",r=" + sp[3] + "): exp=" + expVis + " got=" + gotVis);
            }
        }

        // 18e. RenderPass kinetic CPU fallback expansion (rotating + scrolling + alpha=0 skip + stats + Iris IDs)
        KineticGroupData kd = new KineticGroupData();
        kd.beginWrite(3);
        // Rotating 90 deg around Y (offset=0, speed=90, renderSeconds=1.0) at (2, 3, 4), identity baseRot
        kd.writeRotating(2f, 3f, 4f, 0f, 0f, 0f, 1f, 0f, 127f, 0f, 0f, 90f, 0xFFFFFFFF, 0x0040_00E0, 0x000A0000);
        // Scrolling at (5, 6, 7), speed=(0.25, 0.5), offset=(0.1, 0.8), diff=(0.2, -0.3), scale=(2.0, 0.5), renderTicks=5.0
        kd.writeScrolling(5f, 6f, 7f, 0f, 0f, 0f, 1f, 0.25f, 0.5f, 0.1f, 0.8f, 0.2f, -0.3f, 2.0f, 0.5f, 0xFF80C0FF, 0x0010_0020, 0x00030007);
        // Alpha == 0 must be skipped
        kd.writeRotating(0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 0f, 0x00FFFFFF, 0, 0);
        kd.endWrite();

        final java.util.ArrayList<RenderPass.Part> capturedFallback = new java.util.ArrayList<>();
        RenderPass.Backend<String, List<RenderPass.Part>> rejectKineticBackend = new RenderPass.Backend<>() {
            @Override public List<RenderPass.Part> pack(List<RenderPass.Part> parts, int verts) { return new java.util.ArrayList<>(parts); }
            @Override public void draw(String key, List<RenderPass.Part> b, int v, RenderPass.Stats s) { capturedFallback.addAll(b); s.cpuDraws++; }
            @Override public void release(List<RenderPass.Part> b) {}
            @Override public boolean tryResidentKinetic(String key, List<RenderPass.KineticSubmission> items, boolean tn, RenderPass.Stats stats) { return false; }
        };
        RenderPass<String, List<RenderPass.Part>> kinPass = new RenderPass<>(Runnable::run, rejectKineticBackend, new Matrix4f(), false, true);
        kinPass.submitKinetic("mat", m, kd, new Matrix4f().identity(), null, 0f, 0f, 0f, 1.5f,
                5.0f, 1.0f, true, 0x00A0_0030, true, 0x000A0000, false, 64f);
        kinPass.stampLastIrisIds(17, 29, 41);
        RenderPass.Stats kinStats = kinPass.finish(1000);
        check(capturedFallback.size() == 2, "Kinetic CPU fallback expected 2 visible parts (alpha=0 skipped), got " + capturedFallback.size());
        check(kinStats.parts == 3 && kinStats.drawn == 2 && kinStats.culled == 1 && kinStats.vertices == 2L * m.vertexCount,
                "Kinetic CPU fallback stats mismatch: parts=" + kinStats.parts + " drawn=" + kinStats.drawn + " culled=" + kinStats.culled);
        // Check rotating part 0: point (1, 0.5, 0.5) rotated 90 deg around (2.5, 3.5, 4.5) -> (2.5, 3.5, 4.0)
        RenderPass.Part kp0 = capturedFallback.get(0);
        Matrix4f kp0Pose = new Matrix4f();
        kp0.copyPose(kp0Pose);
        org.joml.Vector3f rGot = kp0Pose.transformPosition(new org.joml.Vector3f(1f, 0.5f, 0.5f));
        check(Math.abs(rGot.x - 2.5f) < 1e-4f && Math.abs(rGot.y - 3.5f) < 1e-4f && Math.abs(rGot.z - 4.0f) < 1e-4f,
                "Kinetic CPU fallback rotating matrix mismatch: " + rGot);
        check(kp0.light == 0x00A0_00E0, "Kinetic CPU fallback light merge mismatch: 0x" + Integer.toHexString(kp0.light));
        check(kp0.irisEntityId == 17 && kp0.irisBlockEntityId == 29 && kp0.irisItemId == 41,
                "Kinetic CPU fallback Iris IDs mismatch");
        // Check scrolling part 1 UV offsets
        RenderPass.Part kp1 = capturedFallback.get(1);
        float expU = 0.2f + (1.35f - 1.0f) * 2.0f;
        float expV = -0.3f + (3.3f - 3.0f) * 0.5f;
        check(Math.abs(kp1.uOffset - expU) < 1e-4f && Math.abs(kp1.vOffset - expV) < 1e-4f,
                "Kinetic CPU fallback scrolling UV mismatch: got (" + kp1.uOffset + "," + kp1.vOffset + ") exp (" + expU + "," + expV + ")");
        check(kp1.overlay == 0x00030007, "Kinetic CPU fallback overlay mismatch");

        // Also verify GPU accepted path telemetry
        RenderPass.Backend<String, List<RenderPass.Part>> acceptKineticBackend = new RenderPass.Backend<>() {
            @Override public List<RenderPass.Part> pack(List<RenderPass.Part> parts, int verts) { return parts; }
            @Override public void draw(String key, List<RenderPass.Part> b, int v, RenderPass.Stats s) {}
            @Override public void release(List<RenderPass.Part> b) {}
            @Override public boolean tryResidentKinetic(String key, List<RenderPass.KineticSubmission> items, boolean tn, RenderPass.Stats stats) { stats.gpuDraws++; return true; }
        };
        RenderPass<String, List<RenderPass.Part>> kinGpuPass = new RenderPass<>(Runnable::run, acceptKineticBackend, new Matrix4f(), false, true);
        kinGpuPass.submitKinetic("mat", m, kd, new Matrix4f().identity(), null, 0f, 0f, 0f, 1.5f,
                5.0f, 1.0f, true, 0, true, 0x000A0000, false, 64f);
        RenderPass.Stats kinGpuStats = kinGpuPass.finish(1000);
        check(kinGpuStats.parts == 3 && kinGpuStats.drawn == 3 && kinGpuStats.vertices == 3L * m.vertexCount && kinGpuStats.gpuDraws == 1,
                "Kinetic GPU accepted telemetry mismatch");

        // 18f. Tangyuan 0.25.1: Guard KineticGpuDispatcher compute shader against GLSL 430 reserved keywords
        String computeSrc = KineticGpuDispatcher.computeSource();
        java.util.regex.Pattern reservedAssign = java.util.regex.Pattern.compile(
                "\\b(packed|shared|common|partition|active|resource|output|input|filter|sizeof|cast|namespace|using)\\s*=");
        java.util.regex.Matcher resM = reservedAssign.matcher(computeSrc);
        check(!resM.find(), "KineticGpuDispatcher COMPUTE_SRC uses GLSL reserved keyword as variable: " + (resM.find(0) ? resM.group(1) : ""));
        check(!java.util.regex.Pattern.compile("\\buvec4\\s+packed\\b").matcher(computeSrc).find(),
                "KineticGpuDispatcher COMPUTE_SRC must not declare 'uvec4 packed'");
        check(computeSrc.contains("uvec4 packedData = src[base + 4u];"),
                "KineticGpuDispatcher COMPUTE_SRC must use packedData");

        // 19. Tangyuan 0.26.2 (API 1.3): Generic BlockEntitySkipFilter hook
        final int[] skipCalls = { 0 };
        tangyuan.api.BlockEntitySkipFilter throwingFilter = (be, isShadow) -> {
            skipCalls[0]++;
            throw new RuntimeException("filter boom");
        };
        tangyuan.api.BlockEntitySkipFilter trueFilter = (be, isShadow) -> {
            skipCalls[0]++;
            return true;
        };
        try {
            tangyuan.api.TangyuanEngine.registerBlockEntitySkipFilter(throwingFilter);
            tangyuan.api.TangyuanEngine.registerBlockEntitySkipFilter(throwingFilter); // dedupe check
            tangyuan.api.TangyuanEngine.registerBlockEntitySkipFilter(trueFilter);
            check(tangyuan.api.TangyuanEngine.shouldSkipBlockEntity(null),
                    "trueFilter must still run after throwingFilter exception isolation");
            check(skipCalls[0] == 2, "Duplicate filter must be deduped (expected 2 calls, got " + skipCalls[0] + ")");
            check(tangyuan.api.TangyuanEngine.unregisterBlockEntitySkipFilter(trueFilter), "unregister trueFilter must return true");
            check(!tangyuan.api.TangyuanEngine.unregisterBlockEntitySkipFilter(trueFilter), "double unregister must return false");
            check(!tangyuan.api.TangyuanEngine.shouldSkipBlockEntity(null), "Only throwingFilter remains -> must return false");
        } finally {
            tangyuan.api.TangyuanEngine.unregisterBlockEntitySkipFilter(throwingFilter);
            tangyuan.api.TangyuanEngine.unregisterBlockEntitySkipFilter(trueFilter);
        }

        System.out.println("IrisShaderCheck: BSL v10.0, Complementary r5.6.1, Bliss v2.1.2, Photon v1.4 (rigid + rigged + shadow + glint + particle), FallbackShader, gl_VertexID reject, per-instance iris_Entity IDs, 0.20.0 dynamic uniforms, 0.22.0 OPAQUE grouping, 0.23.0 greedy continuation + ShadowCuller, 0.23.3/0.23.4 invariant gl_Position, 0.23.7 opaque entity RT guard, 0.23.8 RenderedBuffer release guard, 0.23.9 Photon compatibility, 0.24.0 vertex color + UV scroll + onShadowPassBegin, and 0.25.0 smooth vertex lightmap + GPU kinetic group passed");
    }
}
