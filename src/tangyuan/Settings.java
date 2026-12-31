package tangyuan;

import net.minecraftforge.common.ForgeConfigSpec;

public final class Settings {
    public enum Backend { AUTO, CPU_BATCH, GPU_RESIDENT }
    public enum VanillaMode { OFF, PILOT, VANILLA, ALL }
    public static final ForgeConfigSpec.EnumValue<Backend> BACKEND;
    public static final ForgeConfigSpec.EnumValue<VanillaMode> VANILLA_MODE;
    public static final ForgeConfigSpec.BooleanValue ARMOR_STAND_CACHE;
    public static final ForgeConfigSpec.BooleanValue BANNER_CACHE;
    public static final ForgeConfigSpec.BooleanValue BAKED_MODEL_ENABLED;
    public static final ForgeConfigSpec.BooleanValue HUD_ENABLED;
    public static final ForgeConfigSpec.IntValue RESIDENT_MIB, SOFT_MS;
    public static final ForgeConfigSpec.BooleanValue HIZ_OCCLUSION;
    public static final ForgeConfigSpec.BooleanValue HIZ_ASYNC_ENTITY_CULL;
    public static final ForgeConfigSpec.BooleanValue PARTICLE_GPU;
    public static final ForgeConfigSpec.BooleanValue SHADER_PARTICLE_GPU;
    public static final ForgeConfigSpec.BooleanValue SHADER_INSTANCING;
    public static final ForgeConfigSpec.BooleanValue SHADER_SHADOW_INSTANCING;
    public static final ForgeConfigSpec.BooleanValue SHADER_FAST_BIND;
    public static final ForgeConfigSpec.BooleanValue SHADER_HIZ_OCCLUSION;
    public static final ForgeConfigSpec.BooleanValue SHADOW_CULL;
    public static final ForgeConfigSpec.IntValue SHADOW_ENTITY_MAX_DIST;
    public static final ForgeConfigSpec SPEC;
    public static final ForgeConfigSpec.BooleanValue ENABLED;
    public static final ForgeConfigSpec.IntValue WORKER_THREADS;
    public static final ForgeConfigSpec.BooleanValue FRUSTUM_CULL;
    public static final ForgeConfigSpec.IntValue WAIT_TIMEOUT_MS;
    public static final ForgeConfigSpec.BooleanValue LOG_STATS;
    public static final ForgeConfigSpec.IntValue STATS_INTERVAL_SECONDS;

