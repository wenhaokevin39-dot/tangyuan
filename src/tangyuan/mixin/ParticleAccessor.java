package tangyuan.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = Particle.class, remap = false)
public interface ParticleAccessor {
    @Accessor("f_107208_")
    ClientLevel tangyuan$level();

    @Accessor("f_107209_")
    double tangyuan$xo();

    @Accessor("f_107210_")
    double tangyuan$yo();

    @Accessor("f_107211_")
    double tangyuan$zo();

    @Accessor("f_107212_")
    double tangyuan$x();

    @Accessor("f_107213_")
    double tangyuan$y();

    @Accessor("f_107214_")
    double tangyuan$z();

    @Accessor("f_107227_")
    float tangyuan$rCol();

    @Accessor("f_107228_")
    float tangyuan$gCol();

    @Accessor("f_107229_")
    float tangyuan$bCol();

    @Accessor("f_107230_")
    float tangyuan$alpha();

    @Accessor("f_107231_")
    float tangyuan$roll();

    @Accessor("f_107204_")
    float tangyuan$oRoll();

    @Invoker("m_6355_")
    int tangyuan$getLightColor(float partialTick);
}
