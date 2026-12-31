package tangyuan;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;
import java.nio.FloatBuffer;
import java.util.List;
import tangyuan.api.TangyuanWorldContext;
import tangyuan.core.*;
import tangyuan.gl.IrisBridge;
import tangyuan.gl.StreamingBackend;

/** Shared NEW_ENTITY triangle backend. Each adapter owns a queue, never a GL context. */
public final class EntityPipeline {
    public static final int FLUSH_ALL = 0;
    public static final int FLUSH_OPAQUE_ONLY = 1;
    public static final int FLUSH_TRANSLUCENT_ONLY = 2;

    private static final MeshStore meshes=new MeshStore();
    private static final StreamingBackend gl=new StreamingBackend();
    private static WorkerPool workers;
    private static boolean glFlushing;
    private static int activeFlushMode = FLUSH_ALL;
    private static final int[] flushModeStack = new int[8];
    private static int flushModeDepth;
    private final RenderPass.Order order;
    private final boolean transformNormals;
    private final boolean frustumCull;
    private RenderPass<RenderType,java.nio.ByteBuffer> pass;
    private long passGeneration=-1;
    private long passFrameId=-1;
    private RenderPass<RenderType,java.nio.ByteBuffer> deferredPass;
    private long deferredPassFrameId=-1;
    private final Matrix4f projection=new Matrix4f();
    private final String name;
    private final RenderPass.PartPool partPool=new RenderPass.PartPool();
    private RenderPass.PartPool deferredPartPool;
    private boolean flushing;
    private static long generation;
    private long disabledAt=-1;
    public EntityPipeline(String name,RenderPass.Order order){
        this(name,order,false,true);
    }
    public EntityPipeline(String name,RenderPass.Order order,boolean transformNormals){
        this(name,order,transformNormals,true);
    }
    public EntityPipeline(String name,RenderPass.Order order,boolean transformNormals,boolean frustumCull){
        this.name=name;this.order=java.util.Objects.requireNonNull(order);
        this.transformNormals=transformNormals;this.frustumCull=frustumCull;
    }
    static List<ResourceBudget> budgets(){return List.of(meshes,gl.budget(),gl.geometry(),gl.irisGeometryBudget());}
    static long meshStoreBytes(){return meshes.retainedBytes();}
    static int meshStoreEntries(){return meshes.size();}
    static long stagingBytes(){return gl.stagingBytes();}
    static boolean isStagingArenaManaged(){return gl.isStagingManaged();}
    public static void releaseFrameStaging(){gl.releaseFrameStaging();}
    public static void beginFlushGroup(){beginFlushGroup(FLUSH_ALL);}
    public static void beginFlushGroup(int mode){
        if(flushModeDepth<flushModeStack.length){
            flushModeStack[flushModeDepth]=activeFlushMode;
        }
        flushModeDepth++;
        activeFlushMode=mode;
        gl.beginResidentFlush();
    }
    public static void endFlushGroup(){
        try{
            gl.endResidentFlush();
        }finally{
            if(flushModeDepth>0){
                flushModeDepth--;
                activeFlushMode=(flushModeDepth<flushModeStack.length)?flushModeStack[flushModeDepth]:FLUSH_ALL;
            }else{
                activeFlushMode=FLUSH_ALL;
            }
        }
    }
    static long vramBytes(){return gl.vramBytes();}
    static void reset(){
        generation++;
        if(workers!=null){workers.close();workers=null;}
        meshes.clearStats();meshes.trimTo(0);gl.reset();
    }
    private void clearStalePasses(){
        if((pass!=null || deferredPass!=null) && passGeneration!=generation){
            pass=null;passFrameId=-1;partPool.clear();
            deferredPass=null;deferredPassFrameId=-1;
            if(deferredPartPool!=null)deferredPartPool.clear();
        }
    }
    public boolean available(){
        clearStalePasses();
        return !flushing && !glFlushing && disabledAt!=generation && Settings.enabled() && gl.supportsCurrentRenderState();
    }
    public boolean isResident(){return gl.resident();}
    public boolean canSubmitProjection(Matrix4f proj){
        clearStalePasses();
        return (pass==null && deferredPass==null) || projection.equals(proj);
    }
    public boolean hasPendingPass(){
        clearStalePasses();
        return pass!=null || deferredPass!=null;
    }
    public void fail(Throwable error){
        if(disabledAt!=generation)Tangyuan.LOG.error(name+" capture disabled until reload",error);
        disabledAt=generation;
    }
    public String name(){return name;}
    public static boolean willRouteToDeferred(RenderType material){return routeToDeferred(material);}
    private static boolean routeToDeferred(RenderType material){
        return TangyuanWorldContext.isSeparateEntityDrawsActive() && IrisBridge.isTranslucentEntityRenderType(material);
    }
    private void ensurePass(Matrix4f proj){
        clearStalePasses();
        if(pass==null || passGeneration!=generation){
            if(passGeneration!=generation){
                partPool.clear();
                if(deferredPartPool!=null)deferredPartPool.clear();
            }
            boolean resident=gl.resident();
            if(!resident && workers==null)workers=new WorkerPool(Settings.workerThreads());
            projection.set(proj);
            gl.projection(projection);
            boolean cull=frustumCull && Settings.frustumCull();
            pass=new RenderPass<>(workers,gl,projection,cull,resident,order,transformNormals,resident?partPool:null);
            passGeneration=generation;
        }
    }
    private void ensureDeferredPass(Matrix4f proj){
        clearStalePasses();
        if(deferredPass==null || passGeneration!=generation){
            if(passGeneration!=generation){
                partPool.clear();
                if(deferredPartPool!=null)deferredPartPool.clear();
            }
            boolean resident=gl.resident();
            if(!resident && workers==null)workers=new WorkerPool(Settings.workerThreads());
            if(resident && deferredPartPool==null)deferredPartPool=new RenderPass.PartPool();
            projection.set(proj);
            gl.projection(projection);
            boolean cull=frustumCull && Settings.frustumCull();
            deferredPass=new RenderPass<>(workers,gl,projection,cull,resident,order,transformNormals,resident?deferredPartPool:null);
            passGeneration=generation;
        }
    }
    private void afterSubmit(RenderPass<RenderType,java.nio.ByteBuffer> p){
        tangyuan.profile.SlowCalls.submitted(name);
        if(TangyuanWorldContext.isShaderPackActive()){
            p.stampLastIrisIds(IrisBridge.currentEntityId(),IrisBridge.currentBlockEntityId(),IrisBridge.currentRenderedItemId());
        }
    }
    /** False leaves ownership with the caller. Finish before changing projection or GL phase. */
    public boolean submit(RenderObject<RenderType> object,FloatBuffer vertices,boolean dirty,Matrix4f proj,
                          Matrix4f pose,float r,float g,float b,float a,int light){
        RenderSystem.assertOnRenderThread();
        if(!available() || object==null || vertices==null || vertices.limit()==0 || vertices.limit()%24!=0
                || proj==null || pose==null || object.material().m_110508_()!=DefaultVertexFormat.f_85812_)return false;
        if(!canSubmitProjection(proj))return false;
        RenderType mat=object.material();
        Mesh mesh=meshes.resolve(object.geometry(),vertices,dirty,Settings.MESH_MIB.get()*1048576L);
        if(routeToDeferred(mat)){
            ensureDeferredPass(proj);
            deferredPass.submit(mat,mesh,pose,r,g,b,a,light);
            afterSubmit(deferredPass);
            return true;
        }
        ensurePass(proj);
        pass.submit(mat,mesh,pose,r,g,b,a,light);
        afterSubmit(pass);
        return true;
    }
    /** Submits a prebuilt immutable Mesh with explicit per-instance overlay. */
    public boolean submit(RenderObject<RenderType> object,Mesh prebuiltMesh,Matrix4f proj,
                          Matrix4f pose,float r,float g,float b,float a,int light,int overlay){
        RenderSystem.assertOnRenderThread();
        if(!available() || object==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                || proj==null || pose==null || object.material().m_110508_()!=DefaultVertexFormat.f_85812_)return false;
        if(!canSubmitProjection(proj))return false;
        RenderType mat=object.material();
        Mesh mesh=meshes.putIfAbsent(object.geometry(),prebuiltMesh,Settings.MESH_MIB.get()*1048576L);
        if(routeToDeferred(mat)){
            ensureDeferredPass(proj);
            deferredPass.submit(mat,mesh,pose,r,g,b,a,light,overlay);
            afterSubmit(deferredPass);
            return true;
        }
        ensurePass(proj);
        pass.submit(mat,mesh,pose,r,g,b,a,light,overlay);
        afterSubmit(pass);
        return true;
    }
    /**
     * Zero-allocation fast path for adapters that have already validated thread,
     * material vertex format, projection, and immutable Mesh ownership.
     */
    public boolean submitPrebuilt(RenderType material,Mesh prebuiltMesh,Matrix4f proj,
                                  Matrix4f pose,float r,float g,float b,float a,int light,int overlay){
        if(!available() || material==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                || proj==null || pose==null)return false;
        if(!canSubmitProjection(proj))return false;
        if(routeToDeferred(material)){
            ensureDeferredPass(proj);
            deferredPass.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay);
            afterSubmit(deferredPass);
            return true;
        }
        ensurePass(proj);
        pass.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay);
        afterSubmit(pass);
        return true;
    }
    /**
     * Per-frame stamped ultra-fast path: skips repeated Settings.enabled(), Matrix4f.equals(),
     * and gl.resident() checks for every limb after the first within the same frameId.
     */
    public boolean submitPrebuiltFast(RenderType material,Mesh prebuiltMesh,Matrix4f proj,
                                      Matrix4f pose,float r,float g,float b,float a,int light,int overlay,long frameId){
        return submitPrebuiltFastUv(material,prebuiltMesh,proj,pose,r,g,b,a,light,overlay,0.0f,0.0f,frameId);
    }
    /**
     * Per-frame stamped ultra-fast path with per-instance UV scroll offset (zero extra instance bytes).
     */
    public boolean submitPrebuiltFastUv(RenderType material,Mesh prebuiltMesh,Matrix4f proj,
                                        Matrix4f pose,float r,float g,float b,float a,int light,int overlay,
                                        float uOffset,float vOffset,long frameId){
        if(routeToDeferred(material)){
            var pending=deferredPass;
            if(pending!=null && passGeneration==generation && deferredPassFrameId==frameId
                    && !flushing && !glFlushing && disabledAt!=generation){
                pending.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay,uOffset,vOffset);
                afterSubmit(pending);
                return true;
            }
            if(!available() || material==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                    || proj==null || pose==null || !canSubmitProjection(proj))return false;
            ensureDeferredPass(proj);
            deferredPassFrameId=frameId;
            deferredPass.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay,uOffset,vOffset);
            afterSubmit(deferredPass);
            return true;
        }
        var pending=pass;
        if(pending!=null && passGeneration==generation && passFrameId==frameId
                && !flushing && !glFlushing && disabledAt!=generation){
            pending.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay,uOffset,vOffset);
            afterSubmit(pending);
            return true;
        }
        if(!available() || material==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                || proj==null || pose==null || !canSubmitProjection(proj))return false;
        ensurePass(proj);
        passFrameId=frameId;
        pass.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay,uOffset,vOffset);
        afterSubmit(pass);
        return true;
    }
    /**
     * Per-frame stamped ultra-fast path with explicit Iris entity/blockEntity/item IDs
     * (used by ArmorStandSnapshotCache replay so shaderpack IPBR armor/trim material IDs
     * remain 100% consistent across recorded and replayed frames).
     */
    public boolean submitPrebuiltFastWithIrisIds(RenderType material,Mesh prebuiltMesh,Matrix4f proj,
                                                 Matrix4f pose,float r,float g,float b,float a,int light,int overlay,long frameId,
                                                 short irisEntityId,short irisBlockEntityId,short irisItemId){
        if(routeToDeferred(material)){
            var pending=deferredPass;
            if(pending!=null && passGeneration==generation && deferredPassFrameId==frameId
                    && !flushing && !glFlushing && disabledAt!=generation){
                pending.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay);
                tangyuan.profile.SlowCalls.submitted(name);
                if(TangyuanWorldContext.isShaderPackActive()){
                    pending.stampLastIrisIds(Short.toUnsignedInt(irisEntityId),Short.toUnsignedInt(irisBlockEntityId),Short.toUnsignedInt(irisItemId));
                }
                return true;
            }
            if(!available() || material==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                    || proj==null || pose==null || !canSubmitProjection(proj))return false;
            ensureDeferredPass(proj);
            deferredPassFrameId=frameId;
            deferredPass.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay);
            tangyuan.profile.SlowCalls.submitted(name);
            if(TangyuanWorldContext.isShaderPackActive()){
                deferredPass.stampLastIrisIds(Short.toUnsignedInt(irisEntityId),Short.toUnsignedInt(irisBlockEntityId),Short.toUnsignedInt(irisItemId));
            }
            return true;
        }
        var pending=pass;
        if(pending!=null && passGeneration==generation && passFrameId==frameId
                && !flushing && !glFlushing && disabledAt!=generation){
            pending.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay);
            tangyuan.profile.SlowCalls.submitted(name);
            if(TangyuanWorldContext.isShaderPackActive()){
                pending.stampLastIrisIds(Short.toUnsignedInt(irisEntityId),Short.toUnsignedInt(irisBlockEntityId),Short.toUnsignedInt(irisItemId));
            }
            return true;
        }
        if(!available() || material==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                || proj==null || pose==null || !canSubmitProjection(proj))return false;
        ensurePass(proj);
        passFrameId=frameId;
        pass.submit(material,prebuiltMesh,pose,r,g,b,a,light,overlay);
        tangyuan.profile.SlowCalls.submitted(name);
        if(TangyuanWorldContext.isShaderPackActive()){
            pass.stampLastIrisIds(Short.toUnsignedInt(irisEntityId),Short.toUnsignedInt(irisBlockEntityId),Short.toUnsignedInt(irisItemId));
        }
        return true;
    }
    /**
     * Per-frame stamped ultra-fast path for rigid-bone-palette skinned meshes.
     */
    public boolean submitRiggedFast(RenderType material,Mesh prebuiltMesh,Matrix4f proj,
                                    Matrix4f pose,float[] boneMatrices,int boneCount,
                                    float r,float g,float b,float a,int light,int overlay,long frameId){
        if(routeToDeferred(material)){
            var pending=deferredPass;
            if(pending!=null && passGeneration==generation && deferredPassFrameId==frameId
                    && !flushing && !glFlushing && disabledAt!=generation){
                pending.submitRigged(material,prebuiltMesh,pose,boneMatrices,boneCount,r,g,b,a,light,overlay);
                afterSubmit(pending);
                return true;
            }
            if(!available() || material==null || prebuiltMesh==null || !prebuiltMesh.isRigged()
                    || prebuiltMesh.vertexCount<=0 || proj==null || pose==null
                    || boneMatrices==null || boneCount<prebuiltMesh.boneCount || boneMatrices.length<boneCount*16
                    || !canSubmitProjection(proj))return false;
            ensureDeferredPass(proj);
            deferredPassFrameId=frameId;
            deferredPass.submitRigged(material,prebuiltMesh,pose,boneMatrices,boneCount,r,g,b,a,light,overlay);
            afterSubmit(deferredPass);
            return true;
        }
        var pending=pass;
        if(pending!=null && passGeneration==generation && passFrameId==frameId
                && !flushing && !glFlushing && disabledAt!=generation){
            pending.submitRigged(material,prebuiltMesh,pose,boneMatrices,boneCount,r,g,b,a,light,overlay);
            afterSubmit(pending);
            return true;
        }
        if(!available() || material==null || prebuiltMesh==null || !prebuiltMesh.isRigged()
                || prebuiltMesh.vertexCount<=0 || proj==null || pose==null
                || boneMatrices==null || boneCount<prebuiltMesh.boneCount || boneMatrices.length<boneCount*16
                || !canSubmitProjection(proj))return false;
        ensurePass(proj);
        passFrameId=frameId;
        pass.submitRigged(material,prebuiltMesh,pose,boneMatrices,boneCount,r,g,b,a,light,overlay);
        afterSubmit(pass);
        return true;
    }
    /**
     * Submits a GPU-evaluated parametric kinetic instance group (API 1.2).
     * Returns {@code false} when resident GPU path is unavailable or arguments are invalid.
     */
    public boolean submitKineticGroup(RenderType material,Mesh prebuiltMesh,KineticGroupData group,
                                      Matrix4f proj,Matrix4f baseOriginMat,Matrix4f frustumViewProj,
                                      float ox,float oy,float oz,float cullRadius,
                                      float renderTicks,float renderSeconds,
                                      boolean useLight,int bakedLight,
                                      boolean useOverlay,int noOverlay,
                                      boolean isShadow,float shadowMaxDist,long frameId){
        if(!available() || !isResident() || material==null || prebuiltMesh==null || prebuiltMesh.vertexCount<=0
                || group==null || group.instanceCount()<=0 || group.isClosed()
                || proj==null || baseOriginMat==null || !canSubmitProjection(proj))return false;
        if(routeToDeferred(material)){
            ensureDeferredPass(proj);
            deferredPassFrameId=frameId;
            deferredPass.submitKinetic(material,prebuiltMesh,group,baseOriginMat,frustumViewProj,
                    ox,oy,oz,cullRadius,renderTicks,renderSeconds,
                    useLight,bakedLight,useOverlay,noOverlay,isShadow,shadowMaxDist);
            afterSubmit(deferredPass);
            return true;
        }
        ensurePass(proj);
        passFrameId=frameId;
        pass.submitKinetic(material,prebuiltMesh,group,baseOriginMat,frustumViewProj,
                ox,oy,oz,cullRadius,renderTicks,renderSeconds,
                useLight,bakedLight,useOverlay,noOverlay,isShadow,shadowMaxDist);
        afterSubmit(pass);
        return true;
    }
    public void finish(){
        finishAndReturn();
    }
    private RenderPass.Stats executePass(RenderPass<RenderType,java.nio.ByteBuffer> pending,RenderPass.PartPool poolToReset){
        flushing=true;
        glFlushing=true;
        try{
            gl.projection(this.projection);
            int soft=Settings.SOFT_MS.get();
            var s=pending.finish(soft==0?Settings.waitTimeoutMs():Math.min(soft,Settings.waitTimeoutMs()));
            s.unchanged=meshes.unchanged();
            s.retained=gl.retainedGeometryBytes();
            s.used=gl.usedGeometryBytes();
            gl.endPass(s);
            Telemetry.record(s,meshes.builds());
            tangyuan.profile.SlowCalls.pipeline(name, s);
            if(s.firstError!=null)fail(s.firstError);
            gl.budget().trimTo(Settings.VBO_MIB.get()*1048576L);
            return s;
        }catch(Throwable e){
            fail(e);
            Telemetry.add("ty_errors",1);
            return null;
        }finally{
            if(!TangyuanWorldContext.isWorldActive()){
                gl.releaseFrameStaging();
            }
            if(poolToReset!=null)poolToReset.reset();
            flushing=false;
            glFlushing=false;
            meshes.clearStats();
        }
    }
    private static RenderPass.Stats mergeStats(RenderPass.Stats a,RenderPass.Stats b){
        if(a==null)return b;
        if(b==null)return a;
        a.parts+=b.parts;
        a.drawn+=b.drawn;
        a.culled+=b.culled;
        a.vertices+=b.vertices;
        a.draws+=b.draws;
        a.uploaded+=b.uploaded;
        a.waitNs+=b.waitNs;
        a.submitNs+=b.submitNs;
        a.timeouts+=b.timeouts;
        a.rebuilt+=b.rebuilt;
        a.errors+=b.errors;
        a.geometryUploads+=b.geometryUploads;
        a.geometryBytes+=b.geometryBytes;
        a.instanceBytes+=b.instanceBytes;
        a.commandBytes+=b.commandBytes;
        a.commands+=b.commands;
        a.hits+=b.hits;
        a.loads+=b.loads;
        a.cpuDraws+=b.cpuDraws;
        a.gpuDraws+=b.gpuDraws;
        a.instances+=b.instances;
        a.binaryDraws+=b.binaryDraws;
        a.shaderRejects+=b.shaderRejects;
        a.stateRejects+=b.stateRejects;
        a.capacityRejects+=b.capacityRejects;
        a.rebuildNs+=b.rebuildNs;
        a.drawNs+=b.drawNs;
        a.taken+=b.taken;
        a.fastBindHits+=b.fastBindHits;
        a.fullApplyCalls+=b.fullApplyCalls;
        if(a.firstError==null)a.firstError=b.firstError;
        return a;
    }
    public RenderPass.Stats finishAndReturn(){
        RenderSystem.assertOnRenderThread();
        clearStalePasses();
        int mode=activeFlushMode;
        RenderPass.Stats out=null;
        if(mode!=FLUSH_TRANSLUCENT_ONLY && pass!=null){
            var pending=pass;
            pass=null;
            passFrameId=-1;
            out=executePass(pending,partPool);
        }
        if(mode!=FLUSH_OPAQUE_ONLY && deferredPass!=null){
            var pending=deferredPass;
            deferredPass=null;
            deferredPassFrameId=-1;
            out=mergeStats(out,executePass(pending,deferredPartPool));
        }
        return out;
    }
}
