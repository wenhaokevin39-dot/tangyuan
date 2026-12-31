package tangyuan.world;

import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import tangyuan.api.AdapterStats;
import tangyuan.api.TangyuanAdapter;
import tangyuan.api.TangyuanEngine;
import tangyuan.profile.RenderProfiler;

/**
 * Multi-frame regression test verifying Mooncake's exact call pattern for Tangyuan 0.8.0:
 *   open(i) -> work -> seal() on Render thread for i = 0..4,
 *   followed by finishAndSave(dir, times, 5) on a separate background thread.
 */
public final class SessionLifecycleCheck {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("Expected output dir arg");
        Path outDir = Path.of(args[0]).resolve("session-check");

        RenderSystem.initRenderThread();

        // 1. Full 5-frame cycle saved on a separate writer thread, with mock external TangyuanAdapter registered
        TangyuanAdapter mockAdapter = new TangyuanAdapter() {
            @Override public String id() { return "mock_ext"; }
            @Override public String displayName() { return "Mock External Adapter"; }
            @Override public AdapterStats snapshot() {
                return new AdapterStats("mock_ext", "Mock External Adapter", true, false,
                        120L, 4L, 6L, 0L, 120L, 12L, 2_500_000L, 6L, 0L, 0L, "mode=test");
            }
        };
        TangyuanEngine.registerAdapter(mockAdapter);
        TangyuanSession session;
        try {
            session = TangyuanSession.begin();
            check(session != null, "session must start when an adapter is enabled");

            for (int i = 0; i < 5; i++) {
                session.onFrameOpen(i);
                check(RenderProfiler.isSampling(), "RenderProfiler sampling must be true during open frame " + i);

                var stats = new tangyuan.core.RenderPass.Stats();
                stats.loads = i == 2 ? 64 : 63;
                stats.submitNs = i == 3 ? 2_000_000 : 1_999_999;
                tangyuan.profile.SlowCalls.pipeline("a,b", stats);
                session.onFrameSeal();
                tangyuan.profile.SlowCalls.pipeline("sealed", stats);
                check(!RenderProfiler.isSampling(), "RenderProfiler sampling must be false after seal frame " + i);
            }

            // Simulate Mooncake calling context(...) on a background ForkJoinPool thread
            AtomicReference<Throwable> bgError = new AtomicReference<>();
            Thread writer = new Thread(() -> {
                try {
                    session.finishAndSave(outDir, new long[5], 5);
                } catch (Throwable t) {
                    bgError.set(t);
                }
            }, "mooncake-writer-sim");
            writer.start();
            writer.join();
            if (bgError.get() != null) throw new AssertionError("Background save failed", bgError.get());

            // 2. Mismatched expected frame count must report health=INCOMPLETE
            Path outInc = Path.of(args[0]).resolve("session-check-incomplete");
            TangyuanSession inc = TangyuanSession.begin();
            check(inc != null, "incomplete test session must start");
            inc.onFrameOpen(0);
            inc.onFrameSeal();
            inc.finishAndSave(outInc, new long[3], 3);
            var passes = Files.readAllLines(outDir.resolve("tangyuan-passes.csv"));
            check(passes.size() == 3 && passes.get(1).startsWith("2,\"a,b\",0,0,64,")
                    && passes.get(2).startsWith("3,\"a,b\",0,0,63,"), "pass threshold/frame: " + passes);
            check(Files.readAllLines(outInc.resolve("tangyuan-passes.csv")).size() == 1, "pass reset");
            var slow = Files.readAllLines(outDir.resolve("tangyuan-slow.csv"));
            check(slow.size() == 1 && slow.get(0).endsWith("item_id,gun_id,model_class,item_render_ns,direct_parts_by_pipeline"), "slow header");
            String incSummary = Files.readString(outInc.resolve("tangyuan-summary.txt"));
            check(incSummary.contains("health=INCOMPLETE frames=3 sealedFrames=1"),
                    "Expected INCOMPLETE health:\n" + incSummary);
        } finally {
            TangyuanEngine.unregisterAdapter("mock_ext");
        }
        check(TangyuanSession.begin() == null, "session must return null when all rendering adapters are disabled");

        String summary = Files.readString(outDir.resolve("tangyuan-summary.txt"));
        check(summary.contains("Tangyuan " + TangyuanSession.VERSION + " Diagnostic Summary"),
                "Unexpected summary title:\n" + summary);
        check(summary.contains("health=OK frames=5 sealedFrames=5"),
                "Unexpected summary header:\n" + summary);

        check(!Files.exists(outDir.resolve("tangyuan-rebuilds.csv")),
                "tangyuan-rebuilds.csv must NOT be emitted in 0.8.0");
        check(!summary.contains("Copycat Chunk-Load Coalescing"),
                "Copycat section must be removed in 0.8.0:\n" + summary);
        check(!summary.contains("Embeddium scheduleRebuild"),
                "Embeddium section must be removed in 0.8.0:\n" + summary);