    public static final ForgeConfigSpec.IntValue MESH_MIB, VBO_MIB;
    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        b.comment("Core Tangyuan batch & worker pipeline settings.").push("batch");
        ENABLED = b.comment("Master switch for Tangyuan GPU rendering pipelines. Disable to fall back to vanilla rendering.")
                .define("enabled", true);
        WORKER_THREADS = b.comment("Worker thread count used to transform and merge batched geometry. Requires restart to change.")
                .defineInRange("workerThreads", 4, 1, 8);
        FRUSTUM_CULL = b.comment("Cull parts whose bounding sphere is outside the camera frustum on worker threads.")
                .define("frustumCull", true);
        WAIT_TIMEOUT_MS = b.comment("Max milliseconds the render thread waits for workers before rebuilding missing batches on the render thread.")
                .defineInRange("waitTimeoutMs", 25, 1, 200);
        LOG_STATS = b.comment("Log periodic pipeline statistics to latest.log (for diagnostics; disabled by default).")
                .define("logStats", false);
        STATS_INTERVAL_SECONDS = b.comment("Statistics log interval in seconds.")
                .defineInRange("statsIntervalSeconds", 10, 1, 600);
        MESH_MIB = b.comment("Budget for cached CPU vertex payloads (MiB).").defineInRange("meshMiB",64,0,1024);
        VBO_MIB = b.comment("Retained VBO capacity after submission (MiB).").defineInRange("vboMiB",32,0,1024);
        b.pop();
        b.push("renderer");
        BACKEND=b.comment("AUTO uses resident geometry when supported. CPU_BATCH keeps the legacy backend.")
            .defineEnum("backend",Backend.AUTO);
        RESIDENT_MIB=b.comment("GPU geometry arena size in MiB. Zero disables residency.").defineInRange("residentMiB",32,0,512);
        SOFT_MS=b.comment("CPU path wait budget in ms. 0 uses batch.waitTimeoutMs.").defineInRange("softWaitMs",2,0,200);
        HIZ_OCCLUSION=b.comment("Enable GPU Hi-Z occlusion culling (OpenGL 4.3 compute shader) for rigid instanced draws.")
            .define("hizOcclusion",true);
        HIZ_ASYNC_ENTITY_CULL=b.comment("Enable single-dispatch async GPU Hi-Z occlusion culling for entities, block entities, and world boxes.")
            .define("hizAsyncEntityCull",true);
        PARTICLE_GPU=b.comment("Enable hardware-instanced GL 4.3 GPU billboard particle pipeline.")
            .define("particleGpuPipeline",true);
        SHADER_PARTICLE_GPU=b.comment("Enable hardware-instanced GPU billboard particles under Oculus/Iris shaderpacks (gbuffers_textured).")
            .define("shaderParticleGpu",true);
        SHADER_INSTANCING=b.comment("Enable Oculus/Iris shaderpack GPU instancing (IrisResidentBackend) in Main G-Buffer pass.")
            .define("shaderInstancing",true);
        SHADER_SHADOW_INSTANCING=b.comment("Enable Oculus/Iris Shadow Pass GPU instancing & ArmorStand snapshot replay.")
            .define("shaderShadowInstancing",true);
        SHADER_FAST_BIND=b.comment("Enable ExtendedShader resident state retention (Iris Fast-Bind) across consecutive materials in a flush.")
            .define("shaderFastBind",true);
        SHADER_HIZ_OCCLUSION=b.comment("Enable GPU Hi-Z occlusion culling under Oculus/Iris shaderpacks using G-Buffer opaque depth (Main Pass only; Shadow Pass never culled).")
            .define("shaderHiZOcclusion",true);
        SHADOW_CULL=b.comment("Enable smart Shadow Pass culling for tiny underwater entities and distant entities/block entities under Oculus/Iris shaderpacks.")
            .define("shadowPassSmartCull",true);
        SHADOW_ENTITY_MAX_DIST=b.comment("Max Shadow Pass render distance in blocks for standard entities and block entities (large entities >=2.2m get 2x; tiny <0.65m get 0.5x capped at 24m).")
            .defineInRange("shadowEntityMaxDistance",48,16,256);
        b.pop();
        b.comment("General entity GPU pipeline for vanilla ModelPart adapters.").push("entity");
        VANILLA_MODE = b.comment("OFF disables; PILOT enables ArmorStand & Banner; VANILLA enables all minecraft: entities & block entities; ALL also enables safe mod ModelPart entities & block entities.")
                .defineEnum("vanillaModelMode", VanillaMode.ALL);
        ARMOR_STAND_CACHE = b.comment("Enable self-validating entity-local render snapshot cache for static ArmorStands.")
                .define("armorStandSnapshotCache", true);
        BANNER_CACHE = b.comment("Enable self-validating per-banner render snapshot cache with exact wind sway and per-tick light cache.")
                .define("bannerSnapshotCache", true);
        BAKED_MODEL_ENABLED = b.comment("Enable GPU instanced pipeline for static SimpleBakedModel items and block models (ItemEntity, ItemFrame, held items, shelves, etc.).")
                .define("bakedModelEnabled", true);
        b.pop();
        b.comment("Universal 2D HUD GPU batch pipeline active during ForgeGui.render().").push("hud");
        HUD_ENABLED = b.comment("Enable the 2D HUD GPU batch pipeline for blits, fills, gradients, and coalesced text flushes.")
                .define("enabled", true);
        b.pop();
        SPEC = b.build();
    }

    private Settings() {
    }

    public static boolean enabled() {
        try { return ENABLED.get(); } catch (Throwable t) { return false; }
    }

    public static int workerThreads() {
        try { return WORKER_THREADS.get(); } catch (Throwable t) { return 4; }
    }

    public static boolean frustumCull() {
        try { return FRUSTUM_CULL.get(); } catch (Throwable t) { return true; }
    }

    public static int waitTimeoutMs() {
        try { return WAIT_TIMEOUT_MS.get(); } catch (Throwable t) { return 25; }
    }

    public static boolean logStats() {
        try { return LOG_STATS.get(); } catch (Throwable t) { return false; }
    }

    public static int statsIntervalSeconds() {
        try { return STATS_INTERVAL_SECONDS.get(); } catch (Throwable t) { return 10; }
    }

    public static VanillaMode vanillaMode() {
        try { return VANILLA_MODE.get(); } catch (Throwable t) { return VanillaMode.OFF; }
    }

    public static boolean armorStandSnapshotCacheEnabled() {
        try { return ARMOR_STAND_CACHE.get(); } catch (Throwable t) { return true; }
    }

    public static boolean bannerSnapshotCacheEnabled() {
        try { return BANNER_CACHE.get(); } catch (Throwable t) { return true; }
    }

    public static boolean bakedModelEnabled() {
        try { return BAKED_MODEL_ENABLED.get(); } catch (Throwable t) { return false; }
    }

    public static boolean hudEnabled() {
        try { return HUD_ENABLED.get(); } catch (Throwable t) { return false; }
    }

    public static boolean hizOcclusionEnabled() {
        try { return HIZ_OCCLUSION.get(); } catch (Throwable t) { return true; }
    }

    public static boolean hizAsyncEntityCullEnabled() {
        try { return HIZ_ASYNC_ENTITY_CULL.get(); } catch (Throwable t) { return true; }
    }

    public static boolean particleGpuEnabled() {
        try { return PARTICLE_GPU.get(); } catch (Throwable t) { return false; }
    }

    public static boolean shaderParticleGpuEnabled() {
        try { return SHADER_PARTICLE_GPU.get(); } catch (Throwable t) { return true; }
    }

    public static boolean shaderInstancingEnabled() {
        try { return SHADER_INSTANCING.get(); } catch (Throwable t) { return true; }
    }

    public static boolean shaderShadowInstancingEnabled() {
        try { return SHADER_SHADOW_INSTANCING.get(); } catch (Throwable t) { return true; }
    }

    public static boolean shaderFastBindEnabled() {
        try { return SHADER_FAST_BIND.get(); } catch (Throwable t) { return true; }
    }

    public static boolean shaderHiZOcclusionEnabled() {
        try { return SHADER_HIZ_OCCLUSION.get(); } catch (Throwable t) { return true; }
    }

    public static boolean shadowCullEnabled() {
        try { return SHADOW_CULL.get(); } catch (Throwable t) { return true; }
    }

    public static int shadowEntityMaxDist() {
        try { return SHADOW_ENTITY_MAX_DIST.get(); } catch (Throwable t) { return 48; }
    }
}

