package tangyuan;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import tangyuan.api.AdapterStats;
import tangyuan.api.TangyuanAdapter;
import tangyuan.api.TangyuanEngine;
import tangyuan.gl.GlCapabilitiesGuard;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.IrisBridge;
import tangyuan.gl.IrisResidentBackend;
import tangyuan.gl.ParticleGpuPipeline;
import tangyuan.gl.ShadowCuller;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.profile.RenderProfiler;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.BakedModelPipeline;
import tangyuan.vanilla.BannerSnapshotCache;
import tangyuan.vanilla.VanillaColdCache;
import tangyuan.vanilla.VanillaModelPipeline;
import tangyuan.world.TangyuanSession;

@Mod.EventBusSubscriber(modid = "tangyuan", value = Dist.CLIENT)
public final class TangyuanCommands {
    private TangyuanCommands() {
    }

    private static LiteralArgumentBuilder<CommandSourceStack> lit(String key) {
        return LiteralArgumentBuilder.literal(key);
    }

    private static void reply(String text) {
        Minecraft mc = Minecraft.m_91087_();
        if (mc != null && mc.f_91065_ != null && mc.f_91065_.m_93076_() != null) {
            mc.f_91065_.m_93076_().m_93785_(Component.m_237113_("[汤圆] " + text));
        }
    }

    private static int triggerDiag() {
        tangyuan.profile.FrameDiag.arm();
        reply("已预约下一帧诊断抓取，请稍候 1 秒查看 latest.log");
        return 1;
    }

