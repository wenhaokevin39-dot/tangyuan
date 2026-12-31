package tangyuan.core;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import java.nio.FloatBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class Checks {
    static final Matrix4f ID=new Matrix4f();
    static Mesh mesh;
    static class TestBackend implements RenderPass.Backend<String,Integer> {
        final List<String> calls=new ArrayList<>();
        final Thread owner=Thread.currentThread();
        final AtomicInteger releases=new AtomicInteger();
        public Integer pack(List<RenderPass.Part> parts,int vertices){
            int n=0;
            for(var part:parts)if(part.positions()!=null)n+=part.positions().length/3;
            assert vertices==n;
            return n;
        }
        public void draw(String key,Integer b,int n,RenderPass.Stats s){
            assert Thread.currentThread()==owner && n==b;
            calls.add(key+n);
            s.draws++;
        }
        public void release(Integer b){releases.incrementAndGet();}
    }
    static void add(RenderPass<String,Integer> pass,String key){
        pass.submit(key,mesh,ID,1,1,1,1,0);
    }
    public static void main(String[] args)throws Exception{
        FloatBuffer raw=FloatBuffer.allocate(24);
        raw.put(5,0.25f);
        raw.position(18);
        mesh=Mesh.build(raw);
        assert mesh.matches(raw) && mesh.equals(Mesh.build(raw));
        raw.put(5,99f);
        assert !mesh.matches(raw) && !mesh.equals(Mesh.build(raw));
        assert raw.position()==18 && mesh.bytes()==96 && mesh.attribute(5)==.25f;
        MeshStore store=new MeshStore();
        MeshHandle handle=new MeshHandle();
        RenderObject<String> first=new RenderObject<>(handle,"vehicle");
        RenderObject<String> second=new RenderObject<>(handle,"lamp");
        Mesh a=store.resolve(first.geometry(),raw,false,96);
        assert store.resolve(second.geometry(),raw,true,96)==a;
        assert store.resolve(handle,raw.duplicate(),false,96)==a;
        assert store.unchanged()==2 && store.builds()==1;
        raw.put(5,0.25f);
        Mesh b=store.resolve(handle,raw,false,96);
        assert b!=a && a.attribute(5)==99 && b.equals(mesh);
        raw.put(5,1.25f);
        assert !store.resolve(handle,raw,true,96).equals(b);
        assert store.trimTo(0)==96 && store.retainedBytes()==0;
        assert store.resolve(handle,raw,false,0)!=null && store.retainedBytes()==0;
        store.clearStats();
        assert store.builds()==0 && store.unchanged()==0;
        for(boolean gpu:new boolean[]{false,true}){
            TestBackend ordered=new TestBackend();
            var strict=new RenderPass<>(Runnable::run,ordered,ID,false,gpu,RenderPass.Order.STRICT);
            add(strict,"a");add(strict,"b");add(strict,"b");add(strict,"a");
            assert strict.finish(5).drawn==4;
            assert ordered.calls.equals(List.of("a3","b6","a3"));
        }
        for(var order:RenderPass.Order.values()){
            List<Mesh> received=new ArrayList<>();
            TestBackend recorder=new TestBackend(){
                @Override public boolean tryResident(String key,List<RenderPass.Part> visible,RenderPass.Stats stats){
                    visible.forEach(p->received.add(p.mesh));
                    return true;
                }
            };
            var q=new RenderPass<>(null,recorder,ID,false,true,order);
            for(Mesh item:List.of(a,b,a))q.submit("shared",item,ID,1,1,1,1,0);
            assert q.finish(1).drawn==3;
            if(order==RenderPass.Order.OPAQUE)assert received.equals(List.of(a,a,b))||received.equals(List.of(b,a,a));
            else assert received.equals(List.of(a,b,a));
        }
        System.out.println("Mesh handles, immutable snapshots, strict order and opaque grouping passed");
        TestBackend backend=new TestBackend();
        var pass=new RenderPass<>(Runnable::run,backend,ID,true);
        add(pass,"a");add(pass,"b");add(pass,"a");
        pass.submit("c",mesh,new Matrix4f().translation(5,0,0),1,1,1,1,0);
        var s=pass.finish(10);
        assert s.parts==4 && s.drawn==3 && s.culled==1 && s.errors==0 && s.vertices==9;
        assert backend.calls.equals(List.of("a6","b3")) && backend.releases.get()==2;
        assert mesh.transform(new Matrix4f().translation(1,2,3),null)[0]==1.25f;
        var compat=new TestBackend();
        var resident=new RenderPass<>(null,compat,ID,true,true);
        add(resident,"accepted");
        resident.submit("outside",mesh,new Matrix4f().translation(9,0,0),1,1,1,1,0);
        var fallback=resident.finish(2);
        assert fallback.errors==0 && fallback.parts==2 && fallback.drawn==1 && fallback.culled==1;
        assert compat.calls.equals(List.of("accepted3")) && compat.releases.get()==1;
        var pending=new ArrayDeque<Runnable>();
        var late=new RenderPass<>(pending::add,backend,ID,false);
        Matrix4f pose=new Matrix4f();
        late.submit("late",mesh,pose,1,1,1,1,0);
        pose.translation(100,0,0);
        s=late.finish(1);
        assert s.timeouts==1 && s.rebuilt==1 && s.drawn==1 && s.taken==1;
        while(!pending.isEmpty())pending.remove().run();
        assert backend.calls.size()==3 && backend.releases.get()==3;
        var partial=new RenderPass<>(pending::add,backend,ID,false);
        add(partial,"mix");add(partial,"mix");add(partial,"mix");
        pending.remove().run();
        var mixed=partial.finish(1);
        assert mixed.taken==2 && mixed.drawn==3 && mixed.rebuilt==1 && mixed.draws==1;
        while(!pending.isEmpty())pending.remove().run();
        assert backend.calls.size()==4 && backend.calls.get(3).equals("mix9");
        // A worker has already entered pack at the deadline. Let its buffer
        // arrive after the render thread has drawn a synchronous replacement.
        var entered=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        var race=new TestBackend(){
            @Override public Integer pack(List<RenderPass.Part> p,int n){
                if(Thread.currentThread()!=owner){
                    entered.countDown();
                    try{resume.await(3,TimeUnit.SECONDS);}catch(InterruptedException e){throw new AssertionError(e);}
                }
                return super.pack(p,n);
            }
        };
        var thread=new AtomicInteger();
        var latePack=Executors.newSingleThreadExecutor();
        try {
            var stalled=new RenderPass<String,Integer>(work->{
                if(thread.getAndIncrement()==0)work.run();
                else {
                    latePack.execute(work);
                    try{assert entered.await(2,TimeUnit.SECONDS);}catch(InterruptedException e){throw new AssertionError(e);}
                }
            },race,ID,false);
            add(stalled,"race");
            s=stalled.finish(1);
            assert s.timeouts==1 && s.draws==1 && s.rebuilt==1;
        } finally {resume.countDown();latePack.shutdown();}
        assert latePack.awaitTermination(2,TimeUnit.SECONDS);
        assert race.releases.get()==2 && race.calls.equals(List.of("race3"));
        var fail=new TestBackend(){
            boolean first=true;
            @Override public Integer pack(List<RenderPass.Part> p,int v){
                if(first){first=false;throw new IllegalStateException();}
                return super.pack(p,v);
            }
        };
        var retry=new RenderPass<>(Runnable::run,fail,ID,false);
        add(retry,"retry");
        s=retry.finish(10);
        assert s.errors==1 && s.rebuilt==1 && s.draws==1;
        var released=new ArrayList<Integer>();
        var cache=new Cache<String,Integer>(ResourceBudget.Domain.HEAP,v->v,released::add);
        cache.put("a",10);cache.put("b",20);cache.get("a");
        assert cache.trimTo(15)==20 && cache.retainedBytes()==10 && released.equals(List.of(20));
        assert cache.trimTo(0)==10 && cache.retainedBytes()==0;
        try(var workers=new WorkerPool(4)){
            for(int i=0;i<200;i++){
                var test=new RenderPass<>(workers,backend,ID,true);
                for(int j=0;j<160;j++)add(test,j%2==0?"left":"right");
                s=test.finish(1000);
                assert s.draws==2 && s.drawn==160 && s.vertices==480 && s.errors==0 && s.timeouts==0;
            }
        }
        System.out.println("Tangyuan core checks passed: 32000 parallel parts, culling, order, timeout, retry, eviction");
        testNormalsAndOverlay();
    }

    static boolean approx(float a,float b){return Math.abs(a-b)<1e-4f;}

    static void testNormalsAndOverlay(){
        // 1. Mesh.build(float[]) parity with FloatBuffer overload
        float[] tri={
            1,0,0, 0,0, -1,0,0,
            0,1,0, 0,1,  1,0,0,
            0,0,1, 1,1,  0,1,0
        };
        Mesh fromArr=Mesh.build(tri);
        Mesh fromBuf=Mesh.build(FloatBuffer.wrap(tri));
        assert fromArr.equals(fromBuf) && fromArr.vertexCount==3;

        // 2. MeshStore.putIfAbsent registers under budget
        MeshStore store=new MeshStore();
        MeshHandle mh=new MeshHandle();
        assert store.putIfAbsent(mh,fromArr,96)==fromArr;
        assert store.retainedBytes()==96 && store.builds()==1;
        assert store.putIfAbsent(mh,fromBuf,96)==fromArr && store.builds()==1;
        assert store.trimTo(0)==96;

        // 3. Identity normal transform
        float[] nId=fromArr.transformNormals(ID);
        assert approx(nId[0],1) && approx(nId[1],0) && approx(nId[2],0);
        assert approx(nId[3],0) && approx(nId[4],1) && approx(nId[5],0);
        assert approx(nId[6],0) && approx(nId[7],0) && approx(nId[8],1);

        // 4. 90 deg Y rotation: (1,0,0) -> (0,0,-1)
        Matrix4f rotY90=new Matrix4f().rotateY((float)(Math.PI/2.0));
        float[] nRot=fromArr.transformNormals(rotY90);
        assert approx(nRot[0],0) && approx(nRot[1],0) && approx(nRot[2],-1);
        assert approx(nRot[3],0) && approx(nRot[4],1) && approx(nRot[5],0);
        assert approx(nRot[6],1) && approx(nRot[7],0) && approx(nRot[8],0);

        // 5. Non-uniform scale (2, 0.5, 1): transpose(inverse(M)) * (s,s,0) = normalize(0.5, 2, 0)
        float invSqrt2=(float)(1.0/Math.sqrt(2.0));
        Mesh diag=Mesh.build(new float[]{
            invSqrt2,invSqrt2,0, 0,0, 0,0,0,
            invSqrt2,invSqrt2,0, 0,0, 1,0,0,
            invSqrt2,invSqrt2,0, 0,0, 0,1,0
        });
        Matrix4f scaleNonUniform=new Matrix4f().scale(2f,0.5f,1f);
        float[] nScale=diag.transformNormals(scaleNonUniform);
        float expectedLen=(float)Math.sqrt(0.5*0.5+2.0*2.0);
        assert approx(nScale[0],0.5f/expectedLen) && approx(nScale[1],2.0f/expectedLen) && approx(nScale[2],0f);

        // 6. Negative mirror (-1,-1,1) and (-1,1,1)
        float[] nMir1=fromArr.transformNormals(new Matrix4f().scale(-1f,-1f,1f));
        assert approx(nMir1[0],-1) && approx(nMir1[1],0) && approx(nMir1[2],0);
        assert approx(nMir1[3],0) && approx(nMir1[4],-1) && approx(nMir1[5],0);
        assert approx(nMir1[6],0) && approx(nMir1[7],0) && approx(nMir1[8],1);
        float[] nMir2=fromArr.transformNormals(new Matrix4f().scale(-1f,1f,1f));
        assert approx(nMir2[0],-1) && approx(nMir2[1],0) && approx(nMir2[2],0);
        assert approx(nMir2[3],0) && approx(nMir2[4],1) && approx(nMir2[5],0);

        // 7. Zero scale (0,0,0): must fall back to raw normal with ZERO NaNs
        float[] nZero=fromArr.transformNormals(new Matrix4f().scale(0f,0f,0f));
        for(float v:nZero)assert !Float.isNaN(v) && !Float.isInfinite(v);
        assert approx(nZero[0],1) && approx(nZero[1],0) && approx(nZero[2],0);

        // 8. Per-instance overlay preservation + transformNormals on CPU fallback path (resident rejected)
        List<Integer> overlays=new ArrayList<>();
        List<float[]> packedNormals=new ArrayList<>();
        RenderPass.Backend<String,Integer> capture=new RenderPass.Backend<>(){
            public Integer pack(List<RenderPass.Part> parts,int vertices){
                for(var p:parts){
                    overlays.add(p.overlay);
                    packedNormals.add(p.normals());
                }
                return vertices;
            }
            public void draw(String key,Integer b,int n,RenderPass.Stats s){s.draws++;}
            public void release(Integer b){}
            @Override public boolean tryResident(String key,List<RenderPass.Part> visible,boolean tn,RenderPass.Stats s){
                assert tn;
                return false; // force CPU fallback
            }
        };
        var rp=new RenderPass<>(null,capture,ID,false,true,RenderPass.Order.OPAQUE,true);
        rp.submit("k",fromArr,rotY90,1,1,1,1,0,12345);
        rp.submit("k",fromArr,ID,1,1,1,1,0,RenderPass.NO_OVERLAY);
        var st=rp.finish(1);
        assert st.drawn==2 && overlays.equals(List.of(12345,RenderPass.NO_OVERLAY));
        assert packedNormals.get(0)!=null && approx(packedNormals.get(0)[2],-1f);
        assert packedNormals.get(1)!=null && approx(packedNormals.get(1)[0],1f);

        // 9. Worker-thread transformNormals path
        overlays.clear();packedNormals.clear();
        var wp=new RenderPass<>(Runnable::run,capture,ID,false,false,RenderPass.Order.MATERIAL,true);
        wp.submit("k",fromArr,rotY90,1,1,1,1,0,98765);
        var ws=wp.finish(10);
        assert ws.drawn==1 && overlays.equals(List.of(98765));
        assert packedNormals.get(0)!=null && approx(packedNormals.get(0)[2],-1f);
        System.out.println("Mesh normal transform, putIfAbsent, per-instance overlay & CPU fallback checks passed");
        testHotPathMathAndPool();
    }

    static void testHotPathMathAndPool(){
        // 1. Verify translate + rotateZYX + scale matches translate + rotate(Quaternionf.rotationZYX) + scale
        Random rng=new Random(0x5EED1234L);
        Matrix4f fast=new Matrix4f(),ref=new Matrix4f();
        org.joml.Quaternionf q=new org.joml.Quaternionf();
        float[] fm=new float[16],rm=new float[16];
        for(int i=0;i<200;i++){
            float x=(rng.nextFloat()-0.5f)*32f;
            float y=(rng.nextFloat()-0.5f)*32f;
            float z=(rng.nextFloat()-0.5f)*32f;
            float rx=(rng.nextFloat()-0.5f)*(float)Math.PI*2f;
            float ry=(rng.nextFloat()-0.5f)*(float)Math.PI*2f;
            float rz=(rng.nextFloat()-0.5f)*(float)Math.PI*2f;
            float sx=0.25f+rng.nextFloat()*3f;
            float sy=0.25f+rng.nextFloat()*3f;
            float sz=0.25f+rng.nextFloat()*3f;
            fast.identity().translate(x/16f,y/16f,z/16f).rotateZYX(rz,ry,rx).scale(sx,sy,sz);
            ref.identity().translate(x/16f,y/16f,z/16f).rotate(q.rotationZYX(rz,ry,rx)).scale(sx,sy,sz);
            fast.get(fm);ref.get(rm);
            // JOML 1.10.5 fast float sin/cos differs slightly between full-angle rotateZYX and half-angle Quaternionf.rotationZYX
            // (max observed unscaled err ~3.3e-5, scaled ~9.9e-5 across 200 full-range poses).
            for(int j=0;j<16;j++)assert Math.abs(fm[j]-rm[j])<1.5e-4f : "matrix mismatch at iter "+i+" idx "+j+": "+fm[j]+" vs "+rm[j];
        }

        // 2. Verify PartPool reuse across rounds + Order.OPAQUE by mesh.id + 1-slot batch cache
        float[] base={0,0,1,0,0, 0,0,0, 0,0,1,0,0, 1,0,0, 0,0,1,0,0, 0,1,0};
        Mesh m1=Mesh.build(base);
        float[] base2=base.clone();base2[5]=0.5f;
        Mesh m2=Mesh.build(base2);
        assert m1.id<m2.id;
        List<Integer> orderIds=new ArrayList<>();
        List<Integer> overlays=new ArrayList<>();
        RenderPass.Backend<String,Integer> rec=new RenderPass.Backend<>(){
            public Integer pack(List<RenderPass.Part> p,int n){return n;}
            public void draw(String k,Integer b,int n,RenderPass.Stats s){}
            public void release(Integer b){}
            @Override public boolean tryResident(String k,List<RenderPass.Part> visible,boolean tn,RenderPass.Stats s){
                for(var p:visible){orderIds.add(p.mesh.id);overlays.add(p.overlay);}
                return true;
            }
        };
        RenderPass.PartPool pool=new RenderPass.PartPool();
        for(int round=0;round<3;round++){
            orderIds.clear();overlays.clear();
            var rp=new RenderPass<>(null,rec,ID,false,true,RenderPass.Order.OPAQUE,true,pool);
            int ovA=round*10+1,ovB=round*10+2,ovC=round*10+3;
            rp.submit("matA",m2,new Matrix4f().translation(round,0,0),1,1,1,1,0,ovA);
            rp.submit("matA",m1,new Matrix4f().translation(round+1,0,0),1,1,1,1,0,ovB);
            rp.submit("matA",m2,new Matrix4f().translation(round+2,0,0),1,1,1,1,0,ovC);
            var st=rp.finish(1);
            pool.reset();
            assert st.drawn==3 && st.errors==0;
            // O(N) insertion-order bucketing: [m2, m1, m2] -> [m2, m2, m1]
            assert orderIds.equals(List.of(m2.id,m2.id,m1.id)) : "unexpected id order "+orderIds;
            assert overlays.equals(List.of(ovA,ovC,ovB)) : "unexpected overlays "+overlays;
        }
        pool.clear();

        // 3. O(N) OPAQUE bucketing with <=16 (10) and >16 (24) distinct meshes (overflow bucket path)
        for(int distinct:new int[]{10,24}){
            Mesh[] ms=new Mesh[distinct];
            for(int i=0;i<distinct;i++){
                float[] v=base.clone();v[5]=i*0.01f;
                ms[i]=Mesh.build(v);
            }
            orderIds.clear();
            var rp=new RenderPass<>(null,rec,ID,false,true,RenderPass.Order.OPAQUE,true,pool);
            // Submit 3 interleaved passes -> 3 * distinct parts
            for(int pass=0;pass<3;pass++){
                for(int i=0;i<distinct;i++){
                    rp.submit("m",ms[(i+pass*3)%distinct],ID,1,1,1,1,0,i);
                }
            }
            var st=rp.finish(1);
            pool.reset();
            assert st.drawn==distinct*3 && st.errors==0 && orderIds.size()==distinct*3;
            // Verify every mesh id forms strictly ONE contiguous run of length 3
            Set<Integer> finishedIds=new HashSet<>();
            int prev=-1,run=0;
            for(int id:orderIds){
                if(id==prev){run++;}
                else{
                    if(prev!=-1){assert run==3 && finishedIds.add(prev) : "broken run for mesh id "+prev+" run="+run;}
                    prev=id;run=1;
                }
            }
            assert run==3 && finishedIds.add(prev) && finishedIds.size()==distinct;
        }

        // 4. Verify RGBA little-endian int packing matches ByteBuffer 4-byte puts exactly
        java.nio.ByteBuffer bb=java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        float[][] colors={{0f,0f,0f,0f},{1f,1f,1f,1f},{1f,0.5f,0.25f,0.75f},{0.123f,0.456f,0.789f,0.999f}};
        for(float[] c:colors){
            bb.clear();
            bb.put((byte)(c[0]*255)).put((byte)(c[1]*255)).put((byte)(c[2]*255)).put((byte)(c[3]*255));
            int expected=bb.getInt(0);
            int packed=((int)(c[0]*255f)&0xFF)
                |(((int)(c[1]*255f)&0xFF)<<8)
                |(((int)(c[2]*255f)&0xFF)<<16)
                |(((int)(c[3]*255f)&0xFF)<<24);
            assert packed==expected : "RGBA pack mismatch: "+Integer.toHexString(packed)+" vs "+Integer.toHexString(expected);
        }
        System.out.println("Hot-path rotateZYX parity, PartPool reuse, O(N) OPAQUE buckets (10 & 24) & RGBA pack passed");
        testRiggedMeshAndFallback();
    }

    static void testRiggedMeshAndFallback(){
        // 4-bone rigged mesh: 1 triangle per bone, all facing +Z
        float[] verts={
            // bone 0: left triangle
            0,0,1, 0,0, -0.5f,0,0,   0,0,1, 0,0, -0.3f,0,0,   0,0,1, 0,0, -0.4f,0.2f,0,
            // bone 1: rotated triangle
            0,0,1, 0,0,  0.0f,0,0,   0,0,1, 0,0,  0.2f,0,0,   0,0,1, 0,0,  0.1f,0.2f,0,
            // bone 2: hidden zero-matrix bone
            0,0,1, 0,0,  0.3f,0,0,   0,0,1, 0,0,  0.5f,0,0,   0,0,1, 0,0,  0.4f,0.2f,0,
            // bone 3: illuminated bone (m03 = 1.0)
            0,0,1, 0,0,  0.6f,0,0,   0,0,1, 0,0,  0.8f,0,0,   0,0,1, 0,0,  0.7f,0.2f,0
        };
        int[] boneIds={0,0,0, 1,1,1, 2,2,2, 3,3,3};
        Mesh rigged=Mesh.buildRigged(verts,boneIds,4);
        assert rigged.isRigged() && rigged.boneCount==4 && rigged.vertexCount==12;
        assert rigged.equals(Mesh.buildRigged(verts,boneIds,4));
        assert !rigged.equals(Mesh.build(verts));
        assert rigged.visible(new Matrix4f().translation(1000,1000,1000),new org.joml.FrustumIntersection(new Matrix4f()));

        // Out-of-range boneId must throw
        try{
            Mesh.buildRigged(verts,new int[]{0,0,0, 1,1,1, 2,2,2, 4,4,4},4);
            throw new AssertionError("expected IllegalArgumentException for out-of-range boneId");
        }catch(IllegalArgumentException expected){}

        float[] palette=new float[4*16];
        // bone 0: translate(+1, +2, +3)
        new Matrix4f().translation(1,2,3).get(palette,0);
        // bone 1: rotateY(+90deg) -> normal (0,0,1) becomes (+1,0,0)
        new Matrix4f().rotateY((float)(Math.PI/2.0)).get(palette,16);
        // bone 2: hidden all-zero matrix
        // bone 3: identity with m03=1.0 illuminated flag
        new Matrix4f().identity().get(palette,48);
        palette[48+3]=1.0f;

        Matrix4f rootPose=new Matrix4f().translation(10,0,0);
        float[] pos=rigged.transformRigged(rootPose,palette,0,4);
        float[] norms=rigged.transformRiggedNormals(rootPose,palette,0,4);

        // bone 0 vertex 0: (-0.5+1+10, 0+2, 0+3) = (10.5, 2, 3)
        assert approx(pos[0],10.5f) && approx(pos[1],2f) && approx(pos[2],3f);
        // bone 1 vertex 3 normal: (0,0,1) rotated +90 deg Y -> (+1,0,0)
        assert approx(norms[3*3],1f) && approx(norms[3*3+1],0f) && approx(norms[3*3+2],0f);
        // bone 2 vertex 6: hidden zero-matrix -> skin = rootPose * 0 = 0 -> (0, 0, 0) with finite fallback normal
        assert approx(pos[6*3],0f) && approx(pos[6*3+1],0f) && approx(pos[6*3+2],0f);
        for(float v:norms)assert !Float.isNaN(v) && !Float.isInfinite(v);
        assert approx(norms[6*3+2],1f);
        // bone 3 illuminated flag check (m03 MUST NOT pollute vertex transform!)
        assert rigged.isBoneIlluminated(9,palette,0);
        assert !rigged.isBoneIlluminated(0,palette,0);
        assert approx(pos[9*3],10.6f) && approx(pos[9*3+1],0f) && approx(pos[9*3+2],0f);

        // PartPool bone arena reuse + CPU fallback via resident reject + OPAQUE bucketing
        List<Integer> seenCounts=new ArrayList<>();
        List<Integer> seenIds=new ArrayList<>();
        List<Boolean> seenGlow=new ArrayList<>();
        RenderPass.Backend<String,Integer> riggedBackend=new RenderPass.Backend<>(){
            public Integer pack(List<RenderPass.Part> parts,int vertices){
                for(var p:parts){
                    seenCounts.add(p.boneCount);
                    seenIds.add(p.mesh.id);
                    seenGlow.add(p.mesh.isBoneIlluminated(9,p.boneStorage,p.boneFloatOffset));
                    assert p.positions()!=null && p.normals()!=null;
                }
                return vertices;
            }
            public void draw(String key,Integer b,int n,RenderPass.Stats s){s.draws++;}
            public void release(Integer b){}
            @Override public boolean tryResidentRigged(String key,List<RenderPass.Part> visible,boolean tn,RenderPass.Stats s){
                return false; // force CPU fallback
            }
        };
        RenderPass.PartPool pool=new RenderPass.PartPool();
        Mesh rigged2=Mesh.buildRigged(verts.clone(),boneIds,4);
        for(int round=0;round<2;round++){
            seenCounts.clear();seenIds.clear();seenGlow.clear();
            var rp=new RenderPass<>(null,riggedBackend,ID,false,true,RenderPass.Order.OPAQUE,true,pool);
            rp.submitRigged("r",rigged,rootPose,palette,4,1,1,1,1,0,RenderPass.NO_OVERLAY);
            rp.submitRigged("r",rigged2,ID,palette,4,1,1,1,1,0,RenderPass.NO_OVERLAY);
            rp.submitRigged("r",rigged,ID,palette,4,1,1,1,1,0,RenderPass.NO_OVERLAY);
            var st=rp.finish(1);
            pool.reset();
            assert st.drawn==3 && st.errors==0 && st.draws==1;
            assert seenCounts.equals(List.of(4,4,4));
            assert seenIds.equals(List.of(rigged.id,rigged.id,rigged2.id));
            assert seenGlow.equals(List.of(true,true,true));
        }
        // Trigger bone arena growth (> 4096 floats) in a single pass
        var bigPass=new RenderPass<>(null,riggedBackend,ID,false,true,RenderPass.Order.OPAQUE,true,pool);
        for(int i=0;i<80;i++){
            bigPass.submitRigged("big",rigged,ID,palette,4,1,1,1,1,0,RenderPass.NO_OVERLAY);
        }
        var bigStats=bigPass.finish(1);
        assert bigStats.drawn==80 && bigStats.errors==0;
        pool.clear();
        System.out.println("Rigged mesh, bone palette pool reuse, growth & CPU fallback checks passed");

        // World frustum relative AABB culling check
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);
        Matrix4f view = new Matrix4f().identity(); // looking down -Z
        FrustumIntersection fi = new FrustumIntersection(new Matrix4f(proj).mul(view));
        double camX = 100.0, camY = 64.0, camZ = -200.0;
        // In front of camera -> visible
        assert fi.testAab((float)(100-1-camX),(float)(64-1-camY),(float)(-215-1-camZ),
                          (float)(100+1-camX),(float)(64+1-camY),(float)(-215+1-camZ));
        // Behind camera -> culled
        assert !fi.testAab((float)(100-1-camX),(float)(64-1-camY),(float)(-180-1-camZ),
                           (float)(100+1-camX),(float)(64+1-camY),(float)(-180+1-camZ));
        // Padded box straddling camera near plane -> visible
        assert fi.testAab((float)(100-8-camX),(float)(64-8-camY),(float)(-200-8-camZ),
                          (float)(100+8-camX),(float)(64+8-camY),(float)(-200+8-camZ));
        System.out.println("World frustum relative AABB culling checks passed");
    }
}
