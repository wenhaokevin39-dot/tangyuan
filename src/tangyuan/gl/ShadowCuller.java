package tangyuan.gl;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import tangyuan.Settings;
import tangyuan.api.TangyuanWorldContext;

/**
 * Smart Shadow Pass culling for Oculus / Iris shaderpacks.
 *
 * <p>Oculus's Shadow Pass renders every entity within the full shadow radius (often 128-160 blocks)
 * into the shadow map, including tiny underwater fish and distant small entities whose shadows are
 * sub-pixel or completely invisible. Because Main Pass Hi-Z occlusion must NOT cull shadow casters
 * (an occluded object behind a wall can still cast a visible shadow), this culler applies purely
 * geometric, sun-angle-independent rules strictly during {@code PassKind.SHADOW}:
 * <ul>
 *   <li>Local player is never culled.</li>
 *   <li>Tiny underwater entities ({@code isInWater && maxDim < 0.9m}, e.g. cod/tropical fish)
 *       cast negligible underwater shadows and are culled.</li>
 *   <li>Tiny land entities ({@code maxDim < 0.65m}, e.g. items/arrows/XP orbs) are culled
 *       beyond {@code min(24m, maxDist * 0.5)}.</li>
 *   <li>Standard entities ({@code maxDim < 2.2m}) are culled beyond {@code maxDist} (default 48m).</li>
 *   <li>Large entities ({@code maxDim >= 2.2m}, e.g. MTS cars, SBM tanks, bosses) are only culled
 *       beyond {@code maxDist * 2} (default 96m).</li>
 *   <li>Block entities in Shadow Pass are culled beyond {@code maxDist}.</li>
 * </ul>
 */
public final class ShadowCuller {
    public static final int REASON_KEEP = 0;
    public static final int REASON_WATER_TINY = 1;
    public static final int REASON_TINY_DIST = 2;
    public static final int REASON_DIST = 3;

    public static final double WATER_TINY_MAX_DIM = 0.90;
    public static final double TINY_MAX_DIM = 0.65;
    public static final double LARGE_MIN_DIM = 2.20;
    public static final double TINY_MAX_DIST_CAP = 24.0;

    public record Snapshot(
            boolean enabled,
            int maxDist,
            long entTested,
            long entCulled,
            long waterCulled,
            long tinyCulled,
            long distCulled,
            long beTested,
            long beCulled
    ) {}

    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile int maxDist = 48;
    private static volatile boolean distOverrideActive;

    // Live counters
    private static volatile long liveEntTested;
    private static volatile long liveEntCulled;
    private static volatile long liveWaterCulled;
    private static volatile long liveTinyCulled;
    private static volatile long liveDistCulled;
    private static volatile long liveBeTested;
    private static volatile long liveBeCulled;

    // Window counters
    private static volatile long winEntTested;
    private static volatile long winEntCulled;
    private static volatile long winWaterCulled;
    private static volatile long winTinyCulled;
    private static volatile long winDistCulled;
    private static volatile long winBeTested;
    private static volatile long winBeCulled;

    private ShadowCuller() {
    }

    // ---- Pure-Java testable decision math ----

    static int classifyEntityShadow(boolean isLocalPlayer, boolean isInWater, double distSq, double maxDim, double maxDistBlocks) {
        if (isLocalPlayer) return REASON_KEEP;
        if (maxDim >= LARGE_MIN_DIM) {
            double largeLimit = maxDistBlocks * 2.0;
            return (distSq > largeLimit * largeLimit) ? REASON_DIST : REASON_KEEP;
        }
        if (isInWater && maxDim < WATER_TINY_MAX_DIM) {
            return REASON_WATER_TINY;
        }
        if (maxDim < TINY_MAX_DIM) {
            double tinyLimit = Math.min(TINY_MAX_DIST_CAP, maxDistBlocks * 0.5);
            if (distSq > tinyLimit * tinyLimit) {
                return REASON_TINY_DIST;
            }
        }
        return (distSq > maxDistBlocks * maxDistBlocks) ? REASON_DIST : REASON_KEEP;
    }

    static boolean shouldCullBlockEntityShadow(double distSq, double maxDistBlocks) {
        return distSq > maxDistBlocks * maxDistBlocks;
    }

    // ---- Runtime config & telemetry ----