    private static int status() {
        Settings.Backend backend;
        try {
            backend = Settings.BACKEND.get();
        } catch (Throwable t) {
            backend = Settings.Backend.AUTO;
        }
        Settings.VanillaMode vanillaMode = VanillaModelPipeline.syncFromConfigIfNotOverridden();
        boolean bakedOn = BakedModelPipeline.syncFromConfigIfNotOverridden();
        boolean hudOn = HudBatchPipeline.syncFromConfigIfNotOverridden();
        boolean hizOn = HiZPyramid.syncFromConfigIfNotOverridden();
        boolean asyncOn = HiZVisibility.syncFromConfigIfNotOverridden();
        boolean particleOn = ParticleGpuPipeline.syncFromConfigIfNotOverridden();
        boolean shaderOn = IrisResidentBackend.syncFromConfigIfNotOverridden();
        String glStatus = GlCapabilitiesGuard.isUnsupported()
                ? "UNSUPPORTED(" + GlCapabilitiesGuard.unsupportedReason() + ") SAFE_FALLBACK"
                : "ok";
        String msg = "v" + TangyuanSession.VERSION
                + " gl43=" + glStatus
                + " backend=" + backend
                + " shaderPack=" + (IrisBridge.isShaderPackInUse() ? "on" : "off")
                + " irisGpu=" + (shaderOn ? "on" : "off")
                + "(shadow=" + (IrisResidentBackend.isShadowPassEnabled() ? "on" : "off")
                + ",fastBind=" + (IrisResidentBackend.isFastBindEnabled() ? "on" : "off")
                + ",var=" + IrisResidentBackend.liveVariantCount()
                + ",draws=" + IrisResidentBackend.liveDraws()
                + ",shDraws=" + IrisResidentBackend.liveShadowDraws()
                + ",resHits=" + IrisResidentBackend.liveResidentFastBindHits()
                + ",fastUni=" + IrisResidentBackend.liveFastUniformHits()
                + ",fb=" + IrisResidentBackend.liveFallbacks()
                + ",latched=" + IrisResidentBackend.isPrimaryLatched() + ")"
                + " vanilla=" + vanillaMode
                + " vanillaLatched=" + VanillaModelPipeline.isLatched()
                + " vanillaEnter=" + VanillaModelPipeline.liveEnterCalls()
                + " vanillaParts=" + VanillaModelPipeline.liveSubmitted()
                + " vanillaRej=" + VanillaModelPipeline.liveRejected()
                + " vanillaGpuDraws=" + VanillaModelPipeline.liveGpuDraws()
                + " standCache=" + (ArmorStandSnapshotCache.syncFromConfigIfNotOverridden() ? "on" : "off")
                + "(hits=" + ArmorStandSnapshotCache.liveHits()
                + ",misses=" + ArmorStandSnapshotCache.liveMisses()
                + ",rec=" + ArmorStandSnapshotCache.liveRecorded()
                + ",abort=" + ArmorStandSnapshotCache.liveAborts() + ")"
                + " bannerCache=" + (BannerSnapshotCache.syncFromConfigIfNotOverridden() ? "on" : "off")
                + "(hits=" + BannerSnapshotCache.liveHits()
                + ",misses=" + BannerSnapshotCache.liveMisses()
                + ",rec=" + BannerSnapshotCache.liveRecorded()
                + ",abort=" + BannerSnapshotCache.liveAborts() + ")"
                + " baked=" + (bakedOn ? "on" : "off")
                + " bakedLatched=" + BakedModelPipeline.isLatched()
                + " bakedParts=" + BakedModelPipeline.liveSubmitted()
                + " bakedRej=" + BakedModelPipeline.liveRejected()
                + " bakedGpuDraws=" + BakedModelPipeline.liveGpuDraws()
                + " hud=" + (hudOn ? "on" : "off")
                + " hudLatched=" + HudBatchPipeline.isLatched()
                + " hudQuads=" + HudBatchPipeline.liveQuads()
                + " hudFlushes=" + HudBatchPipeline.liveFlushes()
                + " hiz=" + (hizOn ? "on" : "off")
                + "(culled=" + HiZPyramid.liveCulled() + "/" + HiZPyramid.liveTested()
                + ",async=" + (asyncOn ? "on" : "off")
                + ":ent=" + HiZVisibility.liveEntityCpuCulled()
                + ",be=" + HiZVisibility.liveBeCpuCulled()
                + ",box=" + HiZVisibility.liveBoxCpuCulled() + ")"
                + (ParticleGpuPipeline.isYieldedToAsyncParticles()
                        ? " particle=yielded(AsyncParticles)"
                        : " particle=" + (particleOn ? "on" : "off")
                                + "(shader=" + (ParticleGpuPipeline.isShaderParticleEnabled() ? "on" : "off")
                                + ",inst=" + ParticleGpuPipeline.liveSubmitted()
                                + ",draws=" + ParticleGpuPipeline.liveGpuDraws()
                                + ",fb=" + ParticleGpuPipeline.liveFallback()
                                + ",empty=" + ParticleGpuPipeline.liveEmptySkips() + ")")
                + " cold=" + (VanillaColdCache.isFangtangManaged()
                        ? "fangtang"
                        : (VanillaColdCache.isStandaloneActive()
                                ? "standalone(evict=" + VanillaColdCache.standaloneEvictions() + ")"
                                : "off"))
                + " sampling=" + RenderProfiler.isSampling();
        if (IrisBridge.leakedOculusSegmentsReleased() > 0L) {
            msg += " oculusSegFix=" + IrisBridge.leakedOculusSegmentsReleased();
        }
        List<AdapterStats> ext = TangyuanEngine.snapshotAdapters();
        if (!ext.isEmpty()) {
            StringBuilder ab = new StringBuilder(" adapters=[");
            for (int i = 0; i < ext.size(); i++) {
                AdapterStats a = ext.get(i);
                if (i > 0) ab.append(',');
                ab.append(a.id()).append(':').append(a.enabled() ? "on" : "off")
                        .append("(sub=").append(a.submitted())
                        .append(",gpu=").append(a.gpuDraws()).append(')');
            }
            ab.append(']');
            msg += ab.toString();
        }
        reply(msg);
        return 1;
    }

    private static int setEntity(Settings.VanillaMode next) {
        boolean cleared = VanillaModelPipeline.setRuntimeMode(next);
        String note = cleared ? " (vanilla safety latch cleared)" : "";
        reply("vanilla model mode -> " + next + note);
        return status();
    }

    private static int resetEntity() {
        VanillaModelPipeline.resetCountersAndLatch();
        ArmorStandSnapshotCache.resetLiveCounters();
        ArmorStandSnapshotCache.invalidateAll();
        BannerSnapshotCache.resetLiveCounters();
        BannerSnapshotCache.invalidateAll();
        reply("vanilla latch cleared & live counters reset");
        return status();
    }

    private static int setEntityCache(boolean on) {
        ArmorStandSnapshotCache.setRuntimeEnabled(on);
        reply("armor stand snapshot cache -> " + (on ? "on" : "off"));
        return status();
    }

    private static int setBannerCache(boolean on) {
        BannerSnapshotCache.setRuntimeEnabled(on);
        reply("banner snapshot cache -> " + (on ? "on" : "off"));
        return status();
    }

    private static int setItem(boolean on) {
        boolean cleared = BakedModelPipeline.setRuntimeEnabled(on);
        String note = cleared ? " (baked safety latch cleared)" : "";
        reply("baked model mode -> " + (on ? "on" : "off") + note);
        return status();
    }

