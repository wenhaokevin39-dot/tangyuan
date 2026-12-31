package tangyuan.vanilla;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Arrays;
import java.util.IdentityHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.Rotations;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.CompassItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import tangyuan.EntityPipeline;
import tangyuan.Settings;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.Mesh;
import tangyuan.gl.IrisBridge;

/**
 * Self-validating entity-local render snapshot cache for static ArmorStands.
 * Records the exact EntityPipeline / RenderType / Mesh / local-matrix submissions
 * from one validated vanilla ArmorStand render pass, then replays them directly
 * in subsequent frames when all poses, flags, equipment, and consumer invariants hold.
 */
public final class ArmorStandSnapshotCache {
    private static final int MAX_PARTS = 64;
    private static final int MAX_CONSUMERS = 16;
    private static final EquipmentSlot[] SLOTS = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET,
            EquipmentSlot.MAINHAND,
            EquipmentSlot.OFFHAND
    };

    private static volatile boolean enabled = true;
    private static volatile boolean overrideActive;
    private static volatile int snapshotEpoch = 1;

    // Reusable matrix scratch (render thread only)
    private static final Matrix4f BASE_MAT = new Matrix4f();
    private static final Matrix4f INV_BASE_MAT = new Matrix4f();
    private static final Matrix4f LOCAL_MAT = new Matrix4f();
    private static final Matrix4f REPLAY_MAT = new Matrix4f();

    // Active recording state (render thread only)
    private static boolean recording;
    private static boolean recAborted;
    private static ArmorStand recEntity;
    private static int recEpoch;
    private static byte recFlags;
    private static boolean recInvisible;
    private static boolean recSpectator;
    private static float recYRot, recYRotO, recYBodyRot, recYBodyRotO, recYHeadRot, recYHeadRotO;
    private static Rotations recHeadPose, recBodyPose, recLeftArmPose, recRightArmPose, recLeftLegPose, recRightLegPose;
    private static final ItemStack[] recStacks = new ItemStack[6];
    private static final boolean[] recEmpty = new boolean[6];
    private static final Item[] recItems = new Item[6];
    private static final int[] recCounts = new int[6];
    private static final int[] recDamages = new int[6];
    private static final Object[] recTags = new Object[6];
    private static final boolean[] recFoils = new boolean[6];

    private static final VertexConsumer[] seenConsumers = new VertexConsumer[MAX_CONSUMERS];
    private static int seenConsumerCount;
    private static int capturedMask;

    private static final EntityPipeline[] recPipes = new EntityPipeline[MAX_PARTS];
    private static final RenderType[] recRts = new RenderType[MAX_PARTS];
    private static final Mesh[] recMeshes = new Mesh[MAX_PARTS];
    private static final float[] recLocalMats = new float[MAX_PARTS * 16];
    private static final float[] recRgba = new float[MAX_PARTS * 4];
    private static final int[] recOverlays = new int[MAX_PARTS];
    private static final short[] recIrisEntityIds = new short[MAX_PARTS];
    private static final short[] recIrisBlockEntityIds = new short[MAX_PARTS];
    private static final short[] recIrisItemIds = new short[MAX_PARTS];
    private static int recCount;
    private static int recVanillaCount;
    private static int recBakedItemCount;
    private static int recBakedBlockCount;
    private static final IdentityHashMap<Item, Boolean> DYNAMIC_ITEM_CACHE = new IdentityHashMap<>(64);

    // Live telemetry
    private static volatile long liveHits;
    private static volatile long liveMisses;
    private static volatile long liveRecorded;
    private static volatile long liveAborts;

    // Window telemetry
    private static volatile long winHits;
    private static volatile long winMisses;
    private static volatile long winRecorded;
    private static volatile long winAborts;

    public record Stats(boolean enabled, long hits, long misses, long recorded, long aborts) {}

    private static final class Snapshot {
        final int epoch;
        final long recordedFrameId;
        final byte clientFlags;
        final boolean invisible;
        final boolean spectator;
        final float yRot, yRotO, yBodyRot, yBodyRotO, yHeadRot, yHeadRotO;
        final Rotations headPose, bodyPose, leftArmPose, rightArmPose, leftLegPose, rightLegPose;
        final ItemStack[] eqStacks;
        final boolean[] eqEmpty;
        final Item[] eqItems;
        final int[] eqCounts;
        final int[] eqDamages;
        final Object[] eqTags;
        final boolean[] eqFoils;
        final int count;
        final int vanillaCount;
        final int bakedItemCount;
        final int bakedBlockCount;
        final EntityPipeline[] pipes;
        final RenderType[] rts;
        final Mesh[] meshes;
        final float[] localMats;
        final float[] rgba;
        final int[] overlays;
        final short[] irisEntityIds;
        final short[] irisBlockEntityIds;
        final short[] irisItemIds;

        Snapshot(
                int epoch,
                long recordedFrameId,
                byte clientFlags,
                boolean invisible,
                boolean spectator,
                float yRot, float yRotO, float yBodyRot, float yBodyRotO, float yHeadRot, float yHeadRotO,
                Rotations headPose, Rotations bodyPose, Rotations leftArmPose,
                Rotations rightArmPose, Rotations leftLegPose, Rotations rightLegPose,
                ItemStack[] eqStacks, boolean[] eqEmpty, Item[] eqItems,
                int[] eqCounts, int[] eqDamages, Object[] eqTags, boolean[] eqFoils,
                int count, int vanillaCount, int bakedItemCount, int bakedBlockCount,
                EntityPipeline[] pipes, RenderType[] rts, Mesh[] meshes,
                float[] localMats, float[] rgba, int[] overlays,
                short[] irisEntityIds, short[] irisBlockEntityIds, short[] irisItemIds
        ) {
            this.epoch = epoch;
            this.recordedFrameId = recordedFrameId;
            this.clientFlags = clientFlags;
            this.invisible = invisible;
            this.spectator = spectator;
            this.yRot = yRot;
            this.yRotO = yRotO;
            this.yBodyRot = yBodyRot;
            this.yBodyRotO = yBodyRotO;
            this.yHeadRot = yHeadRot;
            this.yHeadRotO = yHeadRotO;
            this.headPose = headPose;
            this.bodyPose = bodyPose;
            this.leftArmPose = leftArmPose;
            this.rightArmPose = rightArmPose;
            this.leftLegPose = leftLegPose;
            this.rightLegPose = rightLegPose;
            this.eqStacks = eqStacks;
            this.eqEmpty = eqEmpty;
            this.eqItems = eqItems;
            this.eqCounts = eqCounts;
            this.eqDamages = eqDamages;
            this.eqTags = eqTags;
            this.eqFoils = eqFoils;
            this.count = count;
            this.vanillaCount = vanillaCount;
            this.bakedItemCount = bakedItemCount;
            this.bakedBlockCount = bakedBlockCount;
            this.pipes = pipes;
            this.rts = rts;
            this.meshes = meshes;
            this.localMats = localMats;
            this.rgba = rgba;
            this.overlays = overlays;
            this.irisEntityIds = irisEntityIds;
            this.irisBlockEntityIds = irisBlockEntityIds;
            this.irisItemIds = irisItemIds;
        }

        boolean allPipesReady(Matrix4f worldProj) {
            for (int i = 0; i < count; i++) {
                EntityPipeline p = pipes[i];
                if (p == null || !p.available() || !p.canSubmitProjection(worldProj)) return false;
            }
            return true;
        }

        boolean matches(ArmorStand as, long frameId, boolean curSpectator) {
            if (epoch != snapshotEpoch) return false;
            if ((frameId - recordedFrameId) >= (120L + (as.m_19879_() & 63))) return false;
            if (packClientFlags(as) != clientFlags) return false;
            if (as.m_20145_() != invisible || curSpectator != spectator) return false;
            if (as.m_146908_() != yRot || as.f_19859_ != yRotO) return false;
            if (as.f_20883_ != yBodyRot || as.f_20884_ != yBodyRotO) return false;
            if (as.f_20885_ != yHeadRot || as.f_20886_ != yHeadRotO) return false;
            if (!rotEq(as.m_31680_(), headPose)) return false;
            if (!rotEq(as.m_31685_(), bodyPose)) return false;
            if (!rotEq(as.m_31688_(), leftArmPose)) return false;
            if (!rotEq(as.m_31689_(), rightArmPose)) return false;
            if (!rotEq(as.m_31691_(), leftLegPose)) return false;
            if (!rotEq(as.m_31694_(), rightLegPose)) return false;
            for (int i = 0; i < 6; i++) {
                ItemStack cur = as.m_6844_(SLOTS[i]);
                boolean curEmpty = cur.m_41619_();
                if (curEmpty != eqEmpty[i]) return false;
                if (curEmpty) continue;
                if (cur != eqStacks[i]
                        || cur.m_41720_() != eqItems[i]
                        || cur.m_41613_() != eqCounts[i]
                        || cur.m_41773_() != eqDamages[i]
                        || cur.m_41783_() != eqTags[i]
                        || cur.m_41790_() != eqFoils[i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private ArmorStandSnapshotCache() {
    }

    // ---- Pure-Java testable helpers ----

    static boolean computeLocalPose(Matrix4f invBase, Matrix4f partPose, Matrix4f dst) {
        if (invBase == null || partPose == null || dst == null) return false;
        dst.set(invBase).mul(partPose);
        return Float.isFinite(dst.m00()) && Float.isFinite(dst.m30())
                && Float.isFinite(dst.m31()) && Float.isFinite(dst.m32());
    }

    static void replayWorldPose(Matrix4f base, float[] localMats, int matOffset, Matrix4f tmpLocal, Matrix4f dst) {
        tmpLocal.set(localMats, matOffset);
        dst.set(base).mul(tmpLocal);
    }

    static boolean isAllConsumersCaptured(int seenCount, int capturedMask) {
        return seenCount > 0 && seenCount <= MAX_CONSUMERS && capturedMask == ((1 << seenCount) - 1);
    }

    // ---- Config / Lifecycle / Telemetry ----

    public static boolean syncFromConfigIfNotOverridden() {
        if (!overrideActive) {
            enabled = Settings.armorStandSnapshotCacheEnabled();
        }
        return enabled;
    }

    public static void setRuntimeEnabled(boolean on) {
        overrideActive = true;
        enabled = on;
        try {
            Settings.ARMOR_STAND_CACHE.set(on);
        } catch (Throwable ignored) {
        }
        invalidateAll();
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static boolean isRecording() {
        return recording && !recAborted;
    }

    public static void invalidateAll() {
        snapshotEpoch++;
        if (snapshotEpoch == 0) snapshotEpoch = 1;
        if (RenderSystem.isOnRenderThread()) {
            resetRecordState();
        }
    }

    public static void beginWindow() {
        winHits = 0L;
        winMisses = 0L;
        winRecorded = 0L;
        winAborts = 0L;
    }

    public static void onEndWorldFrame() {
        if (recording) {
            resetRecordState();
        }
    }

    public static void resetLiveCounters() {
        liveHits = 0L;
        liveMisses = 0L;
        liveRecorded = 0L;
        liveAborts = 0L;
    }

    public static Stats snapshotStats() {
        return new Stats(enabled, winHits, winMisses, winRecorded, winAborts);
    }

    public static long liveHits() { return liveHits; }
    public static long liveMisses() { return liveMisses; }
    public static long liveRecorded() { return liveRecorded; }
    public static long liveAborts() { return liveAborts; }

    private static void resetRecordState() {
        recording = false;
        recAborted = false;
        recEntity = null;
        recCount = 0;
        recVanillaCount = 0;
        recBakedItemCount = 0;
        recBakedBlockCount = 0;
        seenConsumerCount = 0;
        capturedMask = 0;
        Arrays.fill(seenConsumers, null);
        Arrays.fill(recStacks, null);
        Arrays.fill(recItems, null);
        Arrays.fill(recTags, null);
        Arrays.fill(recPipes, null);
        Arrays.fill(recRts, null);
        Arrays.fill(recMeshes, null);
    }

    // ---- Helpers ----

    private static byte packClientFlags(ArmorStand as) {
        return (byte) ((as.m_31666_() ? 1 : 0)
                | (as.m_31671_() ? 2 : 0)
                | (as.m_31674_() ? 4 : 0)
                | (as.m_31677_() ? 8 : 0));
    }

    private static boolean rotEq(Rotations a, Rotations b) {
        return a == b || (a != null && a.equals(b));
    }

    private static boolean isPlayerSpectator(Minecraft mc) {
        return mc != null && mc.f_91074_ != null && mc.f_91074_.m_5833_();
    }

    private static boolean isEligible(EntityRenderDispatcher dispatcher, ArmorStand as, Minecraft mc) {
        if (!enabled || !VanillaModelPipeline.isSnapshotCacheReady()
                || !TangyuanWorldContext.isWorldActive()
                || (TangyuanWorldContext.isShadowPass() && !TangyuanWorldContext.isInShadowPassScope())
                || !RenderSystem.isOnRenderThread()) {
            return false;
        }
        if (as.getClass() != ArmorStand.class || dispatcher.m_114377_()) {
            return false;
        }
        if (as.f_20916_ != 0 || as.f_20919_ != 0 || as.m_21234_() != 0 || as.m_21235_() != 0) {
            return false;
        }
        if (as.m_6060_() || as.m_142038_() || as.m_8077_()
                || as.m_20159_() || as.m_20160_() || as.m_146890_()) {
            return false;
        }
        if (as.f_19797_ < 2) return false;
        if (as.m_9236_() == null || (as.m_9236_().m_46467_() - as.f_31528_) < 6L) return false;
        if (as.f_20883_ != as.f_20884_ || as.m_146908_() != as.f_19859_) return false;
        if (mc != null && mc.m_91314_(as)) return false;

        // Skip dynamic-predicate items (compass/clock) whose BakedModel changes with camera angle or world time.
        // All other equipment (armor, held items, blocks, heads, elytra) is allowed and self-validated via
        // capturedMask + BakedModelPipeline/ItemRenderer abort guards during recording.
        for (int i = 0; i < 6; i++) {
            ItemStack st = as.m_6844_(SLOTS[i]);
            if (!st.m_41619_() && isDynamicVisualItem(st.m_41720_())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDynamicVisualItem(Item item) {
        if (item == null) return false;
        Boolean cached = DYNAMIC_ITEM_CACHE.get(item);
        if (cached != null) return cached;
        boolean dyn = (item instanceof CompassItem);
        if (!dyn) {
            String desc = item.m_5524_();
            if (desc != null && (desc.contains("clock") || desc.contains("compass"))) {
                dyn = true;
            }
        }
        DYNAMIC_ITEM_CACHE.put(item, dyn);
        return dyn;
    }

    // ---- Replay & Recording Entry Points ----

    public static boolean tryReplay(
            EntityRenderDispatcher dispatcher,
            Entity entity,
            double x, double y, double z,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight
    ) {
        if (!enabled || !(entity instanceof ArmorStand as) || !(entity instanceof CachedArmorStand slot)
                || !TangyuanWorldContext.isMainBufferSource(bufferSource)) {
            return false;
        }
        if (recording) {
            abortRecord();
            return false;
        }
        Minecraft mc = Minecraft.m_91087_();
        if (!isEligible(dispatcher, as, mc)) return false;
        Object raw = slot.tangyuan$getRenderSnapshot();
        if (!(raw instanceof Snapshot snap)) {
            return false;
        }
        long frameId = TangyuanWorldContext.frameId();
        long mainFrameId = TangyuanWorldContext.mainFrameId();
        boolean spectator = isPlayerSpectator(mc);
        if (!snap.matches(as, mainFrameId, spectator)) {
            return false;
        }
        Matrix4f worldProj = TangyuanWorldContext.projectionMatrix();
        if (!snap.allPipesReady(worldProj)) {
            return false;
        }
        TangyuanWorldContext.computeModelViewPose(poseStack.m_85850_(), BASE_MAT);
        BASE_MAT.translate((float) x, (float) y, (float) z);
        int count = snap.count;
        EntityPipeline[] pipes = snap.pipes;
        RenderType[] rts = snap.rts;
        Mesh[] meshes = snap.meshes;
        float[] localMats = snap.localMats;
        float[] rgba = snap.rgba;
        int[] overlays = snap.overlays;
        short[] irisEntIds = snap.irisEntityIds;
        short[] irisBeIds = snap.irisBlockEntityIds;
        short[] irisItemIds = snap.irisItemIds;
        boolean shaderOn = TangyuanWorldContext.isShaderPackActive();
        for (int i = 0; i < count; i++) {
            replayWorldPose(BASE_MAT, localMats, i * 16, LOCAL_MAT, REPLAY_MAT);
            int co = i * 4;
            if (shaderOn) {
                pipes[i].submitPrebuiltFastWithIrisIds(
                        rts[i], meshes[i], worldProj, REPLAY_MAT,
                        rgba[co], rgba[co + 1], rgba[co + 2], rgba[co + 3],
                        packedLight, overlays[i], frameId,
                        irisEntIds[i], irisBeIds[i], irisItemIds[i]
                );
            } else {
                pipes[i].submitPrebuiltFast(
                        rts[i], meshes[i], worldProj, REPLAY_MAT,
                        rgba[co], rgba[co + 1], rgba[co + 2], rgba[co + 3],
                        packedLight, overlays[i], frameId
                );
            }
            if (tangyuan.profile.FrameDiag.isActive()) {
                tangyuan.profile.FrameDiag.recordVanillaSubmit(
                        VanillaModelPipeline.TARGET_ARMOR_STAND, rts[i], VanillaModelPipeline.unwrappedName(rts[i]),
                        IrisBridge.transparencyTypeName(rts[i]), EntityPipeline.willRouteToDeferred(rts[i]),
                        pipes[i].name() + "(cache)", false, rgba[co], rgba[co + 1], rgba[co + 2], rgba[co + 3]
                );
            }
        }
        if (snap.vanillaCount > 0) {
            VanillaModelPipeline.recordSnapshotReplaySubmitted(snap.vanillaCount);
        }
        if (snap.bakedItemCount > 0 || snap.bakedBlockCount > 0) {
            BakedModelPipeline.recordSnapshotReplaySubmitted(snap.bakedItemCount, snap.bakedBlockCount);
        }
        winHits++;
        liveHits++;
        return true;
    }

    public static void maybeBeginRecord(
            EntityRenderDispatcher dispatcher,
            Entity entity,
            double x, double y, double z,
            PoseStack poseStack,
            MultiBufferSource bufferSource
    ) {
        if (!enabled || !(entity instanceof ArmorStand as) || !(entity instanceof CachedArmorStand)
                || !TangyuanWorldContext.isMainBufferSource(bufferSource)
                || TangyuanWorldContext.isShadowPass()) {
            return;
        }
        if (recording) {
            abortRecord();
            return;
        }
        Minecraft mc = Minecraft.m_91087_();
        if (!isEligible(dispatcher, as, mc)) return;

        TangyuanWorldContext.computeModelViewPose(poseStack.m_85850_(), BASE_MAT);
        BASE_MAT.translate((float) x, (float) y, (float) z);
        float det = BASE_MAT.determinant();
        if (!Float.isFinite(det) || Math.abs(det) < 1e-8f) {
            return;
        }
        INV_BASE_MAT.set(BASE_MAT).invert();
        if (!Float.isFinite(INV_BASE_MAT.m00()) || !Float.isFinite(INV_BASE_MAT.m30())) {
            return;
        }

        recording = true;
        recAborted = false;
        recEntity = as;
        recEpoch = snapshotEpoch;
        recFlags = packClientFlags(as);
        recInvisible = as.m_20145_();
        recSpectator = isPlayerSpectator(mc);
        recYRot = as.m_146908_();
        recYRotO = as.f_19859_;
        recYBodyRot = as.f_20883_;
        recYBodyRotO = as.f_20884_;
        recYHeadRot = as.f_20885_;
        recYHeadRotO = as.f_20886_;
        recHeadPose = as.m_31680_();
        recBodyPose = as.m_31685_();
        recLeftArmPose = as.m_31688_();
        recRightArmPose = as.m_31689_();
        recLeftLegPose = as.m_31691_();
        recRightLegPose = as.m_31694_();
        for (int i = 0; i < 6; i++) {
            ItemStack st = as.m_6844_(SLOTS[i]);
            boolean empty = st.m_41619_();
            recStacks[i] = st;
            recEmpty[i] = empty;
            recItems[i] = empty ? null : st.m_41720_();
            recCounts[i] = empty ? 0 : st.m_41613_();
            recDamages[i] = empty ? 0 : st.m_41773_();
            recTags[i] = empty ? null : st.m_41783_();
            recFoils[i] = !empty && st.m_41790_();
        }
        recCount = 0;
        recVanillaCount = 0;
        recBakedItemCount = 0;
        recBakedBlockCount = 0;
        seenConsumerCount = 0;
        capturedMask = 0;
        winMisses++;
        liveMisses++;
    }

    public static void onGetBuffer(VertexConsumer consumer) {
        if (!recording || recAborted || consumer == null) return;
        for (int i = 0; i < seenConsumerCount; i++) {
            if (seenConsumers[i] == consumer) return;
        }
        if (seenConsumerCount >= MAX_CONSUMERS) {
            recAborted = true;
            return;
        }
        seenConsumers[seenConsumerCount++] = consumer;
    }

    public static void markConsumerCaptured(VertexConsumer inner) {
        if (!recording || recAborted || inner == null) return;
        for (int i = 0; i < seenConsumerCount; i++) {
            if (seenConsumers[i] == inner) {
                capturedMask |= (1 << i);
                return;
            }
        }
    }

    public static void recordPart(
            EntityPipeline pipe,
            RenderType rt,
            Mesh mesh,
            Matrix4f submittedPose,
            float r, float g, float b, float a,
            int overlay
    ) {
        if (!recording || recAborted) return;
        if (recCount >= MAX_PARTS || pipe == null || rt == null || mesh == null) {
            recAborted = true;
            return;
        }
        if (!computeLocalPose(INV_BASE_MAT, submittedPose, LOCAL_MAT)) {
            recAborted = true;
            return;
        }
        int i = recCount++;
        recPipes[i] = pipe;
        recRts[i] = rt;
        recMeshes[i] = mesh;
        LOCAL_MAT.get(recLocalMats, i * 16);
        int co = i * 4;
        recRgba[co] = r;
        recRgba[co + 1] = g;
        recRgba[co + 2] = b;
        recRgba[co + 3] = a;
        recOverlays[i] = overlay;
        if (TangyuanWorldContext.isShaderPackActive()) {
            recIrisEntityIds[i] = (short) IrisBridge.currentEntityId();
            recIrisBlockEntityIds[i] = (short) IrisBridge.currentBlockEntityId();
            recIrisItemIds[i] = (short) IrisBridge.currentRenderedItemId();
        } else {
            recIrisEntityIds[i] = 0;
            recIrisBlockEntityIds[i] = 0;
            recIrisItemIds[i] = 0;
        }
        recVanillaCount++;
    }

    public static void recordBakedPart(
            EntityPipeline pipe,
            RenderType rt,
            Mesh mesh,
            Matrix4f submittedPose,
            float r, float g, float b, float a,
            int overlay,
            boolean isItem
    ) {
        if (!recording || recAborted) return;
        if (recCount >= MAX_PARTS || pipe == null || rt == null || mesh == null) {
            recAborted = true;
            return;
        }
        if (!computeLocalPose(INV_BASE_MAT, submittedPose, LOCAL_MAT)) {
            recAborted = true;
            return;
        }
        int i = recCount++;
        recPipes[i] = pipe;
        recRts[i] = rt;
        recMeshes[i] = mesh;
        LOCAL_MAT.get(recLocalMats, i * 16);
        int co = i * 4;
        recRgba[co] = r;
        recRgba[co + 1] = g;
        recRgba[co + 2] = b;
        recRgba[co + 3] = a;
        recOverlays[i] = overlay;
        if (TangyuanWorldContext.isShaderPackActive()) {
            recIrisEntityIds[i] = (short) IrisBridge.currentEntityId();
            recIrisBlockEntityIds[i] = (short) IrisBridge.currentBlockEntityId();
            recIrisItemIds[i] = (short) IrisBridge.currentRenderedItemId();
        } else {
            recIrisEntityIds[i] = 0;
            recIrisBlockEntityIds[i] = 0;
            recIrisItemIds[i] = 0;
        }
        if (isItem) recBakedItemCount++;
        else recBakedBlockCount++;
    }

    public static void abortRecord() {
        if (recording) {
            recAborted = true;
        }
    }

    public static void endRecordIfActive(Entity entity) {
        if (!recording || entity != recEntity) return;
        try {
            if (!recAborted && recCount > 0 && recEpoch == snapshotEpoch
                    && isAllConsumersCaptured(seenConsumerCount, capturedMask)) {
                int n = recCount;
                Snapshot snap = new Snapshot(
                        recEpoch,
                        TangyuanWorldContext.mainFrameId(),
                        recFlags,
                        recInvisible,
                        recSpectator,
                        recYRot, recYRotO, recYBodyRot, recYBodyRotO, recYHeadRot, recYHeadRotO,
                        recHeadPose, recBodyPose, recLeftArmPose,
                        recRightArmPose, recLeftLegPose, recRightLegPose,
                        recStacks.clone(), recEmpty.clone(), recItems.clone(),
                        recCounts.clone(), recDamages.clone(), recTags.clone(), recFoils.clone(),
                        n, recVanillaCount, recBakedItemCount, recBakedBlockCount,
                        Arrays.copyOf(recPipes, n),
                        Arrays.copyOf(recRts, n),
                        Arrays.copyOf(recMeshes, n),
                        Arrays.copyOf(recLocalMats, n * 16),
                        Arrays.copyOf(recRgba, n * 4),
                        Arrays.copyOf(recOverlays, n),
                        Arrays.copyOf(recIrisEntityIds, n),
                        Arrays.copyOf(recIrisBlockEntityIds, n),
                        Arrays.copyOf(recIrisItemIds, n)
                );
                ((CachedArmorStand) recEntity).tangyuan$setRenderSnapshot(snap);
                winRecorded++;
                liveRecorded++;
            } else {
                winAborts++;
                liveAborts++;
            }
        } finally {
            resetRecordState();
        }
    }
}
