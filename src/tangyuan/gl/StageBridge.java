package tangyuan.gl;

import com.mojang.blaze3d.shaders.Program;
import com.mojang.blaze3d.shaders.Shader;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.ShaderInstance;

/** A destination for Program.attachToShader. Never change the original program,
 * touch the Lightspeed cache, or call the owning ShaderInstance's close method. */
final class StageBridge implements Shader {
    private final ShaderInstance owner;
    private final int target;
    private StageBridge(ShaderInstance owner,int target){
        this.owner=owner;
        this.target=target;
    }
    static void attach(int source,int target){
        ShaderInstance active=RenderSystem.getShader();
        if(active==null || active.m_108943_()!=source || target==source)
            throw new IllegalStateException("shader owner changed");
        new StageBridge(active,target).m_142662_();
    }
    @Override public int m_108943_(){return target;}
    @Override public void m_108957_(){}
    @Override public Program m_108962_(){return owner.m_108962_();}
    @Override public Program m_108964_(){return owner.m_108964_();}
    @Override public void m_142662_(){
        Program vertex=m_108962_(),fragment=m_108964_();
        if(vertex==null || fragment==null)throw new IllegalArgumentException("missing MC stage");
        vertex.m_166610_(this);
        fragment.m_166610_(this);
    }
}
