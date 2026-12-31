package tangyuan.world;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import tangyuan.Settings;
import tangyuan.Tangyuan;
import tangyuan.api.AdapterStats;
import tangyuan.api.TangyuanEngine;
import tangyuan.gl.HiZPyramid;
import tangyuan.gl.HiZVisibility;
import tangyuan.gl.IrisResidentBackend;
import tangyuan.gl.ParticleGpuPipeline;
import tangyuan.gl.ShadowCuller;
import tangyuan.hud.HotbarItemFboCache;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.hud.OverlayEventFastDispatcher;
import tangyuan.profile.HudProfiler;
import tangyuan.profile.RenderProfiler;
import tangyuan.profile.TimingStack;
import tangyuan.vanilla.ArmorStandSnapshotCache;
import tangyuan.vanilla.BakedModelPipeline;
import tangyuan.vanilla.BannerSnapshotCache;
import tangyuan.vanilla.VanillaModelPipeline;

/**
 * Coordinates Mooncake sampling window lifecycle with VanillaModelPipeline,
 * BakedModelPipeline, external TangyuanAdapters, and RenderProfiler, and writes
 * Tangyuan diagnostic report files.
 */
public final class TangyuanSession {
    public static final String VERSION = "0.28.2";

    private volatile boolean finished;
    private volatile int openFrames;
    private volatile int sealedFrames;
    private VanillaModelPipeline.Snapshot vanillaSnap;
    private ArmorStandSnapshotCache.Stats standCacheSnap;
    private BannerSnapshotCache.Stats bannerCacheSnap;
    private BakedModelPipeline.Snapshot bakedSnap;
    private HudBatchPipeline.Snapshot hudSnap;
    private HiZPyramid.Snapshot hizSnap;
    private HiZVisibility.Snapshot hizVisSnap;
    private ParticleGpuPipeline.Snapshot particleSnap;
    private IrisResidentBackend.Snapshot irisSnap;
    private ShadowCuller.Snapshot shadowCullSnap;
    private OverlayEventFastDispatcher.Snapshot overlaySnap;
    private long hotbarHits;
    private long hotbarMisses;
    private long hotbarBypasses;
    private long hotbarFallbacks;
    private HudProfiler.Snapshot hudProfileSnap;
    private List<AdapterStats> externalSnaps = List.of();
    private RenderProfiler.Snapshot profileSnap;

    private static volatile TangyuanSession active;

    private TangyuanSession() {
    }

    public static TangyuanSession begin() {
        TangyuanSession prev = active;
        if (prev != null) {
            prev.abortOnRenderThread();
        }
        Settings.VanillaMode vm = VanillaModelPipeline.syncFromConfigIfNotOverridden();
        boolean bakedOn = BakedModelPipeline.syncFromConfigIfNotOverridden();
        boolean hudOn = HudBatchPipeline.syncFromConfigIfNotOverridden();
        boolean particleOn = ParticleGpuPipeline.syncFromConfigIfNotOverridden();
        boolean extOn = TangyuanEngine.anyAdapterEnabled();
        if (vm == Settings.VanillaMode.OFF && !bakedOn && !hudOn && !particleOn && !extOn) {
            active = null;
            return null;
        }
        TangyuanSession session = new TangyuanSession();
        active = session;
        VanillaModelPipeline.beginWindow();
        ArmorStandSnapshotCache.beginWindow();
        BannerSnapshotCache.beginWindow();
        BakedModelPipeline.beginWindow();
        HudBatchPipeline.beginWindow();
        HiZPyramid.beginWindow();
        HiZVisibility.beginWindow();
        ParticleGpuPipeline.beginWindow();
        IrisResidentBackend.beginWindow();
        ShadowCuller.beginWindow();
        HotbarItemFboCache.beginWindow();
        OverlayEventFastDispatcher.beginWindow();
        HudProfiler.beginWindow();
        TangyuanEngine.dispatchBeginWindow();
        RenderProfiler.beginWindow();
        return session;
    }

    private void abortOnRenderThread() {
        if (finished) return;
        finished = true;
        HudProfiler.endWindow();
        RenderProfiler.endWindow();
        if (active == this) active = null;
    }

    public static void disableIfActive() {
        TangyuanSession s = active;
        if (s != null) {
            s.finished = true;
            HudProfiler.endWindow();
            RenderProfiler.endWindow();
            active = null;
        }
    }

    public void onFrameOpen(int index) {
        if (finished) return;
        openFrames = openFrames + 1;
        HudProfiler.onFrameOpen();
        RenderProfiler.onFrameOpen(index);
    }

