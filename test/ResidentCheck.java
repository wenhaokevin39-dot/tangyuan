package tangyuan.gl;

import java.nio.*;
import java.util.*;
import java.util.zip.*;
import java.nio.charset.StandardCharsets;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import tangyuan.core.*;
import tangyuan.core.RenderPass.*;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL43C.*;

public class ResidentCheck implements Backend<String,Integer> {
    static ZipFile vanilla,mts;
    static String read(ZipFile jar,String name)throws Exception{
        try(var stream=jar.getInputStream(jar.getEntry(name))){
            return new String(stream.readAllBytes(),StandardCharsets.UTF_8);
        }
    }
    static int compile(int type,String name)throws Exception{
        String src=read(name.startsWith("mts")?mts:vanilla,"assets/"+(name.startsWith("mts")?"mts":"minecraft")+"/shaders/core/"+name);
        for(String h:List.of("light","fog"))src=src.replace("#moj_import <"+h+".glsl>",
            read(vanilla,"assets/minecraft/shaders/include/"+h+".glsl").replaceAll("(?m)^#version.*",""));
        int id=glCreateShader(type);glShaderSource(id,src);glCompileShader(id);
        if(glGetShaderi(id,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(id));
        return id;
    }
    int vertex,fragment,borrows;
    final Resident gpu=new Resident(System.err::println,System.out::println,(original,scratch)->{
        assert original==this.program && scratch!=original;
        borrows++;
        glAttachShader(scratch,vertex);glAttachShader(scratch,fragment);
    });
    int program;
    public Integer pack(List<Part> p,int n){throw new AssertionError("unexpected fallback");}
    public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
    public void release(Integer i){}
    public boolean tryResident(String key,List<Part> parts,Stats s){
        return gpu.draw(program,parts,0,4096,s);
    }
    void run(String name,String mode)throws Exception{
        program=glCreateProgram();
        glProgramParameteri(program,GL_PROGRAM_BINARY_RETRIEVABLE_HINT,GL_TRUE);
        vertex=compile(GL_VERTEX_SHADER,name+".vsh");
        fragment=compile(GL_FRAGMENT_SHADER,name+".fsh");
        glAttachShader(program,vertex);glAttachShader(program,fragment);
        glLinkProgram(program);
        if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
        boolean binary=!mode.equals("attached");
        if(binary){
            int original=program;
            program=BinaryProbe.restore(original,mode);
            glDeleteProgram(original);
            assert glGetProgrami(program,GL_ATTACHED_SHADERS)==0;
            assert glGetProgrami(program,GL_LINK_STATUS)==GL_TRUE;
            try{
                new Variant(program,null).close();
                throw new AssertionError("missing stages must fail safely");
            }catch(IllegalArgumentException expected){}
        }
        glUseProgram(program);
        for(String k:List.of("ModelViewMat","ProjMat"))
            glUniformMatrix4fv(glGetUniformLocation(program,k),false,new Matrix4f().get(new float[16]));
        glUniformMatrix3fv(glGetUniformLocation(program,"IViewRotMat"),false,new float[]{1,0,0,0,1,0,0,0,1});
        glUniform4f(glGetUniformLocation(program,"ColorModulator"),1,1,1,1);
        for(int i=0;i<2;i++)glUniform3f(glGetUniformLocation(program,"Light"+i+"_Direction"),0,0,1);
        glUniform1f(glGetUniformLocation(program,"FogStart"),2);
        glUniform1f(glGetUniformLocation(program,"FogEnd"),4);
        float[] triangle={0,0,1,0,0,-.25f,-.5f,0, 0,0,1,0,0,.25f,-.5f,0, 0,0,1,0,0,0,.5f,0};
        Mesh one=Mesh.build(FloatBuffer.wrap(triangle)),two=one;
        triangle[5]=-.2f;
        Mesh other=Mesh.build(FloatBuffer.wrap(triangle));
        for(int frame=0;frame<3;frame++){
            glClear(GL_COLOR_BUFFER_BIT);
            RenderPass<String,Integer> pass=new RenderPass<>(null,this,new Matrix4f(),true,true);
            pass.submit("rt",one,new Matrix4f().translation(-.625f,0,0),1,0,0,1,0);
            pass.submit("rt",two,new Matrix4f(),0,1,0,1,0);
            pass.submit("rt",other,new Matrix4f().translation(.625f,0,0),0,0,1,1,0);
            pass.submit("rt",one,new Matrix4f().translation(5,0,0),1,1,1,1,0);
            Stats s=pass.finish(1);
            if(s.firstError!=null)throw new AssertionError(s.firstError);
            assert s.commands==2 && s.instances==3 && s.draws==1 && s.culled==1;
            assert s.binaryDraws==(binary?1:0);
            assert borrows==(binary?(frame==2?2:1):0);
            assert glGetProgrami(program,GL_ATTACHED_SHADERS)==(binary?0:2);
            assert s.geometryBytes==(frame==1?0:144) && s.uploaded==s.geometryBytes+260;
            assert glGetInteger(GL_CURRENT_PROGRAM)==program && glGetInteger(GL_VERTEX_ARRAY_BINDING)==0;
            for(int pixel=0;pixel<3;pixel++){
                ByteBuffer rgb=BufferUtils.createByteBuffer(4);
                glReadPixels(12+pixel*20,32,1,1,GL_RGBA,GL_UNSIGNED_BYTE,rgb);
                for(int ch=0;ch<3;ch++)if(Byte.toUnsignedInt(rgb.get(ch))!=(ch==pixel?255:0))
                    throw new AssertionError(name+" pixel "+pixel+" rgba="+Integer.toHexString(rgb.getInt(0)));
            }
            int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);
            if(frame==1)assert gpu.trimTo(0)==4096;
        }
        gpu.close();glUseProgram(0);glDeleteProgram(program);
        assert glIsShader(vertex) && glIsShader(fragment);
        glDeleteShader(vertex);glDeleteShader(fragment);
        System.out.println(mode+" "+name+" pixel, MDI, reuse, trim passed");
    }
    void runNormalTransformAndOverlay(String name,String mode)throws Exception{
        program=glCreateProgram();
        glProgramParameteri(program,GL_PROGRAM_BINARY_RETRIEVABLE_HINT,GL_TRUE);
        vertex=compile(GL_VERTEX_SHADER,name+".vsh");
        fragment=compile(GL_FRAGMENT_SHADER,name+".fsh");
        glAttachShader(program,vertex);glAttachShader(program,fragment);
        glLinkProgram(program);
        if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
        boolean binary=!mode.equals("attached");
        if(binary){
            int original=program;
            program=BinaryProbe.restore(original,mode);
            glDeleteProgram(original);
            assert glGetProgrami(program,GL_ATTACHED_SHADERS)==0;
        }
        glUseProgram(program);
        for(String k:List.of("ModelViewMat","ProjMat"))
            glUniformMatrix4fv(glGetUniformLocation(program,k),false,new Matrix4f().get(new float[16]));
        glUniformMatrix3fv(glGetUniformLocation(program,"IViewRotMat"),false,new float[]{1,0,0,0,1,0,0,0,1});
        glUniform4f(glGetUniformLocation(program,"ColorModulator"),1,1,1,1);
        // Strong asymmetric directional light along +X so rotating a +Z normal to +X dramatically changes lit brightness!
        glUniform3f(glGetUniformLocation(program,"Light0_Direction"),1,0,0);
        glUniform3f(glGetUniformLocation(program,"Light1_Direction"),1,0,0);
        glUniform1f(glGetUniformLocation(program,"FogStart"),10);
        glUniform1f(glGetUniformLocation(program,"FogEnd"),20);
        int s1Loc=glGetUniformLocation(program,"Sampler1");
        if(s1Loc>=0)glUniform1i(s1Loc,1);

        // Two quads facing +Z (0,0,1). Left = unrotated (normal +Z, perpendicular to light -> darker).
        // Right = rotated so normal aims toward +X (lit brighter!).
        // Using a 3D wedge facing +Z and rotated 45 deg around Y keeps it front-facing on screen while rotating normal toward +X!
        float[] tri={0,0,1,0,0,-.35f,-.5f,0, 0,0,1,0,0,.35f,-.5f,0, 0,0,1,0,0,0,.5f,0};
        Mesh mA=Mesh.build(tri);
        float[] triB=tri.clone();triB[5]=-.34f;
        Mesh mB=Mesh.build(triB);
        Matrix4f unrot=new Matrix4f().translation(-.5f,0,0);
        Matrix4f rotLit=new Matrix4f().translation(.5f,0,0).rotateY((float)(Math.PI/3.0)); // +Z rotates toward +X by sin(60deg)

        // 1. Render with transformNormal=false (MTS mode) on SAME source program ID
        glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        Stats sFalse=new Stats();
        var passFalse=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return gpu.draw(program,parts,tn,4096,s);
            }
        },new Matrix4f(),false,true,Order.OPAQUE,false);
        passFalse.submit("rt",mA,unrot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        passFalse.submit("rt",mB,rotLit,1,1,1,1,0,RenderPass.NO_OVERLAY);
        sFalse=passFalse.finish(1);
        if(sFalse.firstError!=null)throw new AssertionError(sFalse.firstError);
        assert sFalse.geometryUploads==1 && sFalse.loads==2 : "two misses must share one upload";
        assert sFalse.draws==1 && sFalse.binaryDraws==(binary?1:0);
        int lumLeftFalse=readLum(16,32),lumRightFalse=readLum(48,32);

        // 2. Render with transformNormal=true (Vanilla ModelPart mode) on SAME source program ID!
        // Also test Order.OPAQUE merging repeated meshes + distinct per-instance overlay!
        glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        var passTrue=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return gpu.draw(program,parts,tn,4096,s);
            }
        },new Matrix4f(),false,true,Order.OPAQUE,true);
        // Submit unrot + rotLit with per-instance overlay (NO_OVERLAY vs hit-flash overlay 0 | (3 << 16))
        passTrue.submit("rt",mA,unrot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        passTrue.submit("rt",mB,rotLit,1,1,1,1,0,3<<16);
        passTrue.submit("rt",mA,rotLit,1,1,1,1,0,RenderPass.NO_OVERLAY);
        Stats sTrue=passTrue.finish(1);
        if(sTrue.firstError!=null)throw new AssertionError(sTrue.firstError);
        assert sTrue.geometryUploads==0 && sTrue.loads==0 : "hot pass should not upload";
        assert sTrue.draws==1 && sTrue.instances==3 && sTrue.commands<sTrue.instances
            : name+" OPAQUE merge expected commands<instances, got "+sTrue.commands+"/"+sTrue.instances;
        assert sTrue.binaryDraws==(binary?1:0);
        int lumLeftTrue=readLum(16,32),lumRightTrue=readLum(48,32);
        // With transformNormal=false, both triangles share raw normal (0,0,1) -> equal brightness!
        assert Math.abs(lumLeftFalse-lumRightFalse)<=2
            : name+" expected equal brightness when transformNormal=false: "+lumLeftFalse+" vs "+lumRightFalse;
        // With transformNormal=true, rotated triangle faces Light0=(1,0,0) -> strictly brighter!
        assert lumRightTrue>lumLeftTrue+40
            : name+" expected rotated normal to brighten pixel when transformNormal=true: left="+lumLeftTrue+" right="+lumRightTrue;
        int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);
        gpu.close();glUseProgram(0);glDeleteProgram(program);
        glDeleteShader(vertex);glDeleteShader(fragment);
        System.out.println(mode+" "+name+" coexist+transformNormal+OPAQUE+overlay passed (false:"+lumLeftFalse+"/"+lumRightFalse+" true:"+lumLeftTrue+"/"+lumRightTrue+" cmds:"+sTrue.commands+"/"+sTrue.instances+")");
    }
    private static int readLum(int x,int y){
        ByteBuffer rgb=BufferUtils.createByteBuffer(4);
        glReadPixels(x,y,1,1,GL_RGBA,GL_UNSIGNED_BYTE,rgb);
        return Byte.toUnsignedInt(rgb.get(0))+Byte.toUnsignedInt(rgb.get(1))+Byte.toUnsignedInt(rgb.get(2));
    }
    // Same part/byte totals as the observed M2HB. Verify across page boundaries,
    // including raw pointer writes (Iris), a large standalone mesh and a nonzero offset.
    private static void checkUploadPages() {
        int buffer = glGenBuffers();
        glBindBuffer(GL_ARRAY_BUFFER, buffer);
        try (StagingArena staging = new StagingArena()) {
            var slot = staging.newSlot();
            var batch = new GeometryBatch();
            int base = 96, total = 2543 * 864, large = 600 * 1024;
            glBufferData(GL_ARRAY_BUFFER, base + total + large, GL_STREAM_DRAW);
            Stats s = new Stats();
            batch.begin(total);
            int offset = base;
            for (int i = 0; i < 1657; i++) {
                int bytes = i < 886 ? 1728 : 864;
                ByteBuffer page = batch.append(slot, offset, bytes, s);
                int start = page.position();
                for (int j = 0; j < bytes; j += 4) {
                    if ((i & 1) == 0) page.putInt(offset + j);
                    else page.putInt(start + j, offset + j);
                }
                page.position(start + bytes);
                offset += bytes;
            }
            batch.flush(s);
            assert offset == base + total && s.geometryUploads == 5 : s.geometryUploads;
            batch.begin(large);
            ByteBuffer big = batch.append(slot, offset, large, s);
            for (int j = 0; j < large; j += 4) big.putInt(offset + j);
            batch.flush(s);
            ByteBuffer read = BufferUtils.createByteBuffer(total + large);
            glGetBufferSubData(GL_ARRAY_BUFFER, base, read);
            for (int i = 0; i < read.capacity(); i += 4) assert read.getInt(i) == i + base : i;
            assert s.geometryUploads == 6 && glGetError() == GL_NO_ERROR;
            System.out.println("GeometryBatch: 1657 parts / 2197152 bytes -> 5 uploads, oversized mesh and full readback passed");
        } finally {
            glDeleteBuffers(buffer);
        }
    }

    public static void main(String[] args)throws Exception{
        vanilla=new ZipFile(args[0]);mts=new ZipFile(args[1]);
        if(!glfwInit())throw new AssertionError();
        glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR,4);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR,6);
        glfwWindowHint(GLFW_OPENGL_PROFILE,GLFW_OPENGL_CORE_PROFILE);
        glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT,GLFW_TRUE);
        long win=glfwCreateWindow(64,64,"Tangyuan",0,0);
        if(win==0)throw new AssertionError();
        try{
            glfwMakeContextCurrent(win);GL.createCapabilities();
            checkUploadPages();
            System.out.println(glGetString(GL_RENDERER)+" "+glGetString(GL_VERSION));
            glActiveTexture(GL_TEXTURE0);
            int tex=glGenTextures();glBindTexture(GL_TEXTURE_2D,tex);
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{-1});
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
            glActiveTexture(GL_TEXTURE1);
            int ov=glGenTextures();glBindTexture(GL_TEXTURE_2D,ov);
            int[] ovData=new int[16*16];Arrays.fill(ovData,0xFF000000); // alpha=1 (no overlay flash)
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,16,16,0,GL_RGBA,GL_UNSIGNED_BYTE,ovData);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
            glActiveTexture(GL_TEXTURE0);
            glViewport(0,0,64,64);
            var modes=new ArrayList<>(List.of("attached","binary"));
            if(args.length>2)modes.add("cache-interface");
            for(String mode:modes){
                if(mode.equals("cache-interface"))BinaryProbe.readCache(args[2]);
                for(String name:List.of("mts_entity_lights","mts_entity_cutout_noshadows","rendertype_entity_cutout",
                    "rendertype_entity_cutout_no_cull","rendertype_entity_translucent","rendertype_entity_translucent_cull"))
                    new ResidentCheck().run(name,mode);
            }
            for(String mode:List.of("attached","binary")){
                for(String name:List.of("rendertype_entity_cutout_no_cull","rendertype_entity_solid","rendertype_entity_no_outline"))
                    new ResidentCheck().runNormalTransformAndOverlay(name,mode);
                new ResidentCheck().runArmorAndEntityAlternation(mode);
                new ResidentCheck().runGlintAndUniformSource(mode);
                new ResidentCheck().runEyesShader(mode);
                new ResidentCheck().runFastBindLifecycle(mode);
                new ResidentCheck().runItemEntityTranslucentCull(mode);
                new ResidentCheck().runRiggedSkinning(mode);
            }
        }finally{glfwDestroyWindow(win);glfwTerminate();vanilla.close();mts.close();}
    }
    private int linkProgram(String name,String mode,int[] outShaders)throws Exception{
        int prog=glCreateProgram();
        glProgramParameteri(prog,GL_PROGRAM_BINARY_RETRIEVABLE_HINT,GL_TRUE);
        int vs=compile(GL_VERTEX_SHADER,name+".vsh");
        int fs=compile(GL_FRAGMENT_SHADER,name+".fsh");
        outShaders[0]=vs;outShaders[1]=fs;
        glAttachShader(prog,vs);glAttachShader(prog,fs);
        glLinkProgram(prog);
        if(glGetProgrami(prog,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(prog));
        if(!mode.equals("attached")){
            int orig=prog;
            prog=BinaryProbe.restore(orig,mode);
            glDeleteProgram(orig);
            assert glGetProgrami(prog,GL_ATTACHED_SHADERS)==0;
        }
        glUseProgram(prog);
        for(String k:List.of("ModelViewMat","ProjMat"))
            glUniformMatrix4fv(glGetUniformLocation(prog,k),false,new Matrix4f().get(new float[16]));
        int ivLoc=glGetUniformLocation(prog,"IViewRotMat");
        if(ivLoc>=0)glUniformMatrix3fv(ivLoc,false,new float[]{1,0,0,0,1,0,0,0,1});
        glUniform4f(glGetUniformLocation(prog,"ColorModulator"),1,1,1,1);
        glUniform3f(glGetUniformLocation(prog,"Light0_Direction"),1,0,0);
        glUniform3f(glGetUniformLocation(prog,"Light1_Direction"),1,0,0);
        glUniform1f(glGetUniformLocation(prog,"FogStart"),10);
        glUniform1f(glGetUniformLocation(prog,"FogEnd"),20);
        int s1Loc=glGetUniformLocation(prog,"Sampler1");
        if(s1Loc>=0)glUniform1i(s1Loc,1);
        return prog;
    }
    void runArmorAndEntityAlternation(String mode)throws Exception{
        int[] aSh=new int[2],eSh=new int[2];
        int armorProg=linkProgram("rendertype_armor_cutout_no_cull",mode,aSh);
        int entityProg=linkProgram("rendertype_entity_cutout_no_cull",mode,eSh);
        Resident shared=new Resident(System.err::println,System.out::println,(original,scratch)->{
            int[] pair=(original==armorProg)?aSh:eSh;
            glAttachShader(scratch,pair[0]);glAttachShader(scratch,pair[1]);
        });
        float[] tri={0,0,1,0,0,-.35f,-.5f,0, 0,0,1,0,0,.35f,-.5f,0, 0,0,1,0,0,0,.5f,0};
        Mesh mA=Mesh.build(tri);
        float[] triB=tri.clone();triB[5]=-.30f;
        Mesh mB=Mesh.build(triB);
        Matrix4f unrot=new Matrix4f().translation(-.5f,0,0);
        Matrix4f rotLit=new Matrix4f().translation(.5f,0,0).rotateY((float)(Math.PI/3.0));
        // Small arena (144 bytes = 2 triangles of 3*24=72 bytes) so adding a 3rd mesh forces arena orphan!
        int arenaBytes=144;
        // Pass 1: armor (float UV1)
        glUseProgram(armorProg);glClear(GL_COLOR_BUFFER_BIT);
        Stats s1=new Stats();
        var p1=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(armorProg,parts,tn,arenaBytes,s);
            }
        },new Matrix4f(),false,true,Order.OPAQUE,true);
        p1.submit("a",mA,unrot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        p1.submit("a",mA,rotLit,1,1,1,1,0,RenderPass.NO_OVERLAY);
        s1=p1.finish(1);
        if(s1.firstError!=null)throw new AssertionError(s1.firstError);
        int genAfterInit=shared.currentArenaGen();
        assert genAfterInit>0 && mA.glArenaGen==genAfterInit;
        assert shared.variantFor(armorProg,true)!=null && shared.variantFor(armorProg,true).floatUv1
            : "armor variant must detect floatUv1=true";
        int aLeft=readLum(16,32),aRight=readLum(48,32);
        assert aRight>aLeft+40 : "armor transformNormal failed: "+aLeft+" vs "+aRight;
        int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);

        // Pass 2: entity (ivec2 UV1) on SAME Resident instance -> hits mA via glArenaGen (geometryBytes==0)!
        glUseProgram(entityProg);glClear(GL_COLOR_BUFFER_BIT);
        Stats s2=new Stats();
        var p2=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(entityProg,parts,tn,arenaBytes,s);
            }
        },new Matrix4f(),false,true,Order.OPAQUE,true);
        p2.submit("e",mA,unrot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        p2.submit("e",mA,rotLit,1,1,1,1,0,RenderPass.NO_OVERLAY);
        s2=p2.finish(1);
        if(s2.firstError!=null)throw new AssertionError(s2.firstError);
        assert s2.geometryBytes==0 && s2.hits==2 : "expected glArenaGen hit on entity pass: bytes="+s2.geometryBytes+" hits="+s2.hits;
        assert shared.variantFor(entityProg,true)!=null && !shared.variantFor(entityProg,true).floatUv1
            : "entity variant must have floatUv1=false";
        int err2=glGetError();
        assert err2==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err2);

        // Pass 3: switch back to armor with 2 meshes (mA + mB = 144 bytes) + Pass 4 with mC forces orphan!
        float[] triC=tri.clone();triC[5]=-.25f;
        Mesh mC=Mesh.build(triC);
        glUseProgram(armorProg);glClear(GL_COLOR_BUFFER_BIT);
        Stats s3=new Stats();
        var p3=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(armorProg,parts,tn,arenaBytes,s);
            }
        },new Matrix4f(),false,true,Order.OPAQUE,true);
        p3.submit("a",mB,unrot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        p3.submit("a",mC,rotLit,1,1,1,1,0,RenderPass.NO_OVERLAY);
        s3=p3.finish(1);
        if(s3.firstError!=null)throw new AssertionError(s3.firstError);
        assert shared.currentArenaGen()>genAfterInit : "expected arena orphan to bump arenaGen";
        assert mB.glArenaGen==shared.currentArenaGen() && mC.glArenaGen==shared.currentArenaGen();
        assert s3.geometryBytes==144 && glGetError()==GL_NO_ERROR;
        int aLeft2=readLum(16,32),aRight2=readLum(48,32);
        assert aRight2>aLeft2+40 : "post-orphan armor transformNormal failed: "+aLeft2+" vs "+aRight2;

        shared.close();
        glUseProgram(0);
        glDeleteProgram(armorProg);glDeleteProgram(entityProg);
        glDeleteShader(aSh[0]);glDeleteShader(aSh[1]);
        glDeleteShader(eSh[0]);glDeleteShader(eSh[1]);
        System.out.println(mode+" armor(vec2 UV1)+entity(ivec2 UV1) alternation, glArenaGen hit & orphan passed (lit:"+aLeft+"/"+aRight+" postOrphan:"+aLeft2+"/"+aRight2+")");
    }
    void runGlintAndUniformSource(String mode)throws Exception{
        int[] aSh=new int[2],gSh=new int[2];
        int armorProg=linkProgram("rendertype_armor_cutout_no_cull",mode,aSh);
        int glintProg=linkProgram("rendertype_armor_entity_glint",mode,gSh);
        glUseProgram(glintProg);
        glUniformMatrix4fv(glGetUniformLocation(glintProg,"TextureMat"),false,new Matrix4f().get(new float[16]));
        glUniform1f(glGetUniformLocation(glintProg,"GlintAlpha"),0.5f);
        glUniform1i(glGetUniformLocation(glintProg,"Sampler0"),0);

        // Non-contiguous sampler mapping on armorProg: Sampler0 -> unit 0 (white), Sampler2 -> unit 1 (gray 0x80).
        // Unit 2 holds black (0x00) so reading Sampler2 from unit 2 would turn the pixel completely black!
        glUseProgram(armorProg);
        glUniform1i(glGetUniformLocation(armorProg,"Sampler0"),0);
        glUniform1i(glGetUniformLocation(armorProg,"Sampler2"),1);
        // Save previous texture bindings on units 0 & 1 so later tests stay untouched
        glActiveTexture(GL_TEXTURE0);int prevTex0=glGetInteger(GL_TEXTURE_BINDING_2D);
        glActiveTexture(GL_TEXTURE1);int prevTex1=glGetInteger(GL_TEXTURE_BINDING_2D);
        int grayTex=glGenTextures();glBindTexture(GL_TEXTURE_2D,grayTex);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0xFF808080});
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glActiveTexture(GL_TEXTURE2);
        int blackTex=glGenTextures();glBindTexture(GL_TEXTURE_2D,blackTex);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0xFF000000});
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glActiveTexture(GL_TEXTURE0);

        // Create FBO with RGBA8 color + GL_DEPTH_COMPONENT24 depth buffer
        int fbo=glGenFramebuffers();glBindFramebuffer(GL_FRAMEBUFFER,fbo);
        int colTex=glGenTextures();glBindTexture(GL_TEXTURE_2D,colTex);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,64,64,0,GL_RGBA,GL_UNSIGNED_BYTE,(ByteBuffer)null);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,colTex,0);
        int depthRb=glGenRenderbuffers();glBindRenderbuffer(GL_RENDERBUFFER,depthRb);
        glRenderbufferStorage(GL_RENDERBUFFER,GL_DEPTH_COMPONENT24,64,64);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER,GL_DEPTH_ATTACHMENT,GL_RENDERBUFFER,depthRb);
        assert glCheckFramebufferStatus(GL_FRAMEBUFFER)==GL_FRAMEBUFFER_COMPLETE;
        glViewport(0,0,64,64);

        // Restore unit 0 white texture binding
        glActiveTexture(GL_TEXTURE0);
        int whiteTex=glGenTextures();glBindTexture(GL_TEXTURE_2D,whiteTex);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0xFFFFFFFF});
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);

        glActiveTexture(GL_TEXTURE0);
        int preErr=glGetError();
        assert preErr==GL_NO_ERROR : mode+" pre-pass GL error 0x"+Integer.toHexString(preErr);

        Matrix4f idMat=new Matrix4f();
        int[] uploadCalls={0};
        Variant.UniformSource direct=(kind,dst,m4,m3)->{
            uploadCalls[0]++;
            switch(kind){
                case MODEL_VIEW_MAT, PROJ_MAT, TEXTURE_MAT -> { idMat.get(m4); glUniformMatrix4fv(dst,false,m4); return true; }
                case COLOR_MODULATOR -> { glUniform4f(dst,1,1,1,1); return true; }
                case FOG_START -> { glUniform1f(dst,10); return true; }
                case FOG_END -> { glUniform1f(dst,20); return true; }
                case FOG_COLOR -> { glUniform4f(dst,0,0,0,0); return true; }
                case FOG_SHAPE -> { glUniform1i(dst,0); return true; }
                case GLINT_ALPHA -> { glUniform1f(dst,0.5f); return true; }
                case LIGHT0, LIGHT1 -> { glUniform3f(dst,1,0,0); return true; }
                default -> { return false; }
            }
        };

        Resident shared=new Resident(System.err::println,System.out::println,(original,scratch)->{
            int[] pair=(original==armorProg)?aSh:gSh;
            glAttachShader(scratch,pair[0]);glAttachShader(scratch,pair[1]);
        });
        float[] tri={0,0,1,0,0,-.4f,-.5f,0, 0,0,1,0,0,.4f,-.5f,0, 0,0,1,0,0,0,.5f,0};
        Mesh m=Mesh.build(tri);
        Matrix4f pose=new Matrix4f().rotateY((float)(Math.PI/3.0)); // lit brightly (1.0), depth != 0

        // 1. Render armor WITHOUT UniformSource (glGetUniformfv fallback path)
        glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);glDepthMask(true);glDisable(GL_BLEND);
        glClearColor(0,0,0,1);glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        glUseProgram(armorProg);
        var pRef=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(armorProg,parts,tn,4096,null,s);
            }
        },idMat,false,true,Order.OPAQUE,true);
        pRef.submit("a",m,pose,1,1,1,1,0,RenderPass.NO_OVERLAY);
        Stats sr=pRef.finish(1);
        if(sr.firstError!=null)throw new AssertionError(sr.firstError);
        int refRgba=readRgba(32,32),refLum=readLum(32,32);
        // Must sample gray unit 1 (~128 * 3 = 384), NOT white unit 0 (765) and NOT black unit 2 (0)
        assert refLum>300 && refLum<450 : mode+" Sampler2 non-contiguous unit 1 expected ~384, got "+refLum;

        // 2. Render armor WITH UniformSource (zero glGetUniformfv) -> must match refRgba pixel-for-pixel!
        glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        glUseProgram(armorProg);
        var pDir=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(armorProg,parts,tn,4096,direct,s);
            }
        },idMat,false,true,Order.OPAQUE,true);
        pDir.submit("a",m,pose,1,1,1,1,0,RenderPass.NO_OVERLAY);
        Stats sd=pDir.finish(1);
        if(sd.firstError!=null)throw new AssertionError(sd.firstError);
        int dirRgba=readRgba(32,32);
        assert dirRgba==refRgba : mode+" UniformSource pixel mismatch: ref="+Integer.toHexString(refRgba)+" dir="+Integer.toHexString(dirRgba);
        assert uploadCalls[0]>0 : "UniformSource must have been invoked";

        // 2b. Mutate source program's Sampler2 to black unit 2; cached sampler on Variant must KEEP unit 1!
        glUseProgram(armorProg);
        glUniform1i(glGetUniformLocation(armorProg,"Sampler2"),2);
        glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        var pDir2=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(armorProg,parts,tn,4096,direct,s);
            }
        },idMat,false,true,Order.OPAQUE,true);
        pDir2.submit("a",m,pose,1,1,1,1,0,RenderPass.NO_OVERLAY);
        pDir2.finish(1);
        int cachedRgba=readRgba(32,32);
        assert cachedRgba==refRgba : mode+" cached Sampler unit drifted after source mutation: "+Integer.toHexString(cachedRgba)+" vs "+Integer.toHexString(refRgba);

        // 3. Draw armor glint with GL_EQUAL + depthMask(false) + additive blend (SRC_ALPHA, ONE) using trustCallerState=true
        glDepthFunc(GL_EQUAL);glDepthMask(false);
        glEnable(GL_BLEND);glBlendFunc(GL_SRC_ALPHA,GL_ONE);
        glUseProgram(glintProg);
        var pGlint=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(glintProg,parts,tn,4096,direct,true,s);
            }
        },idMat,false,true,Order.MATERIAL,true);
        pGlint.submit("g",m,pose,1,1,1,1,0,RenderPass.NO_OVERLAY);
        Stats sg=pGlint.finish(1);
        if(sg.firstError!=null)throw new AssertionError(sg.firstError);
        glBindVertexArray(0);
        int glintLum=readLum(32,32);
        assert glintLum>refLum+80 : mode+" GL_EQUAL glint did not brighten armor pixel: base="+refLum+" glint="+glintLum;
        int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);

        // Restore default framebuffer/state & clean up
        glDisable(GL_BLEND);glDisable(GL_DEPTH_TEST);glDepthMask(true);glDepthFunc(GL_LESS);
        glBindFramebuffer(GL_FRAMEBUFFER,0);
        glDeleteFramebuffers(fbo);glDeleteRenderbuffers(depthRb);
        glDeleteTextures(colTex);glDeleteTextures(grayTex);glDeleteTextures(blackTex);glDeleteTextures(whiteTex);
        shared.close();
        glUseProgram(0);
        glDeleteProgram(armorProg);glDeleteProgram(glintProg);
        glDeleteShader(aSh[0]);glDeleteShader(aSh[1]);
        glDeleteShader(gSh[0]);glDeleteShader(gSh[1]);
        // Restore previous unit 0 & 1 texture bindings for later tests
        glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,prevTex1);
        glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,prevTex0);
        System.out.println(mode+" glint(GL_EQUAL)+UniformSource+cachedSampler passed (base:"+refLum+" glint:"+glintLum+" ref==dir:"+Integer.toHexString(refRgba)+")");
    }
    void runEyesShader(String mode)throws Exception{
        int[] eSh=new int[2];
        int eyesProg=linkProgram("rendertype_eyes",mode,eSh);
        glUseProgram(eyesProg);
        glUniform1i(glGetUniformLocation(eyesProg,"Sampler0"),0);
        glActiveTexture(GL_TEXTURE0);
        int preErr=glGetError();
        assert preErr==GL_NO_ERROR : mode+" pre-pass GL error 0x"+Integer.toHexString(preErr);

        Matrix4f idMat=new Matrix4f();
        Variant.UniformSource direct=(kind,dst,m4,m3)->{
            switch(kind){
                case MODEL_VIEW_MAT, PROJ_MAT -> { idMat.get(m4); glUniformMatrix4fv(dst,false,m4); return true; }
                case IVIEW_ROT_MAT -> { new org.joml.Matrix3f().get(m3); glUniformMatrix3fv(dst,false,m3); return true; }
                case COLOR_MODULATOR -> { glUniform4f(dst,1,1,1,1); return true; }
                case FOG_START -> { glUniform1f(dst,10); return true; }
                case FOG_END -> { glUniform1f(dst,20); return true; }
                case FOG_SHAPE -> { glUniform1i(dst,0); return true; }
                default -> { return false; }
            }
        };
        Resident shared=new Resident(System.err::println,System.out::println,(original,scratch)->{
            glAttachShader(scratch,eSh[0]);glAttachShader(scratch,eSh[1]);
        });
        float[] tri={0,0,1,0,0,-.4f,-.5f,0, 0,0,1,0,0,.4f,-.5f,0, 0,0,1,0,0,0,.5f,0};
        Mesh m=Mesh.build(tri);
        Matrix4f pose=new Matrix4f().rotateY((float)(Math.PI/3.0));
        glClearColor(0.2f,0.2f,0.2f,1f);
        glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        int baseLum=readLum(32,32);
        glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);glDepthMask(false);
        glEnable(GL_BLEND);glBlendFunc(GL_SRC_ALPHA,GL_ONE);
        var pEyes=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(eyesProg,parts,tn,4096,direct,true,s);
            }
        },idMat,false,true,Order.OPAQUE,true);
        pEyes.submit("e",m,pose,1,0.5f,0.2f,1,0,RenderPass.NO_OVERLAY);
        Stats se=pEyes.finish(1);
        if(se.firstError!=null)throw new AssertionError(se.firstError);
        glBindVertexArray(0);
        int eyesLum=readLum(32,32);
        assert eyesLum>baseLum+200 : mode+" eyes additive blend did not brighten pixel: base="+baseLum+" eyes="+eyesLum;
        int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);
        glDisable(GL_BLEND);glDisable(GL_DEPTH_TEST);glDepthMask(true);
        shared.close();
        glUseProgram(0);glDeleteProgram(eyesProg);
        glDeleteShader(eSh[0]);glDeleteShader(eSh[1]);
        System.out.println(mode+" rendertype_eyes(GL_LEQUAL+additive+UniformSource) passed (base:"+baseLum+" eyes:"+eyesLum+")");
    }
    void runFastBindLifecycle(String mode)throws Exception{
        // 1. Standard shader with non-contiguous samplers: rendertype_armor_cutout_no_cull (Sampler0 -> unit 0, Sampler2 -> unit 1)
        int[] aSh=new int[2];
        int armorProg=linkProgram("rendertype_armor_cutout_no_cull",mode,aSh);
        glUseProgram(armorProg);
        glUniform1i(glGetUniformLocation(armorProg,"Sampler0"),0);
        glUniform1i(glGetUniformLocation(armorProg,"Sampler2"),1);

        Variant vArmor=new Variant(armorProg,(orig,scratch)->{
            glAttachShader(scratch,aSh[0]);glAttachShader(scratch,aSh[1]);
        },true);
        assert !vArmor.hasCustomUniforms : "armor shader must have no custom uniforms";
        assert vArmor.usesLights : "armor shader must detect usesLights";
        assert vArmor.samplerCount()==2 : "expected 2 samplers on armor shader, got "+vArmor.samplerCount();
        assert !vArmor.fastBindable() : "fastBindable() must be false BEFORE first bind(UniformSource)";

        glActiveTexture(GL_TEXTURE0);
        int preErr=glGetError();
        assert preErr==GL_NO_ERROR : mode+" pre-pass GL error 0x"+Integer.toHexString(preErr);

        Matrix4f idMat=new Matrix4f();
        Variant.UniformSource direct=(kind,dst,m4,m3)->{
            switch(kind){
                case MODEL_VIEW_MAT, PROJ_MAT -> { idMat.get(m4); glUniformMatrix4fv(dst,false,m4); return true; }
                case COLOR_MODULATOR -> { glUniform4f(dst,1,1,1,1); return true; }
                case FOG_START -> { glUniform1f(dst,10); return true; }
                case FOG_END -> { glUniform1f(dst,20); return true; }
                case FOG_COLOR -> { glUniform4f(dst,0,0,0,0); return true; }
                case FOG_SHAPE -> { glUniform1i(dst,0); return true; }
                case LIGHT0, LIGHT1 -> { glUniform3f(dst,1,0,0); return true; }
                default -> { return false; }
            }
        };

        vArmor.bind(direct);
        assert vArmor.fastBindable() : "fastBindable() must become true AFTER first bind(UniformSource)";
        boolean foundS0=false,foundS2=false;
        for(int i=0;i<vArmor.samplerCount();i++){
            int idx=vArmor.samplerIndex(i),unit=vArmor.samplerUnit(i);
            if(idx==0 && unit==0)foundS0=true;
            else if(idx==2 && unit==1)foundS2=true;
            else throw new AssertionError("unexpected sampler mapping idx="+idx+" unit="+unit);
        }
        assert foundS0 && foundS2 : "expected exact Sampler0->0 and Sampler2->1 mapping";
        vArmor.close();

        // 2. Shader with custom uniform TestCustom -> hasCustomUniforms == true, fastBindable() ALWAYS false
        String cVs="#version 150\nin vec3 Position;\nuniform mat4 ModelViewMat;\nuniform mat4 ProjMat;\nuniform float TestCustom;\nout float vC;\nvoid main(){gl_Position=ProjMat*ModelViewMat*vec4(Position,1.0);vC=TestCustom;}";
        String cFs="#version 150\nin float vC;\nout vec4 fragColor;\nvoid main(){fragColor=vec4(vC,0.0,0.0,1.0);}";
        int cvs=glCreateShader(GL_VERTEX_SHADER);glShaderSource(cvs,cVs);glCompileShader(cvs);
        if(glGetShaderi(cvs,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(cvs));
        int cfs=glCreateShader(GL_FRAGMENT_SHADER);glShaderSource(cfs,cFs);glCompileShader(cfs);
        if(glGetShaderi(cfs,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(cfs));
        int customProg=glCreateProgram();
        glAttachShader(customProg,cvs);glAttachShader(customProg,cfs);
        glLinkProgram(customProg);
        if(glGetProgrami(customProg,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(customProg));
        glUseProgram(customProg);
        glUniform1f(glGetUniformLocation(customProg,"TestCustom"),0.5f);
        Variant vCustom=new Variant(customProg,null,false);
        assert vCustom.hasCustomUniforms : "TestCustom must set hasCustomUniforms=true";
        assert !vCustom.fastBindable() : "custom shader must never be fastBindable";
        vCustom.bind(direct);
        assert !vCustom.fastBindable() : "custom shader must stay !fastBindable after bind";
        int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);
        vCustom.close();
        glUseProgram(0);
        glDeleteProgram(customProg);glDeleteShader(cvs);glDeleteShader(cfs);
        glDeleteProgram(armorProg);glDeleteShader(aSh[0]);glDeleteShader(aSh[1]);
        System.out.println(mode+" fastBindable lifecycle (Sampler0->0, Sampler2->1, TestCustom->false) passed");
    }
    void runItemEntityTranslucentCull(String mode)throws Exception{
        int[] sh=new int[2];
        int prog=linkProgram("rendertype_item_entity_translucent_cull",mode,sh);
        glUseProgram(prog);
        glUniform1i(glGetUniformLocation(prog,"Sampler0"),0);
        glUniform1i(glGetUniformLocation(prog,"Sampler2"),1);
        glActiveTexture(GL_TEXTURE0);int prev0=glGetInteger(GL_TEXTURE_BINDING_2D);
        glActiveTexture(GL_TEXTURE1);int prev1=glGetInteger(GL_TEXTURE_BINDING_2D);

        // 2x1 texture: left pixel alpha=0 (must be discarded!), right pixel opaque white
        int tex=glGenTextures();glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,tex);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,2,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0x00FFFFFF,0xFFFFFFFF});
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glActiveTexture(GL_TEXTURE1);
        int lm=glGenTextures();glBindTexture(GL_TEXTURE_2D,lm);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0xFFFFFFFF});
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glActiveTexture(GL_TEXTURE0);

        glActiveTexture(GL_TEXTURE0);
        int preErr=glGetError();
        assert preErr==GL_NO_ERROR : mode+" pre-pass GL error 0x"+Integer.toHexString(preErr);

        Matrix4f idMat=new Matrix4f();
        Variant.UniformSource direct=(kind,dst,m4,m3)->{
            switch(kind){
                case MODEL_VIEW_MAT, PROJ_MAT -> { idMat.get(m4); glUniformMatrix4fv(dst,false,m4); return true; }
                case IVIEW_ROT_MAT -> { new org.joml.Matrix3f().get(m3); glUniformMatrix3fv(dst,false,m3); return true; }
                case COLOR_MODULATOR -> { glUniform4f(dst,1,1,1,1); return true; }
                case FOG_START -> { glUniform1f(dst,10); return true; }
                case FOG_END -> { glUniform1f(dst,20); return true; }
                case FOG_COLOR -> { glUniform4f(dst,0,0,0,0); return true; }
                case FOG_SHAPE -> { glUniform1i(dst,0); return true; }
                case LIGHT0, LIGHT1 -> { glUniform3f(dst,1,0,0); return true; }
                default -> { return false; }
            }
        };
        Resident shared=new Resident(System.err::println,System.out::println,(orig,scratch)->{
            glAttachShader(scratch,sh[0]);glAttachShader(scratch,sh[1]);
        });
        // Two triangles: left samples u=0.25 (alpha=0 discard), right samples u=0.75 (alpha=1 opaque)
        float[] triDiscard={0,0,1,0.25f,0.5f,-.8f,-.5f,0, 0,0,1,0.25f,0.5f,-.2f,-.5f,0, 0,0,1,0.25f,0.5f,-.5f,.5f,0};
        float[] triOpaque={0,0,1,0.75f,0.5f,-.3f,-.5f,0, 0,0,1,0.75f,0.5f,.3f,-.5f,0, 0,0,1,0.75f,0.5f,0,.5f,0};
        Mesh mDiscard=Mesh.build(triDiscard),mOpaque=Mesh.build(triOpaque);
        Matrix4f poseUnrot=new Matrix4f().translation(0.1f,0,0);
        Matrix4f poseRot=new Matrix4f().translation(0.55f,0,0).rotateY((float)(Math.PI/3.0));

        glClearColor(0f,0.2f,0.4f,1f);
        glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
        int bgRgba=readRgba(16,32);
        int preDrawErr=glGetError();
        assert preDrawErr==GL_NO_ERROR : mode+" pre-draw GL error 0x"+Integer.toHexString(preDrawErr);
        var pass=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
            public Integer pack(List<Part> p,int n){throw new AssertionError();}
            public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
            public void release(Integer i){}
            @Override public boolean tryResident(String k,List<Part> parts,boolean tn,Stats s){
                return shared.draw(prog,parts,tn,4096,direct,true,s);
            }
        },idMat,false,true,Order.OPAQUE,true);
        glEnable(GL_DEBUG_OUTPUT);glEnable(GL_DEBUG_OUTPUT_SYNCHRONOUS);
        glDebugMessageCallback((src,type,id,sev,len,msg,user)->{
            if(type==GL_DEBUG_TYPE_ERROR)System.err.println("GL_DEBUG ERROR: "+org.lwjgl.opengl.GLDebugMessageCallback.getMessage(len,msg));
        },0L);
        pass.submit("i",mDiscard,idMat,1,1,1,1,0,RenderPass.NO_OVERLAY);
        pass.submit("i",mOpaque,poseUnrot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        pass.submit("i",mOpaque,poseRot,1,1,1,1,0,RenderPass.NO_OVERLAY);
        Stats st=pass.finish(1);
        glDisable(GL_DEBUG_OUTPUT);
        if(st.firstError!=null)throw new AssertionError(st.firstError);
        glBindVertexArray(0);

        Variant v=shared.variantFor(prog,true);
        assert v!=null && v.floatUv1 : "item_entity_translucent_cull must detect floatUv1=true";
        assert v.fastBindable() : "item_entity_translucent_cull must become fastBindable after first bind";
        int discardRgba=readRgba(16,32);
        assert discardRgba==bgRgba : mode+" alpha<0.1 must discard leaving bg="+Integer.toHexString(bgRgba)+", got "+Integer.toHexString(discardRgba);
        int lumUnrot=readLum(35,32),lumRot=readLum(49,32);
        assert lumRot>lumUnrot+40 : mode+" item_entity_translucent_cull transformNormal failed: "+lumUnrot+" vs "+lumRot;
        int err=glGetError();
        assert err==GL_NO_ERROR : mode+" unexpected GL error 0x"+Integer.toHexString(err);

        shared.close();
        glUseProgram(0);glDeleteProgram(prog);glDeleteShader(sh[0]);glDeleteShader(sh[1]);
        glDeleteTextures(tex);glDeleteTextures(lm);
        glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,prev1);
        glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,prev0);
        System.out.println(mode+" item_entity_translucent_cull(floatUv1+fastBind+discard+transformNormal) passed (lit:"+lumUnrot+"/"+lumRot+")");
    }
    void runRiggedSkinning(String mode)throws Exception{
        int[] sh=new int[2];
        int prog=linkProgram("rendertype_entity_cutout_no_cull",mode,sh);
        glUseProgram(prog);
        glUniform1i(glGetUniformLocation(prog,"Sampler0"),0);
        glUniform1i(glGetUniformLocation(prog,"Sampler2"),1);
        glActiveTexture(GL_TEXTURE0);int prev0=glGetInteger(GL_TEXTURE_BINDING_2D);
        glActiveTexture(GL_TEXTURE1);int prev1=glGetInteger(GL_TEXTURE_BINDING_2D);
        int prevSsbo7=glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,7);

        // White Sampler0
        int tex=glGenTextures();glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,tex);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0xFFFFFFFF});
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);

        // 16x16 lightmap Sampler2: (0,0)=dim gray 0x40, (15,15)=bright white 0xFF
        int lm=glGenTextures();glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,lm);
        int[] lmData=new int[16*16];Arrays.fill(lmData,0xFF404040);
        lmData[15*16+15]=0xFFFFFFFF;
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,16,16,0,GL_RGBA,GL_UNSIGNED_BYTE,lmData);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        glActiveTexture(GL_TEXTURE0);

        Matrix4f idMat=new Matrix4f();
        Variant.UniformSource direct=(kind,dst,m4,m3)->{
            switch(kind){
                case MODEL_VIEW_MAT, PROJ_MAT -> { idMat.get(m4); glUniformMatrix4fv(dst,false,m4); return true; }
                case IVIEW_ROT_MAT -> { new org.joml.Matrix3f().get(m3); glUniformMatrix3fv(dst,false,m3); return true; }
                case COLOR_MODULATOR -> { glUniform4f(dst,1,1,1,1); return true; }
                case FOG_START -> { glUniform1f(dst,10); return true; }
                case FOG_END -> { glUniform1f(dst,20); return true; }
                case FOG_COLOR -> { glUniform4f(dst,0,0,0,0); return true; }
                case FOG_SHAPE -> { glUniform1i(dst,0); return true; }
                case LIGHT0, LIGHT1 -> { glUniform3f(dst,1,0,0); return true; }
                default -> { return false; }
            }
        };

        // 4-bone rigged mesh: all triangles centered around origin, facing +Z
        float[] triVerts={
            0,0,1, 0,0, -.22f,-.28f,0,  0,0,1, 0,0, .22f,-.28f,0,  0,0,1, 0,0, 0,.28f,0,
            0,0,1, 0,0, -.22f,-.28f,0,  0,0,1, 0,0, .22f,-.28f,0,  0,0,1, 0,0, 0,.28f,0,
            0,0,1, 0,0, -.22f,-.28f,0,  0,0,1, 0,0, .22f,-.28f,0,  0,0,1, 0,0, 0,.28f,0,
            0,0,1, 0,0, -.22f,-.28f,0,  0,0,1, 0,0, .22f,-.28f,0,  0,0,1, 0,0, 0,.28f,0
        };
        int[] boneIds={0,0,0, 1,1,1, 2,2,2, 3,3,3};
        Mesh rigged=Mesh.buildRigged(triVerts,boneIds,4);

        // Palette 0 (top row): bone0 left (unrot, dim), bone1 center-left (rotY 60 => lit), bone2 hidden, bone3 right (glow m03=1)
        float[] pal0=new float[4*16];
        new Matrix4f().translation(-.65f,0,0).get(pal0,0);
        new Matrix4f().translation(-.18f,0,0).rotateY((float)(Math.PI/3.0)).get(pal0,16);
        // bone 2 stays all zeros (hidden)
        new Matrix4f().translation(.65f,0,0).get(pal0,48);
        pal0[48+3]=1.0f;

        // Palette 1 (bottom row): swap bone0 -> right, bone3 -> left (proves per-instance tyBoneBase!)
        float[] pal1=new float[4*16];
        new Matrix4f().translation(.65f,0,0).get(pal1,0);
        new Matrix4f().translation(-.18f,0,0).rotateY((float)(Math.PI/3.0)).get(pal1,16);
        new Matrix4f().translation(-.65f,0,0).get(pal1,48);
        pal1[48+3]=1.0f;

        Resident shared=new Resident(System.err::println,System.out::println,(orig,scratch)->{
            glAttachShader(scratch,sh[0]);glAttachShader(scratch,sh[1]);
        });
        for(int frame=0;frame<2;frame++){
            glClearColor(0f,0.1f,0.3f,1f);
            glClear(GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT);
            int bgRgba=readRgba(39,46);
            var pass=new RenderPass<String,Integer>(null,new Backend<String,Integer>(){
                public Integer pack(List<Part> p,int n){throw new AssertionError("unexpected rigged fallback");}
                public void draw(String k,Integer b,int n,Stats s){throw new AssertionError();}
                public void release(Integer i){}
                @Override public boolean tryResidentRigged(String k,List<Part> parts,boolean tn,Stats s){
                    return shared.drawRigged(prog,parts,tn,4096,direct,false,s);
                }
            },idMat,false,true,Order.OPAQUE,true);
            pass.submitRigged("rig",rigged,new Matrix4f().translation(0,.45f,0),pal0,4,1,1,1,1,0,RenderPass.NO_OVERLAY);
            pass.submitRigged("rig",rigged,new Matrix4f().translation(0,-.45f,0),pal1,4,1,1,1,1,0,RenderPass.NO_OVERLAY);
            Stats st=pass.finish(1);
            if(st.firstError!=null)throw new AssertionError(st.firstError);
            assert st.commands==1 && st.instances==2 && st.gpuDraws==1
                : mode+" rigged expected 1 cmd/2 inst/1 draw, got "+st.commands+"/"+st.instances+"/"+st.gpuDraws;
            assert st.binaryDraws==(mode.equals("binary")?1:0);
            assert glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,7)==prevSsbo7
                : mode+" SSBO binding 7 was not restored";

            // Top row (y=46): bone0=dim, bone1=brighter (rot normal), bone2=bg (hidden), bone3=brighter (glow m03)
            int topB0=readLum(11,46),topB1=readLum(26,46),topB2=readRgba(39,46),topB3=readLum(53,46);
            assert topB2==bgRgba : mode+" hidden bone 2 drew pixel "+Integer.toHexString(topB2)+" vs bg "+Integer.toHexString(bgRgba);
            assert topB1>topB0+15 : mode+" rigged rotated bone normal failed: b0="+topB0+" b1="+topB1;
            assert topB3>topB0+100 : mode+" rigged illuminated m03 flag failed: b0="+topB0+" b3="+topB3;
            // Bottom row (y=18): bone3 moved left (x=11), bone0 moved right (x=53)
            int botLeft=readLum(11,18),botRight=readLum(53,18);
            assert botLeft>botRight+100 : mode+" per-instance tyBoneBase failed: left(glow)="+botLeft+" right(dim)="+botRight;
            int err=glGetError();
            assert err==GL_NO_ERROR : mode+" unexpected rigged GL error 0x"+Integer.toHexString(err);
            if(frame==0){
                long retained=shared.retainedBytes();
                assert retained>0 && shared.trimTo(0)==retained && shared.retainedBytes()==0;
            }
        }
        shared.close();
        glUseProgram(0);glDeleteProgram(prog);glDeleteShader(sh[0]);glDeleteShader(sh[1]);
        glDeleteTextures(tex);glDeleteTextures(lm);
        glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,prev1);
        glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,prev0);
        System.out.println(mode+" rigged skinning (4 bones, 1 MDI cmd/2 inst, hidden zero-bone, rotNormal, m03 glow, trim+reupload) passed");
    }
    private static int readRgba(int x,int y){
        ByteBuffer rgb=BufferUtils.createByteBuffer(4);
        glReadPixels(x,y,1,1,GL_RGBA,GL_UNSIGNED_BYTE,rgb);
        return rgb.getInt(0);
    }
}
