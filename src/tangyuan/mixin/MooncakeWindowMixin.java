package tangyuan.mixin;

import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import tangyuan.world.TangyuanSession;

@Pseudo
@Mixin(targets = "mooncake.Probes", remap = false)
abstract class MooncakeWindowMixin {
    @Unique
    private TangyuanSession tangyuan$session;

    @Inject(method = "open(I)V", at = @At("RETURN"))
    private void tangyuan$open(int index, CallbackInfo ci) {
        if (index == 0) {
            tangyuan$session = TangyuanSession.begin();
        }
        if (tangyuan$session != null) {
            tangyuan$session.onFrameOpen(index);
        }
    }

    @Inject(method = "seal()V", at = @At("RETURN"))
    private void tangyuan$seal(CallbackInfo ci) {
        if (tangyuan$session != null) {
            tangyuan$session.onFrameSeal();
        }
    }

    @Inject(method = "context(Ljava/nio/file/Path;[JI)V", at = @At("RETURN"))
    private void tangyuan$save(Path dir, long[] times, int n, CallbackInfo ci) {
        if (tangyuan$session != null) {
            tangyuan$session.finishAndSave(dir, times, n);
            tangyuan$session = null;
        }
    }
}