        List<String> berRows = Files.readAllLines(outDir.resolve("tangyuan-ber.csv"));
        check(!berRows.isEmpty() && berRows.get(0).equals("id,renderer_class,dispatch_calls,actual_draws,total_ns,self_ns,max_ns,avg_ns"),
                "Unexpected tangyuan-ber.csv header: " + berRows);
        List<String> entityRows = Files.readAllLines(outDir.resolve("tangyuan-entities.csv"));
        check(!entityRows.isEmpty() && entityRows.get(0).equals("id,renderer_class,dispatch_calls,actual_draws,total_ns,self_ns,max_ns,avg_ns"),
                "Unexpected tangyuan-entities.csv header: " + entityRows);
        List<String> hudRows = Files.readAllLines(outDir.resolve("tangyuan-hud.csv"));
        check(!hudRows.isEmpty() && hudRows.get(0).equals("id,kind,calls,total_ns,max_ns,avg_ns,alloc_bytes,avg_alloc_bytes"),
                "Unexpected tangyuan-hud.csv header: " + hudRows);

        check(summary.contains("[Vanilla ModelPart GPU Pipeline]"),
                "Missing vanilla summary section:\n" + summary);
        check(summary.contains("armorStandSubmitted=") && summary.contains("bannerSubmitted=")
                        && summary.contains("otherEntitySubmitted=") && summary.contains("otherBeSubmitted=")
                        && summary.contains("modEntitySubmitted=") && summary.contains("modBeSubmitted=")
                        && summary.contains("fastBindHits=") && summary.contains("fullApplyCalls=")
                        && summary.contains("standCache=") && summary.contains("bannerCache="),
                "Missing vanilla target split / fastBind / standCache / bannerCache stats:\n" + summary);
        check(summary.contains("[BakedModel / Item GPU Pipeline]")
                        && summary.contains("itemSubmitted=") && summary.contains("blockModelSubmitted=")
                        && summary.contains("rejectBreakdown=noConsumer:"),
                "Missing BakedModel summary section:\n" + summary);
        check(summary.contains("[Particle GPU Instancing Pipeline]")
                        && summary.contains("shaderParticle=")
                        && summary.contains("fastUniformHits=")
                        && summary.contains("emptySkips=") && summary.contains("fallback=")
                        && summary.contains("lightHits=") && summary.contains("lightMisses="),
                "Missing Particle GPU Instancing summary section:\n" + summary);
        check(summary.contains("[Oculus / Iris Shader GPU Instancing]")
                        && summary.contains("fastBindEnabled=") && summary.contains("residentFastBindHits=")
                        && summary.contains("shadowCull="),
                "Missing Oculus / Iris resident fast-bind / shadowCull summary fields:\n" + summary);
        check(summary.contains("[External Adapters]")
                        && summary.contains("adapter=mock_ext")
                        && summary.contains("submitted=120")
                        && summary.contains("instancingReductionPct=90.00")
                        && summary.contains("extra=mode=test"),
                "Missing External Adapters summary section:\n" + summary);
        check(summary.contains("[HUD 2D GPU Batch Pipeline]")
                        && summary.contains("drawReductionPct=")
                        && summary.contains("deferredFontFlushes=")
                        && summary.contains("deferredFontSaves=")
                        && summary.contains("hotbarHits="),
                "Missing HUD batch summary section:\n" + summary);
        check(summary.contains("[GPU Hi-Z Occlusion Culling]")
                        && summary.contains("skippedFbo=")
                        && summary.contains("culledHiZ=")
                        && summary.contains("culledFrustum=")
                        && summary.contains("cullRatePct=")
                        && summary.contains("entityCpuCulled=")
                        && summary.contains("beCpuCulled=")
                        && summary.contains("boxCpuCulled=")
                        && summary.contains("motionHoldFrames="),
                "Missing Hi-Z occlusion summary section:\n" + summary);
        check(summary.contains("[Overlay Event Fast-Dispatch]")
                        && summary.contains("listenerSkips=")
                        && summary.contains("eventSkips="),
                "Missing Overlay Event Fast-Dispatch section:\n" + summary);
        check(summary.contains("[Top 20 HUD Overlays & Events by totalMs]")
                        && summary.contains("[RenderGuiEvent Listeners]"),
                "Missing HUD profiler summary sections:\n" + summary);
        check(summary.contains("[Top 15 BER by totalMs]")
                        && summary.contains("[Top 15 BER by dispatchCalls]")
                        && summary.contains("[Top 15 Entities by totalMs]"),
                "Missing RenderProfiler summary sections:\n" + summary);

        System.out.println("SessionLifecycleCheck: 5-frame cross-thread save (health=OK), CSV checks, no rebuilds CSV, and incomplete detection passed");
    }
}
