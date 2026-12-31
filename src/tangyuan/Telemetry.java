package tangyuan;

import java.lang.invoke.*;
import tangyuan.core.RenderPass.Stats;

/** Mooncake is optional. Bind once, without linkage in the mod descriptor. */
public final class Telemetry {
    private static MethodHandle sink=link();
    private static MethodHandle gauge;
    private static long start=System.nanoTime(),passes,draws,vertices,bytes,wait,timeouts,errors,gpuDraws,cpuDraws;
    private static MethodHandle link(){
        try {
            try{gauge=MethodHandles.lookup().findStatic(Class.forName("mooncake.Metrics"),"gauge",
                MethodType.methodType(boolean.class,String.class,long.class));}catch(NoSuchMethodException ignored){}
            return MethodHandles.lookup().findStatic(Class.forName("mooncake.Metrics"),"add",
                MethodType.methodType(boolean.class,String.class,long.class));
        }catch(ReflectiveOperationException | LinkageError ex){
            Tangyuan.LOG.debug("[Tangyuan] Mooncake Metrics unavailable; telemetry hooks idle");
            return null;
        }
    }
    public static void add(String key,long value){
        if(sink==null)return;
        try {boolean ignored=(boolean)sink.invokeExact(key,value);}
        catch(Throwable t){sink=null;Tangyuan.LOG.warn("Metrics disabled",t);}
    }
    public static void emit(Stats s,long misses){
        add("ty_passes",1); add("ty_parts",s.parts); add("ty_drawn",s.drawn); add("ty_culled",s.culled);
        add("ty_vertices",s.vertices); add("ty_draws",s.draws); add("ty_upload_bytes",s.uploaded);
        add("ty_wait_ns",s.waitNs); add("ty_submit_ns",s.submitNs); add("ty_timeouts",s.timeouts);
        add("ty_rebuilt",s.rebuilt); add("ty_errors",s.errors); add("ty_mesh_builds",misses);
        add("ty_gpu_draws",s.gpuDraws);add("ty_cpu_draws",s.cpuDraws);add("ty_geom_bytes",s.geometryBytes);
        add("ty_instance_bytes",s.instanceBytes);add("ty_command_bytes",s.commandBytes);
        add("ty_commands",s.commands);add("ty_instances",s.instances);
        add("ty_hits",s.hits);add("ty_loads",s.loads);add("ty_unchanged",s.unchanged);
        add("ty_binary_draws",s.binaryDraws);add("ty_reject_shader",s.shaderRejects);
        add("ty_reject_state",s.stateRejects);add("ty_reject_capacity",s.capacityRejects);
        add("ty_rebuild_ns",s.rebuildNs);add("ty_draw_ns",s.drawNs);add("ty_taken",s.taken);
        if(gauge!=null)try{
            boolean ignored=(boolean)gauge.invokeExact("ty_arena_bytes",s.retained);
            ignored=(boolean)gauge.invokeExact("ty_used_bytes",s.used);
        }catch(Throwable t){gauge=null;}
    }
    public static void record(Stats s,long misses){
        emit(s,misses);
        gpuDraws+=s.gpuDraws;cpuDraws+=s.cpuDraws;
        passes++;draws+=s.draws;vertices+=s.vertices;bytes+=s.uploaded;wait+=s.waitNs;
        timeouts+=s.timeouts;errors+=s.errors;
        long now=System.nanoTime();
        if(now-start>=Settings.statsIntervalSeconds()*1_000_000_000L){
            if(Settings.logStats()) Tangyuan.LOG.info(
                "[Tangyuan] passes={} draws={} vertices={} uploadedBytes={} waitMs/pass={} timeouts={} errors={} GPU={} CPU={}",
                passes,draws,vertices,bytes,wait/1e6/passes,timeouts,errors,gpuDraws,cpuDraws);
            gpuDraws=cpuDraws=0;
            start=now;passes=draws=vertices=bytes=wait=timeouts=errors=0;
        }
    }
}
