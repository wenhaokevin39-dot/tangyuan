package tangyuan.mixin;

import java.io.InputStream;
import java.util.List;
import java.util.Set;
import net.minecraftforge.fml.loading.LoadingModList;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

/** Gates each optional integration mixin by exact target class presence. */
public final class TangyuanMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOG = LogManager.getLogger("Tangyuan");

    private static final String MOONCAKE_PROBES = "mooncake/Probes";
    private static final String OCULUS_BUFFER_SOURCE =
            "net/irisshaders/batchedentityrendering/impl/FullyBufferedMultiBufferSource";
    private static final String OCULUS_SHADOW_RENDERER =
            "net/irisshaders/iris/shadows/ShadowRenderer";
    private static final String ASYNC_PARTICLES_MARKER =
            "forge/fun/qu_an/minecraft/asyncparticles/client/mixin/forge/core/particle/render/MixinParticleEngine_Render";

    private static volatile boolean asyncParticlesPresent;

    private boolean mooncakeTargetPresent;
    private boolean oculusBufferTargetPresent;
    private boolean oculusShadowTargetPresent;

    public static boolean isAsyncParticlesPresent() {
        return asyncParticlesPresent;
    }

    private static boolean hasMod(String modId) {
        try {
            LoadingModList list = LoadingModList.get();
            return list != null && list.getModFileById(modId) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasClass(String internalName) {
        String resource = internalName + ".class";
        try (InputStream in = MixinService.getService().getResourceAsStream(resource)) {
            if (in != null) return true;
        } catch (Throwable ignored) {
        }
        try {
            ClassLoader cl = TangyuanMixinPlugin.class.getClassLoader();
            if (cl != null && cl.getResource(resource) != null) return true;
            ClassLoader tccl = Thread.currentThread().getContextClassLoader();
            return tccl != null && tccl.getResource(resource) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onLoad(String mixinPackage) {
        mooncakeTargetPresent = hasClass(MOONCAKE_PROBES);
        oculusBufferTargetPresent = hasClass(OCULUS_BUFFER_SOURCE);
        oculusShadowTargetPresent = hasClass(OCULUS_SHADOW_RENDERER);
        asyncParticlesPresent = hasMod("asyncparticles") || hasClass(ASYNC_PARTICLES_MARKER);
        if (asyncParticlesPresent) {
            LOG.info("[Tangyuan] Detected AsyncParticles; yielding particle GPU pipeline to AsyncParticles (all other Tangyuan pipelines remain active).");
        }
        if (hasMod("acceleratedrendering")) {
            LOG.warn("[Tangyuan] Detected Accelerated Rendering (acceleratedrendering), which conflicts with Tangyuan's entity/item rendering pipelines. Please remove Accelerated Rendering when using Tangyuan.");
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        int dot = mixinClassName.lastIndexOf('.');
        String simple = dot >= 0 ? mixinClassName.substring(dot + 1) : mixinClassName;
        return switch (simple) {
            case "MooncakeWindowMixin" -> mooncakeTargetPresent;
            case "OculusBufferSourceMixin" -> oculusBufferTargetPresent;
            case "OculusShadowRendererMixin" -> oculusShadowTargetPresent;
            case "ParticleEngineMixin", "ParticleLightCacheMixin" -> !asyncParticlesPresent;
            default -> true;
        };
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
