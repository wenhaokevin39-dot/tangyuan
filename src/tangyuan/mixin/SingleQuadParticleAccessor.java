package tangyuan.mixin;

import net.minecraft.client.particle.SingleQuadParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = SingleQuadParticle.class, remap = false)
public interface SingleQuadParticleAccessor {
    @Invoker("m_5970_")
    float tangyuan$getU0();

    @Invoker("m_5952_")
    float tangyuan$getU1();

    @Invoker("m_5951_")
    float tangyuan$getV0();

    @Invoker("m_5950_")
    float tangyuan$getV1();
}
