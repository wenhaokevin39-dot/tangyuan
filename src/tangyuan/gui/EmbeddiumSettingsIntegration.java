package tangyuan.gui;

import com.google.common.collect.ImmutableList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import me.jellysquid.mods.sodium.client.gui.options.OptionGroup;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpact;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpl;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;
import me.jellysquid.mods.sodium.client.gui.options.control.CyclingControl;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;
import net.minecraft.network.chat.Component;
import org.embeddedt.embeddium.api.OptionGUIConstructionEvent;
import org.embeddedt.embeddium.client.gui.options.OptionIdentifier;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.TangyuanEngine;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.IrisResidentBackend;
import tangyuan.gl.ParticleGpuPipeline;
import tangyuan.gl.ShadowCuller;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.BakedModelPipeline;
import tangyuan.vanilla.BannerSnapshotCache;
import tangyuan.vanilla.VanillaModelPipeline;

/**
 * Native Embeddium 0.3.31 Video Settings GUI integration for Tangyuan.
 *
 * <p>Loaded strictly via soft-dependency guard in {@link Tangyuan} when Embeddium is present.
 * Exposes 2 pages under the {@code tangyuan} sidebar section with live parent-child enable
 * predicates and bidirectional runtime/TOML config synchronization.
 */
public final class EmbeddiumSettingsIntegration {
    private static final String MOD_ID = "tangyuan";
    private static final int SHADOW_DIST_MIN = 16;
    private static final int SHADOW_DIST_MAX = 256;
    private static final int SHADOW_DIST_STEP = 8;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static final OptionStorage<Void> STORAGE = new TangyuanOptionStorage();

