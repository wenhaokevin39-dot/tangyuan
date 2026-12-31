package tangyuan;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import tangyuan.api.TangyuanEngine;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.ResourceBudget;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.ParticleGpuPipeline;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.vanilla.BakedModelPipeline;
import tangyuan.vanilla.VanillaColdCache;
import tangyuan.vanilla.VanillaModelPipeline;
import tangyuan.world.TangyuanSession;
import java.util.List;

@Mod.EventBusSubscriber(modid="tangyuan",value=Dist.CLIENT)
public final class ClientResources {
    /** Call between render passes on the render thread only. */
    public static List<ResourceBudget> budgets(){
        RenderSystem.assertOnRenderThread();
        return EntityPipeline.budgets();
    }
    private static void reset(){
        if(!RenderSystem.isOnRenderThread()){
            RenderSystem.recordRenderCall(ClientResources::reset);
            return;
        }
        EntityPipeline.reset();
        ParticleGpuPipeline.close();
        HiZVisibility.close();
        HiZPyramid.close();
        TangyuanWorldContext.onReset();
        HudBatchPipeline.onReset();
        BakedModelPipeline.onReset();
        VanillaModelPipeline.onReset();
        VanillaColdCache.reset();
        TangyuanEngine.dispatchResourceReset();
        TangyuanSession.disableIfActive();
    }
    @SubscribeEvent
    public static void login(ClientPlayerNetworkEvent.LoggingIn e){
        if (RenderSystem.isOnRenderThread()) {
            GlCapabilitiesGuard.probeOnRenderThread();
            GlCapabilitiesGuard.maybeNotifyPlayerInChat();
        } else {
            RenderSystem.recordRenderCall(() -> {
                GlCapabilitiesGuard.probeOnRenderThread();
                GlCapabilitiesGuard.maybeNotifyPlayerInChat();
            });
        }
    }
    @SubscribeEvent
    public static void logout(ClientPlayerNetworkEvent.LoggingOut e){reset();}

    @Mod.EventBusSubscriber(modid="tangyuan",value=Dist.CLIENT,bus=Mod.EventBusSubscriber.Bus.MOD)
    public static final class Reload {
        @SubscribeEvent
        public static void register(RegisterClientReloadListenersEvent e){
            e.registerReloadListener((ResourceManagerReloadListener)manager->reset());
        }
    }
}
