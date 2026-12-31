package tangyuan.gl;

import java.io.*;
import java.nio.*;
import java.util.*;
import org.lwjgl.BufferUtils;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL43C.*;

/** Test only. Match interfaces rather than assuming a specific snapshot key. */
final class BinaryProbe {
    record Binary(int format,ByteBuffer bytes) {
        int load(){
            int p=glCreateProgram();
            glProgramBinary(p,format,bytes);
            if(glGetProgrami(p,GL_LINK_STATUS)==0){
                String error=glGetProgramInfoLog(p);
                glDeleteProgram(p);
                throw new AssertionError("Cannot load program binary "+error);
            }
            return p;
        }
    }
    private static final Map<Set<String>,Binary> cache=new HashMap<>();
    private static Set<String> signature(int p){
        Set<String> ids=new TreeSet<>();
        try(var stack=MemoryStack.stackPush()){
            IntBuffer size=stack.mallocInt(1),type=stack.mallocInt(1);
            for(int i=0;i<glGetProgrami(p,GL_ACTIVE_ATTRIBUTES);i++)
                ids.add("a/"+glGetActiveAttrib(p,i,size,type)+"/"+size.get(0)+"/"+type.get(0));
            for(int i=0;i<glGetProgrami(p,GL_ACTIVE_UNIFORMS);i++)
                ids.add("u/"+glGetActiveUniform(p,i,size,type)+"/"+size.get(0)+"/"+type.get(0));
        }
        return ids;
    }
    static void readCache(String path)throws IOException {
        try(var in=new DataInputStream(new BufferedInputStream(new FileInputStream(path)))){
            if(in.readInt()!=0x4c535348||in.readInt()!=2)throw new IOException("Unsupported cache");
            int count=in.readInt();
            if(count<=0||count>4096)throw new IOException("Invalid entry count");
            for(int i=0;i<count;i++){
                in.readUTF();
                int bytes=in.readInt()-4,format=in.readInt();
                if(bytes<=0||bytes>16777216)throw new IOException("Invalid binary length");
                byte[] data=new byte[bytes];
                in.readFully(data);
                Binary bin=new Binary(format,BufferUtils.createByteBuffer(bytes).put(data).flip());
                int p=bin.load();
                try {
                    if(glGetFragDataLocation(p,"fragColor")==0)cache.putIfAbsent(signature(p),bin);
                }finally{glDeleteProgram(p);}
            }
            System.out.println("Read-only Lightspeed v2 entries: "+count+", interfaces: "+cache.size());
        }
    }
    static int restore(int source,String mode){
        if(mode.equals("cache-interface")){
            Binary match=cache.get(signature(source));
            if(match==null)throw new AssertionError("No matching cached interface "+signature(source));
            return match.load();
        }
        ByteBuffer bin=BufferUtils.createByteBuffer(glGetProgrami(source,GL_PROGRAM_BINARY_LENGTH));
        int[] format={0},len={0};
        glGetProgramBinary(source,len,format,bin);
        return new Binary(format[0],bin.limit(len[0])).load();
    }
}
