package tangyuan.api;

import java.nio.FloatBuffer;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;
import tangyuan.EntityPipeline;
import tangyuan.core.RenderPass;

/**
 * Shader-agnostic submission queue backed by Tangyuan's shared EntityPipeline.
 * Exposes zero GL, ShaderInstance, or internal core types.
 */
public final class TangyuanQueue {
    private final EntityPipeline delegate;

    TangyuanQueue(String name, DrawOrder order, boolean transformNormals, boolean frustumCull) {
        RenderPass.Order passOrder = (order == DrawOrder.OPAQUE)
                ? RenderPass.Order.OPAQUE
                : RenderPass.Order.MATERIAL;
        this.delegate = new EntityPipeline(name, passOrder, transformNormals, frustumCull);
    }

    public boolean available() {
        return delegate.available();
    }

    public boolean isResident() {
        return delegate.isResident();
    }

    public boolean canSubmitProjection(Matrix4f projection) {
        return delegate.canSubmitProjection(projection);
    }

    /** Zero-allocation fast path for immutable prebuilt meshes. */
    public boolean submitMeshFast(
            RenderType material,
            TangyuanMesh mesh,
            Matrix4f projection,
            Matrix4f pose,
            float r, float g, float b, float a,
            int light, int overlay,
            long frameId
    ) {
        if (mesh == null) return false;
        return delegate.submitPrebuiltFast(material, mesh.unwrap(), projection, pose, r, g, b, a, light, overlay, frameId);
    }

    /** Zero-allocation fast path for immutable prebuilt meshes with per-instance UV scroll offset. */
    public boolean submitMeshFastUv(
            RenderType material,
            TangyuanMesh mesh,
            Matrix4f projection,
            Matrix4f pose,
            float r, float g, float b, float a,
            int light, int overlay,
            float uOffset, float vOffset,
            long frameId
    ) {
        if (mesh == null) return false;
        return delegate.submitPrebuiltFastUv(material, mesh.unwrap(), projection, pose, r, g, b, a, light, overlay, uOffset, vOffset, frameId);
    }

    /** Zero-allocation fast path for rigid-bone-palette skinned meshes. */
    public boolean submitRiggedFast(
            RenderType material,
            TangyuanRiggedMesh mesh,
            Matrix4f projection,
            Matrix4f rootPose,
            float[] boneMatrices,
            int boneCount,
            float r, float g, float b, float a,
            int light, int overlay,
            long frameId
    ) {
        if (mesh == null) return false;
        return delegate.submitRiggedFast(material, mesh.unwrap(), projection, rootPose,
                boneMatrices, boneCount, r, g, b, a, light, overlay, frameId);
    }

    /** Submits a GPU-evaluated parametric kinetic instance group (API 1.2). */
    public boolean submitKineticGroup(
            RenderType material,
            TangyuanMesh mesh,
            TangyuanKineticGroup group,
            Matrix4f projection,
            Matrix4f baseOriginMat,
            Matrix4f frustumViewProj,
            float ox, float oy, float oz,
            float cullRadius,
            float renderTicks,
            float renderSeconds,
            boolean useLight,
            int bakedLight,
            boolean useOverlay,
            int noOverlay,
            boolean isShadow,
            float shadowMaxDist,
            long frameId
    ) {
        if (!isResident() || group == null || group.instanceCount() <= 0 || mesh == null) return false;
        return delegate.submitKineticGroup(
                material, mesh.unwrap(), group.unwrap(),
                projection, baseOriginMat, frustumViewProj,
                ox, oy, oz, cullRadius,
                renderTicks, renderSeconds,
                useLight, bakedLight,
                useOverlay, noOverlay,
                isShadow, shadowMaxDist, frameId
        );
    }

    /** Submits a dynamic interleaved FloatBuffer keyed by DynamicGeometryKey. */
    public boolean submitDynamicBuffer(
            DynamicGeometryKey key,
            RenderType material,
            FloatBuffer vertices,
            boolean dirty,
            Matrix4f projection,
            Matrix4f pose,
            float r, float g, float b, float a,
            int light
    ) {
        if (key == null || material == null) return false;
        return delegate.submit(key.objectFor(material), vertices, dirty, projection, pose, r, g, b, a, light);
    }

    /** Flushes pending draws and returns a FlushResult, or null when no pass was pending. */
    public FlushResult flush() {
        RenderPass.Stats s = delegate.finishAndReturn();
        if (s == null) return null;
        return new FlushResult(
                s.gpuDraws,
                s.cpuDraws,
                s.instances,
                s.commands,
                s.submitNs,
                s.fastBindHits,
                s.fullApplyCalls,
                s.errors
        );
    }

    public void fail(Throwable error) {
        delegate.fail(error);
    }
}