    public void onFrameSeal() {
        if (finished) return;
        HudProfiler.onFrameSeal();
        RenderProfiler.onFrameSeal();
        // Volatile release write publishing all render-thread mutations for this frame
        sealedFrames = sealedFrames + 1;
    }

    /** Called once at end of Mooncake run, typically from a background ForkJoinPool thread. */
    public void finishAndSave(Path dir, long[] times, int n) {
        // Volatile acquire read establishing happens-before with the final onFrameSeal() on Render thread
        int recorded = sealedFrames;
        finished = true;
        if (active == this) active = null;
        if (dir == null) return;
        try {
            this.vanillaSnap = VanillaModelPipeline.snapshot();
            this.standCacheSnap = ArmorStandSnapshotCache.snapshotStats();
            this.bannerCacheSnap = BannerSnapshotCache.snapshotStats();
            this.bakedSnap = BakedModelPipeline.snapshot();
            this.hudSnap = HudBatchPipeline.snapshot();
            this.hizSnap = HiZPyramid.snapshot();
            this.hizVisSnap = HiZVisibility.snapshot();
            this.particleSnap = ParticleGpuPipeline.snapshot();
            this.irisSnap = IrisResidentBackend.snapshot();
            this.shadowCullSnap = ShadowCuller.snapshot();
            this.overlaySnap = OverlayEventFastDispatcher.snapshot();
            this.hotbarHits = HotbarItemFboCache.winHits();
            this.hotbarMisses = HotbarItemFboCache.winMisses();
            this.hotbarBypasses = HotbarItemFboCache.winBypasses();
            this.hotbarFallbacks = HotbarItemFboCache.winFallbacks();
            this.hudProfileSnap = HudProfiler.snapshot();
            this.externalSnaps = TangyuanEngine.snapshotAdapters();
            this.profileSnap = RenderProfiler.snapshot();
            Files.createDirectories(dir);
            writeSummary(dir.resolve("tangyuan-summary.txt"), times, n, recorded);
            writeProfileCsv(dir.resolve("tangyuan-ber.csv"), profileSnap.ber());
            writeProfileCsv(dir.resolve("tangyuan-entities.csv"), profileSnap.entities());
            writeHudCsv(dir.resolve("tangyuan-hud.csv"), hudProfileSnap.entries());
            profileSnap.slow().write(dir);
        } catch (Throwable t) {
            Tangyuan.LOG.warn("[Tangyuan] Failed to save diagnostic reports to {}", dir, t);
        }
    }

