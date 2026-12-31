package tangyuan;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod("tangyuan")
public final class Tangyuan {
    public static final Logger LOG = LogManager.getLogger("Tangyuan");

    public Tangyuan() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            LOG.info("[Tangyuan] Client-only mod detected on dedicated server; idling cleanly.");
            return;
        }
        TangyuanClientBootstrap.init();
    }
}
