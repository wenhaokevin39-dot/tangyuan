package tangyuan.profile;

import java.util.HashSet;
import net.minecraft.client.renderer.RenderType;
import tangyuan.Tangyuan;

/**
 * Permanent, zero-overhead one-frame diagnostic capture triggered by {@code /tangyuan diag}.
 */
public final class FrameDiag {
    private static volatile boolean armed;
    private static boolean active;
    private static final int MAX_SUBMISSIONS = 48;
    private static final int MAX_DRAWS = 64;
    private static int subCount;
    private static int drawCount;
    private static int flushCount;
    private static final HashSet<String> seenSubs = new HashSet<>(64);

    private FrameDiag() {
    }

    public static void arm() {
        armed = true;
    }

    public static boolean isActive() {
        return active;
    }

    public static void onMainFrameBegin(
            boolean shaderPack,
            boolean separateDraws,
            boolean fastBind,
            boolean hiz,
            boolean standCache,
            String vanillaMode
    ) {
        if (!armed) return;
        armed = false;
        active = true;
        subCount = 0;
        drawCount = 0;
        flushCount = 0;
        seenSubs.clear();
        Tangyuan.LOG.info(
                "[Tangyuan/Diag] === FRAME BEGIN shaderPack={} separateDraws={} fastBind={} hiz={} standCache={} vanillaMode={} ===",
                shaderPack, separateDraws, fastBind, hiz, standCache, vanillaMode
        );
    }

    public static void onMainFrameEnd() {
        if (!active) return;
        Tangyuan.LOG.info(
                "[Tangyuan/Diag] === FRAME END subs={} flushes={} draws={} ===",
                subCount, flushCount, drawCount
        );
        active = false;
        seenSubs.clear();
    }

    public static void recordVanillaSubmit(
            int target,
            RenderType rt,
            String rtName,
            String transType,
            boolean deferred,
            String pipeName,
            boolean hasSprite,
            float r,
            float g,
            float b,
            float a
    ) {
        if (!active || subCount >= MAX_SUBMISSIONS) return;
        String key = target + "|" + (rt == null ? "null" : rt.getClass().getSimpleName())
                + "|" + rtName + "|" + transType + "|" + deferred + "|" + pipeName + "|" + hasSprite + "|" + rt;
        if (!seenSubs.add(key)) return;
        subCount++;
        Tangyuan.LOG.info(
                "[Tangyuan/Diag] SUBMIT target={} pipe={} deferred={} sprite={} rgba=({},{},{},{}) trans={} rtCls={} name={} rt={}",
                target, pipeName, deferred, hasSprite, r, g, b, a, transType,
                rt == null ? "null" : rt.getClass().getSimpleName(), rtName, rt
        );
    }

    public static void recordFlush(String source, String transType, int flushMode, boolean beforeTranslucent) {
        if (!active) return;
        flushCount++;
        Tangyuan.LOG.info(
                "[Tangyuan/Diag] FLUSH #{} src={} trans={} mode={} beforeTrans={}",
                flushCount, source, transType, flushMode, beforeTranslucent
        );
    }

    public static void recordIrisDraw(
            String shaderName,
            int programId,
            boolean isExt,
            boolean residentHit,
            RenderType rt,
            String rtName,
            String transType,
            int itemCount,
            int fbo,
            boolean blendEnabled,
            int blendSrcRgb,
            int blendDstRgb,
            int blendSrcA,
            int blendDstA,
            boolean depthMask,
            int depthFunc,
            boolean cullEnabled,
            boolean beforeTranslucent,
            float r,
            float g,
            float b,
            float a,
            int overlay,
            int light,
            int tex0
    ) {
        if (!active || drawCount >= MAX_DRAWS) return;
        drawCount++;
        Tangyuan.LOG.info(
                "[Tangyuan/Diag] DRAW #{} shader={} prog={} ext={} resHit={} items={} fbo={} blend={}({}/{},{}/{}) depthMask={} depthFunc={} cull={} beforeTrans={} tex0={} rgba=({},{},{},{}) ov={} lt={} trans={} name={} rt={}",
                drawCount, shaderName, programId, isExt, residentHit, itemCount, fbo,
                blendEnabled, blendSrcRgb, blendDstRgb, blendSrcA, blendDstA,
                depthMask, depthFunc, cullEnabled, beforeTranslucent, tex0,
                r, g, b, a, overlay, light, transType, rtName, rt
        );
    }
}