    private static int resetItem() {
        BakedModelPipeline.resetCountersAndLatch();
        reply("baked latch cleared & live counters reset");
        return status();
    }

    private static int setHud(boolean on) {
        boolean cleared = HudBatchPipeline.setRuntimeEnabled(on);
        String note = cleared ? " (hud safety latch cleared)" : "";
        reply("hud batch mode -> " + (on ? "on" : "off") + note);
        return status();
    }

    private static int resetHud() {
        HudBatchPipeline.resetCountersAndLatch();
        reply("hud latch cleared & live counters reset");
        return status();
    }

    private static int setHiz(boolean on) {
        boolean cleared = HiZPyramid.setRuntimeEnabled(on);
        String note = cleared ? " (hiz safety latch cleared)" : "";
        reply("hiz occlusion -> " + (on ? "on" : "off") + note);
        return hizStatus();
    }

    private static int setHizAsync(boolean on) {
        boolean cleared = HiZVisibility.setRuntimeEnabled(on);
        String note = cleared ? " (hiz async safety latch cleared)" : "";
        reply("hiz async entity/BE/box cull -> " + (on ? "on" : "off") + note);
        return hizStatus();
    }

    private static int setShaderHiz(boolean on) {
        HiZPyramid.setRuntimeShaderEnabled(on);
        reply("oculus/iris shaderpack gpu hi-z occlusion -> " + (on ? "on" : "off"));
        return hizStatus();
    }

    private static int setShaderParticle(boolean on) {
        ParticleGpuPipeline.setRuntimeShaderEnabled(on);
        reply("oculus/iris shaderpack gpu particles -> " + (on ? "on" : "off"));
        return status();
    }

    private static int setShadowCull(boolean on) {
        ShadowCuller.setRuntimeEnabled(on);
        reply("oculus/iris shadow pass smart cull -> " + (on ? "on" : "off")
                + " (maxDist=" + ShadowCuller.maxDist() + ")");
        return shaderStatus();
    }

    private static int setShadowDist(int dist) {
        ShadowCuller.setRuntimeMaxDist(dist);
        reply("oculus/iris shadow entity maxDist -> " + ShadowCuller.maxDist());
        return shaderStatus();
    }

    private static int hizStatus() {
        boolean on = HiZPyramid.syncFromConfigIfNotOverridden();
        boolean asyncOn = HiZVisibility.syncFromConfigIfNotOverridden();
        long tested = HiZPyramid.liveTested();
        long culled = HiZPyramid.liveCulled();
        long culledHiZ = HiZPyramid.liveCulledHiZ();
        long culledFrustum = HiZPyramid.liveCulledFrustum();
        double pct = tested > 0L ? (100.0 * (double) culled / (double) tested) : 0.0;
        reply(String.format(java.util.Locale.ROOT,
                "hiz=%s shaderHiZ=%s latched=%s size=%dx%d mips=%d vram=%dB builds=%d skippedFbo=%d dispatches=%d culled=%d/%d (%.1f%%, hiz=%d frustum=%d) async=%s(ent=%d,be=%d,box=%d,hold=%d,q=%d/%d) errors=%d",
                on ? "on" : "off",
                HiZPyramid.isShaderHiZAllowed() ? "on" : "off",
                HiZPyramid.isLatched(),
                HiZPyramid.width(),
                HiZPyramid.height(),
                HiZPyramid.mipLevels(),
                HiZPyramid.vramBytes(),
                HiZPyramid.liveBuilds(),
                HiZPyramid.liveSkippedFbo(),
                HiZPyramid.liveDispatches(),
                culled,
                tested,
                pct,
                culledHiZ,
                culledFrustum,
                asyncOn ? "on" : "off",
                HiZVisibility.liveEntityCpuCulled(),
                HiZVisibility.liveBeCpuCulled(),
                HiZVisibility.liveBoxCpuCulled(),
                HiZVisibility.liveMotionHoldFrames(),
                HiZVisibility.liveAsyncOccluded(),
                HiZVisibility.liveAsyncTested(),
                HiZPyramid.liveErrors() + HiZVisibility.liveErrors()));
        return 1;
    }

    private static int resetHiz() {
        HiZPyramid.resetCountersAndLatch();
        reply("hiz latch cleared & live counters reset");
        return hizStatus();
    }

    private static int setParticle(boolean on) {
        boolean cleared = ParticleGpuPipeline.setRuntimeEnabled(on);
        String note = cleared ? " (particle safety latch cleared)" : "";
        reply("particle gpu pipeline -> " + (on ? "on" : "off") + note);
        return status();
    }

