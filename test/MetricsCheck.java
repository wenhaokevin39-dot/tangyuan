package mooncake;

import java.nio.file.*;
import tangyuan.Telemetry;
import tangyuan.core.RenderPass.Stats;

/** Classpath-only integration test, never packaged with the mod. */
public class MetricsCheck {
    public static void main(String[] args)throws Exception {
        Probes probes=new Probes(2,null);
        Stats s=new Stats();
        s.parts=3;s.culled=1;s.drawn=2;s.vertices=12;s.draws=1;s.uploaded=432;
        s.waitNs=150000;
        s.retained=4096;s.used=256;
        probes.open(0);
        Telemetry.emit(s,1);
        Telemetry.emit(s,0);
        probes.seal();
        probes.open(1);
        s.timeouts=1;s.rebuilt=1;
        Telemetry.emit(s,0);
        probes.seal();
        Probes.current=null;
        var out=Path.of(args[0]);
        probes.save(out,2);
        var rows=Files.readAllLines(out.resolve("stages.csv"));
        assert rows.get(0).contains("custom_ty_passes");
        assert rows.get(1).contains(",2,6,4,2,24,2,864,300000,0,0,0,0,1,");
        assert rows.get(2).contains(",1,3,2,1,12,1,432,150000,0,1,1,0,0,");
        assert rows.get(1).endsWith(",4096,256") && rows.get(0).split("custom_ty_").length==33;
        assert rows.get(0).contains("custom_ty_binary_draws") && rows.get(0).contains("custom_ty_taken");
        System.out.println("Mooncake 0.3.0: 32 metrics, gauge and counter checks passed");
    }
}