    private EmbeddiumSettingsIntegration() {
    }

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        OptionGUIConstructionEvent.BUS.addListener(EmbeddiumSettingsIntegration::onConstruct);
        Tangyuan.LOG.info("[Tangyuan] Registered Embeddium video settings integration");
    }

    private static void onConstruct(OptionGUIConstructionEvent event) {
        for (OptionPage page : buildPages()) {
            event.addPage(page);
        }
    }

    public static List<OptionPage> buildPages() {
        syncAllRuntimeConfigs();

        // ---- Page 1: Pipeline ----
        boolean gpuUnsupported = GlCapabilitiesGuard.isUnsupported();
        OptionImpl<Void, Boolean> enabledOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "enabled", Boolean.class))
                .setName(tr("tangyuan.options.enabled.name"))
                .setTooltip(gpuUnsupported
                        ? Component.m_237110_("tangyuan.options.enabled.unsupported_tooltip", GlCapabilitiesGuard.detectedVersionOrUnknown())
                        : tr("tangyuan.options.enabled.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported())
                .setBinding(
                        (s, v) -> {
                            try {
                                Settings.ENABLED.set(v);
                            } catch (Throwable ignored) {
                            }
                        },
                        s -> Settings.enabled()
                )
                .build();

        OptionImpl<Void, Settings.Backend> backendOpt = OptionImpl.createBuilder(Settings.Backend.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "backend", Settings.Backend.class))
                .setName(tr("tangyuan.options.backend.name"))
                .setTooltip(tr("tangyuan.options.backend.tooltip"))
                .setControl(opt -> new CyclingControl<>(opt, Settings.Backend.class, new Component[] {
                        tr("tangyuan.options.backend.auto"),
                        tr("tangyuan.options.backend.cpu_batch"),
                        tr("tangyuan.options.backend.gpu_resident")
                }))
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> {
                            try {
                                Settings.BACKEND.set(v);
                            } catch (Throwable ignored) {
                            }
                        },
                        s -> safeBackend()
                )
                .build();

        OptionImpl<Void, Settings.VanillaMode> vanillaModeOpt = OptionImpl.createBuilder(Settings.VanillaMode.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "vanilla_mode", Settings.VanillaMode.class))
                .setName(tr("tangyuan.options.vanilla_mode.name"))
                .setTooltip(tr("tangyuan.options.vanilla_mode.tooltip"))
                .setControl(opt -> new CyclingControl<>(opt, Settings.VanillaMode.class, new Component[] {
                        tr("tangyuan.options.vanilla_mode.off"),
                        tr("tangyuan.options.vanilla_mode.pilot"),
                        tr("tangyuan.options.vanilla_mode.vanilla"),
                        tr("tangyuan.options.vanilla_mode.all")
                }))
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> VanillaModelPipeline.setRuntimeMode(v),
                        s -> VanillaModelPipeline.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionGroup coreGroup = OptionGroup.createBuilder()
                .setId(OptionIdentifier.create(MOD_ID, "core"))
                .add(enabledOpt)
                .add(backendOpt)
                .add(vanillaModeOpt)
                .build();

        OptionImpl<Void, Boolean> bakedModelOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "baked_model", Boolean.class))
                .setName(tr("tangyuan.options.baked_model.name"))
                .setTooltip(tr("tangyuan.options.baked_model.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> BakedModelPipeline.setRuntimeEnabled(v),
                        s -> BakedModelPipeline.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionImpl<Void, Boolean> armorStandCacheOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "armor_stand_cache", Boolean.class))
                .setName(tr("tangyuan.options.armor_stand_cache.name"))
                .setTooltip(tr("tangyuan.options.armor_stand_cache.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && vanillaModeOpt.getValue() != Settings.VanillaMode.OFF)
                .setBinding(
                        (s, v) -> ArmorStandSnapshotCache.setRuntimeEnabled(v),
                        s -> ArmorStandSnapshotCache.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionImpl<Void, Boolean> bannerCacheOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "banner_cache", Boolean.class))
                .setName(tr("tangyuan.options.banner_cache.name"))
                .setTooltip(tr("tangyuan.options.banner_cache.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.LOW)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && vanillaModeOpt.getValue() != Settings.VanillaMode.OFF)
                .setBinding(
                        (s, v) -> BannerSnapshotCache.setRuntimeEnabled(v),
                        s -> BannerSnapshotCache.syncFromConfigIfNotOverridden()
                )
                .build();

        boolean particleYielded = ParticleGpuPipeline.isYieldedToAsyncParticles();
        OptionImpl<Void, Boolean> particleGpuOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "particle_gpu", Boolean.class))
                .setName(tr("tangyuan.options.particle_gpu.name"))
                .setTooltip(particleYielded
                        ? tr("tangyuan.options.particle_gpu.yielded_tooltip")
                        : tr("tangyuan.options.particle_gpu.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && !ParticleGpuPipeline.isYieldedToAsyncParticles() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> ParticleGpuPipeline.setRuntimeEnabled(v),
                        s -> ParticleGpuPipeline.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionImpl<Void, Boolean> hudBatchOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "hud_batch", Boolean.class))
                .setName(tr("tangyuan.options.hud_batch.name"))
                .setTooltip(tr("tangyuan.options.hud_batch.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> HudBatchPipeline.setRuntimeEnabled(v),
                        s -> HudBatchPipeline.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionGroup sceneGroup = OptionGroup.createBuilder()
                .setId(OptionIdentifier.create(MOD_ID, "scene"))
                .add(bakedModelOpt)
                .add(armorStandCacheOpt)
                .add(bannerCacheOpt)
                .add(particleGpuOpt)
                .add(hudBatchOpt)
                .build();

        OptionImpl<Void, Boolean> hizOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "hiz_occlusion", Boolean.class))
                .setName(tr("tangyuan.options.hiz_occlusion.name"))
                .setTooltip(tr("tangyuan.options.hiz_occlusion.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> HiZPyramid.setRuntimeEnabled(v),
                        s -> HiZPyramid.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionImpl<Void, Boolean> hizAsyncOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "hiz_async_entity_cull", Boolean.class))
                .setName(tr("tangyuan.options.hiz_async_entity_cull.name"))
                .setTooltip(tr("tangyuan.options.hiz_async_entity_cull.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && isTrue(hizOpt))
                .setBinding(
                        (s, v) -> HiZVisibility.setRuntimeEnabled(v),
                        s -> HiZVisibility.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionImpl<Void, Boolean> frustumCullOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "frustum_cull", Boolean.class))
                .setName(tr("tangyuan.options.frustum_cull.name"))
                .setTooltip(tr("tangyuan.options.frustum_cull.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> {
                            try {
                                Settings.FRUSTUM_CULL.set(v);
                            } catch (Throwable ignored) {
                            }
                        },
                        s -> Settings.frustumCull()
                )
                .build();

        OptionGroup cullingGroup = OptionGroup.createBuilder()
                .setId(OptionIdentifier.create(MOD_ID, "culling"))
                .add(hizOpt)
                .add(hizAsyncOpt)
                .add(frustumCullOpt)
                .build();

        OptionPage pipelinePage = new OptionPage(
                OptionIdentifier.create(MOD_ID, "pipeline"),
                tr("tangyuan.options.page.pipeline"),
                ImmutableList.of(coreGroup, sceneGroup, cullingGroup)
        );

        // ---- Page 2: Shaders ----
        OptionImpl<Void, Boolean> shaderInstancingOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shader_instancing", Boolean.class))
                .setName(tr("tangyuan.options.shader_instancing.name"))
                .setTooltip(tr("tangyuan.options.shader_instancing.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> IrisResidentBackend.setRuntimeEnabled(v),
                        s -> IrisResidentBackend.syncFromConfigIfNotOverridden()
                )
                .build();

        OptionImpl<Void, Boolean> shaderShadowInstancingOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shader_shadow_instancing", Boolean.class))
                .setName(tr("tangyuan.options.shader_shadow_instancing.name"))
                .setTooltip(tr("tangyuan.options.shader_shadow_instancing.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && isTrue(shaderInstancingOpt))
                .setBinding(
                        (s, v) -> IrisResidentBackend.setRuntimeShadowEnabled(v),
                        s -> {
                            IrisResidentBackend.syncFromConfigIfNotOverridden();
                            return IrisResidentBackend.isShadowPassConfigured();
                        }
                )
                .build();

        OptionImpl<Void, Boolean> shaderFastBindOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shader_fast_bind", Boolean.class))
                .setName(tr("tangyuan.options.shader_fast_bind.name"))
                .setTooltip(tr("tangyuan.options.shader_fast_bind.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && isTrue(shaderInstancingOpt))
                .setBinding(
                        (s, v) -> IrisResidentBackend.setRuntimeFastBindEnabled(v),
                        s -> {
                            IrisResidentBackend.syncFromConfigIfNotOverridden();
                            return IrisResidentBackend.isFastBindConfigured();
                        }
                )
                .build();

        OptionImpl<Void, Boolean> shaderParticleGpuOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shader_particle_gpu", Boolean.class))
                .setName(tr("tangyuan.options.shader_particle_gpu.name"))
                .setTooltip(tr("tangyuan.options.shader_particle_gpu.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.MEDIUM)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && !ParticleGpuPipeline.isYieldedToAsyncParticles() && isTrue(enabledOpt) && isTrue(particleGpuOpt))
                .setBinding(
                        (s, v) -> ParticleGpuPipeline.setRuntimeShaderEnabled(v),
                        s -> {
                            ParticleGpuPipeline.syncFromConfigIfNotOverridden();
                            return ParticleGpuPipeline.isShaderParticleConfigured();
                        }
                )
                .build();

        OptionImpl<Void, Boolean> shaderHiZOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shader_hiz_occlusion", Boolean.class))
                .setName(tr("tangyuan.options.shader_hiz_occlusion.name"))
                .setTooltip(tr("tangyuan.options.shader_hiz_occlusion.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && isTrue(hizOpt))
                .setBinding(
                        (s, v) -> HiZPyramid.setRuntimeShaderEnabled(v),
                        s -> {
                            HiZPyramid.syncFromConfigIfNotOverridden();
                            return HiZPyramid.isShaderHiZConfigured();
                        }
                )
                .build();

        OptionGroup shaderPipelineGroup = OptionGroup.createBuilder()
                .setId(OptionIdentifier.create(MOD_ID, "shader_pipeline"))
                .add(shaderInstancingOpt)
                .add(shaderShadowInstancingOpt)
                .add(shaderFastBindOpt)
                .add(shaderParticleGpuOpt)
                .add(shaderHiZOpt)
                .build();

        OptionImpl<Void, Boolean> shadowCullOpt = OptionImpl.createBuilder(Boolean.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shadow_cull", Boolean.class))
                .setName(tr("tangyuan.options.shadow_cull.name"))
                .setTooltip(tr("tangyuan.options.shadow_cull.tooltip"))
                .setControl(TickBoxControl::new)
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt))
                .setBinding(
                        (s, v) -> ShadowCuller.setRuntimeEnabled(v),
                        s -> {
                            ShadowCuller.syncFromConfigIfNotOverridden();
                            return ShadowCuller.isEnabled();
                        }
                )
                .build();

        OptionImpl<Void, Integer> shadowEntityMaxDistOpt = OptionImpl.createBuilder(Integer.class, STORAGE)
                .setId(OptionIdentifier.create(MOD_ID, "shadow_entity_max_dist", Integer.class))
                .setName(tr("tangyuan.options.shadow_entity_max_dist.name"))
                .setTooltip(tr("tangyuan.options.shadow_entity_max_dist.tooltip"))
                .setControl(opt -> new SliderControl(
                        opt,
                        SHADOW_DIST_MIN,
                        SHADOW_DIST_MAX,
                        SHADOW_DIST_STEP,
                        v -> Component.m_237110_("tangyuan.options.unit.blocks", v)
                ))
                .setImpact(OptionImpact.HIGH)
                .setEnabledPredicate(() -> !GlCapabilitiesGuard.isUnsupported() && isTrue(enabledOpt) && isTrue(shadowCullOpt))
                .setBinding(
                        (s, v) -> ShadowCuller.setRuntimeMaxDist(v),
                        s -> {
                            ShadowCuller.syncFromConfigIfNotOverridden();
                            return clampStep8(ShadowCuller.maxDist());
                        }
                )
                .build();

        OptionGroup shadowCullGroup = OptionGroup.createBuilder()
                .setId(OptionIdentifier.create(MOD_ID, "shader_shadow_cull"))
                .add(shadowCullOpt)
                .add(shadowEntityMaxDistOpt)
                .build();

        OptionPage shadersPage = new OptionPage(
                OptionIdentifier.create(MOD_ID, "shaders"),
                tr("tangyuan.options.page.shaders"),
                ImmutableList.of(shaderPipelineGroup, shadowCullGroup)
        );

        return List.of(pipelinePage, shadersPage);
    }

    public static int clampStep8(int raw) {
        int c = Math.max(SHADOW_DIST_MIN, Math.min(SHADOW_DIST_MAX, raw));
        return SHADOW_DIST_MIN + Math.round((c - SHADOW_DIST_MIN) / (float) SHADOW_DIST_STEP) * SHADOW_DIST_STEP;
    }

    private static void syncAllRuntimeConfigs() {
        VanillaModelPipeline.syncFromConfigIfNotOverridden();
        ArmorStandSnapshotCache.syncFromConfigIfNotOverridden();
        BannerSnapshotCache.syncFromConfigIfNotOverridden();
        BakedModelPipeline.syncFromConfigIfNotOverridden();
        HudBatchPipeline.syncFromConfigIfNotOverridden();
        HiZPyramid.syncFromConfigIfNotOverridden();
        HiZVisibility.syncFromConfigIfNotOverridden();
        ParticleGpuPipeline.syncFromConfigIfNotOverridden();
        IrisResidentBackend.syncFromConfigIfNotOverridden();
        ShadowCuller.syncFromConfigIfNotOverridden();
    }

    private static Settings.Backend safeBackend() {
        try {
            return Settings.BACKEND.get();
        } catch (Throwable t) {
            return Settings.Backend.AUTO;
        }
    }

    private static boolean isTrue(OptionImpl<Void, Boolean> opt) {
        return Boolean.TRUE.equals(opt.getValue());
    }

    private static Component tr(String key) {
        return Component.m_237115_(key);
    }

    private static final class TangyuanOptionStorage implements OptionStorage<Void> {
        @Override
        public Void getData() {
            return null;
        }

        @Override
        public void save() {
            try {
                if (Settings.SPEC.isLoaded()) {
                    Settings.SPEC.save();
                }
            } catch (Throwable t) {
                Tangyuan.LOG.warn("[Tangyuan] Failed to save tangyuan-client.toml from Embeddium settings", t);
            }
            TangyuanEngine.dispatchConfigSync();
        }
    }
}
