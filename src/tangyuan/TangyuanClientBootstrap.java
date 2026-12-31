package tangyuan;

import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import tangyuan.api.TangyuanEngine;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.IrisResidentBackend;
import tangyuan.gl.ParticleGpuPipeline;
import tangyuan.gl.ShadowCuller;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.BakedModelPipeline;
import tangyuan.vanilla.BannerSnapshotCache;
import tangyuan.vanilla.VanillaColdCache;
import tangyuan.vanilla.VanillaModelPipeline;

/**
 * Client-only bootstrap isolated from {@link Tangyuan} so dedicated servers never load
 * client rendering classes or Embeddium integration code.
 */
final class TangyuanClientBootstrap {
    private TangyuanClientBootstrap() {
    }

    static void init() {
        VanillaColdCache.connect();
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, Settings.SPEC);
        var modBus = FMLJavaModLoadingContext.get().getModEventBus();
        modBus.addListener((ModConfigEvent.Loading e) -> {
            if (e.getConfig().getSpec() == Settings.SPEC) {
                syncAllFromConfig();
            }
        });
        modBus.addListener((ModConfigEvent.Reloading e) -> {
            if (e.getConfig().getSpec() == Settings.SPEC) {
                syncAllFromConfig();
            }
        });
        modBus.addListener((FMLClientSetupEvent e) -> {
            if (ModList.get().isLoaded("embeddium")) {
                try {
                    tangyuan.gui.EmbeddiumSettingsIntegration.register();
                } catch (Throwable t) {
                    Tangyuan.LOG.warn("[Tangyuan] Failed to register Embeddium video settings integration", t);
                }
            }
        });
    }

    static void syncAllFromConfig() {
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
        TangyuanEngine.dispatchConfigSync();
    }
}