    private static int resetParticle() {
        ParticleGpuPipeline.resetCountersAndLatch();
        reply("particle latch cleared & live counters reset");
        return status();
    }

    private static int setShader(boolean on) {
        boolean cleared = IrisResidentBackend.setRuntimeEnabled(on);
        String note = cleared ? " (iris shader safety latch cleared)" : "";
        reply("oculus/iris shader gpu instancing -> " + (on ? "on" : "off") + note);
        return shaderStatus();
    }

    private static int resetShader() {
        IrisResidentBackend.resetCountersAndLatch();
        reply("iris shader latch cleared & live counters reset");
        return shaderStatus();
    }

    private static int setShaderShadow(boolean on) {
        IrisResidentBackend.setRuntimeShadowEnabled(on);
        reply("oculus/iris shadow pass gpu instancing -> " + (on ? "on" : "off"));
        return shaderStatus();
    }

    private static int setShaderFastBind(boolean on) {
        IrisResidentBackend.setRuntimeFastBindEnabled(on);
        reply("oculus/iris extendedShader resident fast-bind -> " + (on ? "on" : "off"));
        return shaderStatus();
    }

    private static int shaderStatus() {
        IrisResidentBackend.Snapshot snap = IrisResidentBackend.snapshot();
        reply("shaderPack=" + (IrisBridge.isShaderPackInUse() ? "on" : "off")
                + " irisGpu=" + (snap.enabled() ? "on" : "off")
                + " shadowPass=" + (snap.shadowEnabled() ? "on" : "off")
                + " shadowCull=" + (ShadowCuller.isEnabled() ? "on" : "off")
                + "(dist=" + ShadowCuller.maxDist()
                + ",ent=" + ShadowCuller.liveEntCulled()
                + ",be=" + ShadowCuller.liveBeCulled() + ")"
                + " fastBind=" + (snap.fastBindEnabled() ? "on" : "off")
                + " latched=" + snap.latched()
                + " variants=" + IrisResidentBackend.liveVariantCount()
                + " draws=" + IrisResidentBackend.liveDraws()
                + " shadowDraws=" + IrisResidentBackend.liveShadowDraws()
                + " residentHits=" + IrisResidentBackend.liveResidentFastBindHits()
                + " fastUniformHits=" + IrisResidentBackend.liveFastUniformHits()
                + " perProgramFallbacks=" + IrisResidentBackend.liveFallbacks()
                + " vram=" + snap.vramBytes() + "B");
        return 1;
    }

    private static int listAdapters() {
        List<TangyuanAdapter> list = TangyuanEngine.adapters();
        if (list.isEmpty()) {
            reply("no external adapters registered");
            return 1;
        }
        StringBuilder sb = new StringBuilder("adapters:");
        for (TangyuanAdapter a : list) {
            AdapterStats s = a.snapshot();
            sb.append(' ').append(a.id()).append('(').append(a.displayName()).append(")=")
                    .append(a.isEnabled() ? "on" : "off")
                    .append(" latched=").append(a.isLatched());
            if (s != null) {
                sb.append(" sub=").append(s.submitted())
                        .append(" rej=").append(s.rejected())
                        .append(" gpu=").append(s.gpuDraws())
                        .append(" err=").append(s.errors());
            }
        }
        reply(sb.toString());
        return 1;
    }

    private static int setAdapter(String id, boolean on) {
        TangyuanAdapter a = TangyuanEngine.findAdapter(id);
        if (a == null) {
            reply("unknown adapter: " + id);
            return 0;
        }
        boolean cleared = a.setRuntimeEnabled(on);
        String note = cleared ? " (safety latch cleared)" : "";
        reply("adapter " + id + " -> " + (on ? "on" : "off") + note);
        return status();
    }

    private static int resetAdapter(String id) {
        TangyuanAdapter a = TangyuanEngine.findAdapter(id);
        if (a == null) {
            reply("unknown adapter: " + id);
            return 0;
        }
        a.resetCountersAndLatch();
        reply("adapter " + id + " latch cleared & counters reset");
        return status();
    }