    private void writeSummary(Path path, long[] times, int n, int recorded) throws IOException {
        VanillaModelPipeline.Snapshot v = vanillaSnap;
        BakedModelPipeline.Snapshot bm = bakedSnap;
        HudBatchPipeline.Snapshot hud = hudSnap;
        HiZPyramid.Snapshot hiz = hizSnap;
        HiZVisibility.Snapshot hv = hizVisSnap;
        ParticleGpuPipeline.Snapshot pt = particleSnap;
        String health;
        boolean extError = false;
        for (AdapterStats a : externalSnaps) {
            if (a.errors() > 0L || a.latched()) {
                extError = true;
                break;
            }
        }
        if (v.errors() > 0L || v.latched() || bm.errors() > 0L || bm.latched()
                || hud.errors() > 0L || hud.latched()
                || hiz.errors() > 0L || hiz.latched()
                || hv.errors() > 0L || hv.latched()
                || pt.errors() > 0L || pt.latched()
                || (irisSnap != null && (irisSnap.errors() > 0L || irisSnap.latched())) || extError) {
            health = "ERROR";
        } else if (recorded == n) {
            health = "OK";
        } else {
            health = "INCOMPLETE";
        }
        StringBuilder sb = new StringBuilder(2048);
        sb.append("Tangyuan ").append(VERSION).append(" Diagnostic Summary\n");
        sb.append("health=").append(health)
                .append(" frames=").append(n)
                .append(" sealedFrames=").append(recorded).append('\n');
        sb.append('\n');

        sb.append(profileSnap.slow().summary());
        sb.append("[Vanilla ModelPart GPU Pipeline]\n");
        sb.append("mode=").append(v.mode()).append(" latched=").append(v.latched()).append('\n');
        sb.append("submitted=").append(v.submitted())
                .append(" armorStandSubmitted=").append(v.armorStandSubmitted())
                .append(" bannerSubmitted=").append(v.bannerSubmitted())
                .append(" otherEntitySubmitted=").append(v.otherEntitySubmitted())
                .append(" otherBeSubmitted=").append(v.otherBeSubmitted())
                .append(" modEntitySubmitted=").append(v.modEntitySubmitted())
                .append(" modBeSubmitted=").append(v.modBeSubmitted())
                .append(" rejected=").append(v.rejected()).append('\n');
        sb.append("fastBindHits=").append(v.fastBindHits())
                .append(" fullApplyCalls=").append(v.fullApplyCalls()).append('\n');
        sb.append("enterCalls=").append(v.enterCalls())
                .append(" getBufferCalls=").append(v.getBufferCalls())
                .append(" rejectBreakdown=noConsumer:").append(v.rejectNoConsumer())
                .append(",renderType:").append(v.rejectRenderType())
                .append(",pipe:").append(v.rejectPipe())
                .append(",mesh:").append(v.rejectMesh()).append('\n');
        sb.append("gpuDraws=").append(v.gpuDraws()).append(" cpuDraws=").append(v.cpuDraws()).append('\n');
        sb.append("instances=").append(v.instances()).append(" commands=").append(v.commands()).append('\n');
        if (v.instances() > 0L) {
            double reduction = 100.0 * (1.0 - (double) v.commands() / (double) v.instances());
            sb.append(String.format(Locale.ROOT, "instancingReductionPct=%.2f%n", reduction));
        }
        sb.append(String.format(Locale.ROOT, "submitMs=%.3f%n", v.submitNs() / 1e6));
        ArmorStandSnapshotCache.Stats sc = standCacheSnap;
        if (sc != null) {
            sb.append("standCache=").append(sc.enabled() ? "on" : "off")
                    .append(" hits=").append(sc.hits())
                    .append(" misses=").append(sc.misses())
                    .append(" rec=").append(sc.recorded())
                    .append(" abort=").append(sc.aborts()).append('\n');
        }
        BannerSnapshotCache.Stats bc = bannerCacheSnap;
        if (bc != null) {
            sb.append("bannerCache=").append(bc.enabled() ? "on" : "off")
                    .append(" hits=").append(bc.hits())
                    .append(" misses=").append(bc.misses())
                    .append(" rec=").append(bc.recorded())
                    .append(" abort=").append(bc.aborts()).append('\n');
        }
        sb.append("errors=").append(v.errors()).append('\n');
        sb.append('\n');

        sb.append("[BakedModel / Item GPU Pipeline]\n");
        sb.append("enabled=").append(bm.enabled()).append(" latched=").append(bm.latched()).append('\n');
        sb.append("submitted=").append(bm.submitted())
                .append(" itemSubmitted=").append(bm.itemSubmitted())
                .append(" blockModelSubmitted=").append(bm.blockModelSubmitted())
                .append(" rejected=").append(bm.rejected()).append('\n');
        sb.append("enterCalls=").append(bm.enterCalls())
                .append(" rejectBreakdown=noConsumer:").append(bm.rejectNoConsumer())
                .append(",renderType:").append(bm.rejectRenderType())
                .append(",model:").append(bm.rejectModel())
                .append(",pipe:").append(bm.rejectPipe()).append('\n');
        sb.append("gpuDraws=").append(bm.gpuDraws()).append(" cpuDraws=").append(bm.cpuDraws())
                .append(" fastBindHits=").append(bm.fastBindHits())
                .append(" fullApplyCalls=").append(bm.fullApplyCalls()).append('\n');
        sb.append("instances=").append(bm.instances()).append(" commands=").append(bm.commands());
        if (bm.instances() > 0L) {
            double reduction = 100.0 * (1.0 - (double) bm.commands() / (double) bm.instances());
            sb.append(String.format(Locale.ROOT, " instancingReductionPct=%.2f", reduction));
        }
        sb.append('\n');
        sb.append(String.format(Locale.ROOT, "submitMs=%.3f", bm.submitNs() / 1e6))
                .append(" errors=").append(bm.errors()).append('\n');
        sb.append('\n');

        sb.append("[HUD 2D GPU Batch Pipeline]\n");
        sb.append("enabled=").append(hud.enabled()).append(" latched=").append(hud.latched())
                .append(" hudFrames=").append(hud.hudFrames()).append('\n');
        sb.append("blitCalls=").append(hud.blitCalls())
                .append(" blitColorCalls=").append(hud.blitColorCalls())
                .append(" fillCalls=").append(hud.fillCalls())
                .append(" fillGradCalls=").append(hud.fillGradCalls())
                .append(" textCalls=").append(hud.textCalls())
                .append(" itemCalls=").append(hud.itemCalls()).append('\n');
        sb.append("batchedQuads=").append(hud.batchedQuads())
                .append(" batchFlushes=").append(hud.batchFlushes())
                .append(String.format(Locale.ROOT, " drawReductionPct=%.2f", hud.drawReductionPct()))
                .append(" deferredFontFlushes=").append(hud.deferredFontFlushes())
                .append(" deferredFontSaves=").append(hud.deferredFontSaves()).append('\n');
        sb.append(String.format(Locale.ROOT, "flushMs=%.3f", hud.flushNs() / 1e6))
                .append(" rejected=").append(hud.rejected())
                .append(" errors=").append(hud.errors()).append('\n');
        sb.append("hotbarHits=").append(hotbarHits)
                .append(" hotbarMisses=").append(hotbarMisses)
                .append(" hotbarBypasses=").append(hotbarBypasses)
                .append(" hotbarFallbacks=").append(hotbarFallbacks).append('\n');
        sb.append('\n');

        sb.append("[GPU Hi-Z Occlusion Culling]\n");
        sb.append("enabled=").append(hiz.enabled())
                .append(" shaderHiZ=").append(HiZPyramid.isShaderHiZAllowed())
                .append(" latched=").append(hiz.latched())
                .append(" size=").append(hiz.width()).append('x').append(hiz.height())
                .append(" mips=").append(hiz.mips())
                .append(" vramBytes=").append(hiz.vramBytes()).append('\n');
        sb.append("builds=").append(hiz.builds())
                .append(" skippedFbo=").append(hiz.skippedFbo())
                .append(String.format(Locale.ROOT, " buildMs=%.3f", hiz.buildNs() / 1e6))
                .append(" dispatches=").append(hiz.dispatches()).append('\n');
        sb.append("tested=").append(hiz.tested())
                .append(" culled=").append(hiz.culled())
                .append(" culledHiZ=").append(hiz.culledHiZ())
                .append(" culledFrustum=").append(hiz.culledFrustum())
                .append(String.format(Locale.ROOT, " cullRatePct=%.2f", hiz.cullRatePct()))
                .append(String.format(Locale.ROOT, " hizCullRatePct=%.2f", hiz.hizCullRatePct()))
                .append(" errors=").append(hiz.errors()).append('\n');
        sb.append("async=").append(hv.enabled())
                .append(" asyncLatched=").append(hv.latched())
                .append(" asyncDispatches=").append(hv.dispatches())
                .append(" asyncTested=").append(hv.tested())
                .append(" asyncOccluded=").append(hv.occluded())
                .append(" entityCpuCulled=").append(hv.entityCpuCulled())
                .append(" beCpuCulled=").append(hv.beCpuCulled())
                .append(" boxCpuCulled=").append(hv.boxCpuCulled())
                .append(" motionHoldFrames=").append(hv.motionHoldFrames())
                .append(" asyncErrors=").append(hv.errors()).append('\n');
        sb.append('\n');

        sb.append("[Particle GPU Instancing Pipeline]\n");
        sb.append("enabled=").append(pt.enabled())
                .append(" shaderParticle=").append(ParticleGpuPipeline.isShaderParticleEnabled())
                .append(" latched=").append(pt.latched())
                .append(" submitted=").append(pt.submitted())
                .append(" culled=").append(pt.culled())
                .append(" fallback=").append(pt.fallback())
                .append(" emptySkips=").append(pt.emptySkips()).append('\n');
        sb.append("gpuDraws=").append(pt.gpuDraws())
                .append(" fastUniformHits=").append(pt.fastUniformHits())
                .append(" lightHits=").append(pt.lightHits())
                .append(" lightMisses=").append(pt.lightMisses())
                .append(String.format(Locale.ROOT, " submitMs=%.3f", pt.submitNs() / 1e6))
                .append(" errors=").append(pt.errors()).append('\n');
        sb.append('\n');

        IrisResidentBackend.Snapshot ir = irisSnap;
        if (ir != null) {
            sb.append("[Oculus / Iris Shader GPU Instancing]\n");
            sb.append("enabled=").append(ir.enabled())
                    .append(" shadowEnabled=").append(ir.shadowEnabled())
                    .append(" fastBindEnabled=").append(ir.fastBindEnabled())
                    .append(" shaderPackInUse=").append(ir.shaderPackInUse())
                    .append(" latched=").append(ir.latched())
                    .append(" variants=").append(ir.variants())
                    .append(" vramBytes=").append(ir.vramBytes()).append('\n');
            sb.append("draws=").append(ir.draws())
                    .append(" shadowDraws=").append(ir.shadowDraws())
                    .append(" residentFastBindHits=").append(ir.residentFastBindHits())
                    .append(" fastUniformHits=").append(ir.fastUniformHits())
                    .append(" instances=").append(ir.instances())
                    .append(" commands=").append(ir.commands())
                    .append(" perProgramFallbacks=").append(ir.perProgramFallbacks())
                    .append(" errors=").append(ir.errors()).append('\n');
            ShadowCuller.Snapshot sc2 = shadowCullSnap;
            if (sc2 != null) {
                sb.append("shadowCull=").append(sc2.enabled() ? "on" : "off")
                        .append(" maxDist=").append(sc2.maxDist())
                        .append(" entTested=").append(sc2.entTested())
                        .append(" entCulled=").append(sc2.entCulled())
                        .append(" (water=").append(sc2.waterCulled())
                        .append(",tiny=").append(sc2.tinyCulled())
                        .append(",dist=").append(sc2.distCulled())
                        .append(") beTested=").append(sc2.beTested())
                        .append(" beCulled=").append(sc2.beCulled()).append('\n');
            }
            sb.append('\n');
        }

        OverlayEventFastDispatcher.Snapshot ov = overlaySnap;
        sb.append("[Overlay Event Fast-Dispatch]\n");
        sb.append("preTotal=").append(ov.preTotal())
                .append(" preFiltered=").append(ov.preFiltered())
                .append(" preWildcards=").append(ov.preWildcards())
                .append(" postTotal=").append(ov.postTotal())
                .append(" postFiltered=").append(ov.postFiltered())
                .append(" postWildcards=").append(ov.postWildcards()).append('\n');
        sb.append("listenerSkips=").append(ov.listenerSkips())
                .append(" eventSkips=").append(ov.eventSkips())
                .append(" errors=").append(ov.errors()).append('\n');
        sb.append('\n');

        if (!externalSnaps.isEmpty()) {
            sb.append("[External Adapters]\n");
            for (AdapterStats a : externalSnaps) {
                sb.append("adapter=").append(a.id())
                        .append(" name=\"").append(a.displayName()).append('"')
                        .append(" enabled=").append(a.enabled())
                        .append(" latched=").append(a.latched()).append('\n');
                sb.append("  submitted=").append(a.submitted())
                        .append(" rejected=").append(a.rejected())
                        .append(" gpuDraws=").append(a.gpuDraws())
                        .append(" cpuDraws=").append(a.cpuDraws())
                        .append(" fastBindHits=").append(a.fastBindHits())
                        .append(" fullApplyCalls=").append(a.fullApplyCalls()).append('\n');
                sb.append("  instances=").append(a.instances())
                        .append(" commands=").append(a.commands());
                if (a.instances() > 0L) {
                    double red = 100.0 * (1.0 - (double) a.commands() / (double) a.instances());
                    sb.append(String.format(Locale.ROOT, " instancingReductionPct=%.2f", red));
                }
                sb.append(String.format(Locale.ROOT, " submitMs=%.3f", a.submitNs() / 1e6))
                        .append(" errors=").append(a.errors()).append('\n');
                if (a.extraSummary() != null && !a.extraSummary().isEmpty()) {
                    sb.append("  extra=").append(a.extraSummary()).append('\n');
                }
            }
            sb.append('\n');
        }

        sb.append("[Top 15 BER by totalMs]\n");
        appendTopEntries(sb, profileSnap.ber(), 15);
        sb.append('\n');
        sb.append("[Top 15 BER by dispatchCalls]\n");
        List<TimingStack.Entry> berByDispatch = new ArrayList<>(profileSnap.ber());
        berByDispatch.sort((a, b) -> {
            int cmp = Long.compare(b.dispatchCalls, a.dispatchCalls);
            return cmp != 0 ? cmp : Long.compare(b.totalNs, a.totalNs);
        });
        appendTopEntries(sb, berByDispatch, 15);
        sb.append('\n');
        sb.append("[Top 15 Entities by totalMs]\n");
        appendTopEntries(sb, profileSnap.entities(), 15);
        sb.append('\n');
        sb.append("[Top 20 HUD Overlays & Events by totalMs]\n");
        appendTopHudEntries(sb, hudProfileSnap.entries(), 20);
        sb.append('\n');
        sb.append("[Top 20 RenderGuiEvent Listeners by totalMs]\n");
        List<HudProfiler.Entry> listenerEntries = new ArrayList<>();
        for (HudProfiler.Entry e : hudProfileSnap.entries()) {
            if ("event_pre_listener".equals(e.kind) || "event_post_listener".equals(e.kind)) {
                listenerEntries.add(e);
            }
        }
        appendTopHudEntries(sb, listenerEntries, 20);
        sb.append('\n');
        sb.append("[RenderGuiEvent Listeners]\n");
        appendEventListeners(sb, "RenderGuiEvent.Pre", RenderGuiEvent.Pre.class);
        appendEventListeners(sb, "RenderGuiEvent.Post", RenderGuiEvent.Post.class);
        appendEventListeners(sb, "RenderGuiOverlayEvent.Pre", RenderGuiOverlayEvent.Pre.class);
        appendEventListeners(sb, "RenderGuiOverlayEvent.Post", RenderGuiOverlayEvent.Post.class);

        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void appendTopHudEntries(StringBuilder sb, List<HudProfiler.Entry> entries, int limit) {
        int n = Math.min(limit, entries.size());
        for (int i = 0; i < n; i++) {
            HudProfiler.Entry e = entries.get(i);
            double avgUs = e.calls > 0L ? (e.totalNs / 1e3) / e.calls : 0.0;
            double allocMiB = e.allocBytes / (1024.0 * 1024.0);
            double allocKb = e.calls > 0L ? (e.allocBytes / 1024.0) / e.calls : 0.0;
            sb.append(String.format(Locale.ROOT,
                    "  %s kind=%s calls=%d totalMs=%.3f avgUs=%.2f maxMs=%.3f allocMiB=%.2f allocKB/call=%.2f%n",
                    e.id, e.kind, e.calls, e.totalNs / 1e6, avgUs, e.maxNs / 1e6, allocMiB, allocKb));
        }
    }

    private static void appendEventListeners(StringBuilder sb, String label, Class<?> eventClass) {
        List<String> listeners = HudProfiler.describeEventListeners(eventClass);
        sb.append("  ").append(label).append(" (").append(listeners.size()).append("):\n");
        for (String l : listeners) {
            sb.append("    ").append(l).append('\n');
        }
    }

    private static void writeHudCsv(Path path, List<HudProfiler.Entry> entries) throws IOException {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("id,kind,calls,total_ns,max_ns,avg_ns,alloc_bytes,avg_alloc_bytes\n");
        for (HudProfiler.Entry e : entries) {
            long avgNs = e.calls > 0L ? e.totalNs / e.calls : 0L;
            long avgAlloc = e.calls > 0L ? e.allocBytes / e.calls : 0L;
            sb.append(csv(e.id)).append(',')
                    .append(csv(e.kind)).append(',')
                    .append(e.calls).append(',')
                    .append(e.totalNs).append(',')
                    .append(e.maxNs).append(',')
                    .append(avgNs).append(',')
                    .append(e.allocBytes).append(',')
                    .append(avgAlloc).append('\n');
        }
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void appendTopEntries(StringBuilder sb, List<TimingStack.Entry> entries, int limit) {
        int n = Math.min(limit, entries.size());
        for (int i = 0; i < n; i++) {
            TimingStack.Entry e = entries.get(i);
            sb.append(String.format(Locale.ROOT,
                    "  %s dispatch=%d draws=%d totalMs=%.3f selfMs=%.3f maxMs=%.3f class=%s%n",
                    e.id, e.dispatchCalls, e.actualDraws, e.totalNs / 1e6, e.selfNs / 1e6, e.maxNs / 1e6, e.rendererClass));
        }
    }

    private static void writeProfileCsv(Path path, List<TimingStack.Entry> entries) throws IOException {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("id,renderer_class,dispatch_calls,actual_draws,total_ns,self_ns,max_ns,avg_ns\n");
        for (TimingStack.Entry e : entries) {
            long avg = e.actualDraws > 0L ? e.totalNs / e.actualDraws : 0L;
            sb.append(csv(e.id)).append(',')
                    .append(csv(e.rendererClass)).append(',')
                    .append(e.dispatchCalls).append(',')
                    .append(e.actualDraws).append(',')
                    .append(e.totalNs).append(',')
                    .append(e.selfNs).append(',')
                    .append(e.maxNs).append(',')
                    .append(avg).append('\n');
        }
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String csv(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