    public static void syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.shadowCullEnabled();
        }
        if (!distOverrideActive) {
            maxDist = Settings.shadowEntityMaxDist();
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static int maxDist() {
        return maxDist;
    }

    public static void setRuntimeEnabled(boolean on) {
        overrideActive = true;
        enabled = on;
        try {
            Settings.SHADOW_CULL.set(on);
        } catch (Throwable ignored) {
        }
    }

    public static void setRuntimeMaxDist(int blocks) {
        int clamped = Math.max(16, Math.min(256, blocks));
        distOverrideActive = true;
        maxDist = clamped;
        try {
            Settings.SHADOW_ENTITY_MAX_DIST.set(clamped);
        } catch (Throwable ignored) {
        }
    }

    public static void beginWindow() {
        winEntTested = 0L;
        winEntCulled = 0L;
        winWaterCulled = 0L;
        winTinyCulled = 0L;
        winDistCulled = 0L;
        winBeTested = 0L;
        winBeCulled = 0L;
    }

    public static void resetLiveCounters() {
        liveEntTested = 0L;
        liveEntCulled = 0L;
        liveWaterCulled = 0L;
        liveTinyCulled = 0L;
        liveDistCulled = 0L;
        liveBeTested = 0L;
        liveBeCulled = 0L;
    }

    public static Snapshot snapshot() {
        return new Snapshot(
                enabled, maxDist,
                winEntTested, winEntCulled, winWaterCulled, winTinyCulled, winDistCulled,
                winBeTested, winBeCulled
        );
    }

    public static long liveEntCulled() { return liveEntCulled; }
    public static long liveBeCulled() { return liveBeCulled; }

    // ---- Hot-path dispatch checks (called from EntityDispatchMixin & BlockEntityDispatchMixin) ----

    /** Returns {@code true} iff this entity should be rendered in the current pass. */
    public static boolean shouldRenderEntity(Entity entity) {
        if (!enabled || entity == null || !TangyuanWorldContext.isShadowPass()) {
            return true;
        }
        liveEntTested++;
        winEntTested++;
        Minecraft mc = Minecraft.m_91087_();
        boolean isPlayer = (mc != null && entity == mc.f_91074_);
        if (isPlayer) return true;

        AABB bb = entity.m_20191_();
        double maxDim;
        double cx, cy, cz;
        if (bb != null) {
            double dx = bb.f_82291_ - bb.f_82288_;
            double dy = bb.f_82292_ - bb.f_82289_;
            double dz = bb.f_82293_ - bb.f_82290_;
            maxDim = Math.max(dx, Math.max(dy, dz));
            cx = (bb.f_82288_ + bb.f_82291_) * 0.5;
            cy = (bb.f_82289_ + bb.f_82292_) * 0.5;
            cz = (bb.f_82290_ + bb.f_82293_) * 0.5;
        } else {
            maxDim = Math.max(entity.m_20205_(), entity.m_20206_());
            cx = entity.m_20185_();
            cy = entity.m_20186_();
            cz = entity.m_20189_();
        }
        double rx = cx - TangyuanWorldContext.cameraX();
        double ry = cy - TangyuanWorldContext.cameraY();
        double rz = cz - TangyuanWorldContext.cameraZ();
        double distSq = rx * rx + ry * ry + rz * rz;

        int reason = classifyEntityShadow(false, entity.m_20069_(), distSq, maxDim, maxDist);
        if (reason == REASON_KEEP) {
            return true;
        }
        liveEntCulled++;
        winEntCulled++;
        if (reason == REASON_WATER_TINY) {
            liveWaterCulled++;
            winWaterCulled++;
        } else if (reason == REASON_TINY_DIST) {
            liveTinyCulled++;
            winTinyCulled++;
        } else {
            liveDistCulled++;
            winDistCulled++;
        }
        return false;
    }

    /** Returns {@code true} iff this block entity should be rendered in the current pass. */
    public static boolean shouldRenderBlockEntity(BlockEntity be) {
        if (!enabled || be == null || !TangyuanWorldContext.isShadowPass()) {
            return true;
        }
        liveBeTested++;
        winBeTested++;
        BlockPos pos = be.m_58899_();
        if (pos == null) return true;
        double rx = (pos.m_123341_() + 0.5) - TangyuanWorldContext.cameraX();
        double ry = (pos.m_123342_() + 0.5) - TangyuanWorldContext.cameraY();
        double rz = (pos.m_123343_() + 0.5) - TangyuanWorldContext.cameraZ();
        double distSq = rx * rx + ry * ry + rz * rz;
        if (shouldCullBlockEntityShadow(distSq, maxDist)) {
            liveBeCulled++;
            winBeCulled++;
            return false;
        }
        return true;
    }
}