    @SubscribeEvent
    public static void register(RegisterClientCommandsEvent event) {
        RequiredArgumentBuilder<CommandSourceStack, String> adapterId =
                RequiredArgumentBuilder.<CommandSourceStack, String>argument("id", StringArgumentType.word())
                        .then(lit("on").executes(c -> setAdapter(StringArgumentType.getString(c, "id"), true)))
                        .then(lit("off").executes(c -> setAdapter(StringArgumentType.getString(c, "id"), false)))
                        .then(lit("reset").executes(c -> resetAdapter(StringArgumentType.getString(c, "id"))));
        var root = lit("tangyuan")
                .executes(c -> status())
                .then(lit("status").executes(c -> status()))
                .then(lit("diag").executes(c -> triggerDiag()))
                .then(lit("adapter")
                        .executes(c -> listAdapters())
                        .then(lit("list").executes(c -> listAdapters()))
                        .then(adapterId))
                .then(lit("item")
                        .executes(c -> status())
                        .then(lit("on").executes(c -> setItem(true)))
                        .then(lit("off").executes(c -> setItem(false)))
                        .then(lit("reset").executes(c -> resetItem())))
                .then(lit("hud")
                        .executes(c -> status())
                        .then(lit("on").executes(c -> setHud(true)))
                        .then(lit("off").executes(c -> setHud(false)))
                        .then(lit("reset").executes(c -> resetHud())))
                .then(lit("particle")
                        .executes(c -> status())
                        .then(lit("on").executes(c -> setParticle(true)))
                        .then(lit("off").executes(c -> setParticle(false)))
                        .then(lit("reset").executes(c -> resetParticle())))
                .then(lit("shader")
                        .executes(c -> shaderStatus())
                        .then(lit("status").executes(c -> shaderStatus()))
                        .then(lit("on").executes(c -> setShader(true)))
                        .then(lit("off").executes(c -> setShader(false)))
                        .then(lit("reset").executes(c -> resetShader()))
                        .then(lit("shadow")
                                .executes(c -> shaderStatus())
                                .then(lit("on").executes(c -> setShaderShadow(true)))
                                .then(lit("off").executes(c -> setShaderShadow(false))))
                        .then(lit("fastbind")
                                .executes(c -> shaderStatus())
                                .then(lit("on").executes(c -> setShaderFastBind(true)))
                                .then(lit("off").executes(c -> setShaderFastBind(false))))
                        .then(lit("hiz")
                                .executes(c -> hizStatus())
                                .then(lit("on").executes(c -> setShaderHiz(true)))
                                .then(lit("off").executes(c -> setShaderHiz(false))))
                        .then(lit("particle")
                                .executes(c -> status())
                                .then(lit("on").executes(c -> setShaderParticle(true)))
                                .then(lit("off").executes(c -> setShaderParticle(false))))
                        .then(lit("shadowcull")
                                .executes(c -> shaderStatus())
                                .then(lit("on").executes(c -> setShadowCull(true)))
                                .then(lit("off").executes(c -> setShadowCull(false))))
                        .then(lit("shadowdist")
                                .executes(c -> shaderStatus())
                                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("blocks", IntegerArgumentType.integer(16, 256))
                                        .executes(c -> setShadowDist(IntegerArgumentType.getInteger(c, "blocks"))))))
                .then(lit("hiz")
                        .executes(c -> hizStatus())
                        .then(lit("status").executes(c -> hizStatus()))
                        .then(lit("on").executes(c -> setHiz(true)))
                        .then(lit("off").executes(c -> setHiz(false)))
                        .then(lit("reset").executes(c -> resetHiz()))
                        .then(lit("shader")
                                .executes(c -> hizStatus())
                                .then(lit("on").executes(c -> setShaderHiz(true)))
                                .then(lit("off").executes(c -> setShaderHiz(false))))
                        .then(lit("async")
                                .executes(c -> hizStatus())
                                .then(lit("on").executes(c -> setHizAsync(true)))
                                .then(lit("off").executes(c -> setHizAsync(false)))))
                .then(lit("entity")
                        .executes(c -> status())
                        .then(lit("off").executes(c -> setEntity(Settings.VanillaMode.OFF)))
                        .then(lit("pilot").executes(c -> setEntity(Settings.VanillaMode.PILOT)))
                        .then(lit("vanilla").executes(c -> setEntity(Settings.VanillaMode.VANILLA)))
                        .then(lit("all").executes(c -> setEntity(Settings.VanillaMode.ALL)))
                        .then(lit("reset").executes(c -> resetEntity()))
                        .then(lit("cache")
                                .executes(c -> status())
                                .then(lit("on").executes(c -> setEntityCache(true)))
                                .then(lit("off").executes(c -> setEntityCache(false))))
                        .then(lit("bannercache")
                                .executes(c -> status())
                                .then(lit("on").executes(c -> setBannerCache(true)))
                                .then(lit("off").executes(c -> setBannerCache(false)))));
        event.getDispatcher().register(root);
    }
}
