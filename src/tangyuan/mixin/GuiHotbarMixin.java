package tangyuan.mixin;

import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import tangyuan.hud.HotbarItemFboCache;

/**
 * Routes hotbar/offhand 3D item icon rendering inside Gui.renderSlot through
 * HotbarItemFboCache's 10-slot atlas FBO.
 */
@Mixin(value = Gui.class, remap = false)
abstract class GuiHotbarMixin {
    @Redirect(
            method = "m_280585_(Lnet/minecraft/client/gui/GuiGraphics;IIFLnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/GuiGraphics;m_280638_(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;III)V"
            )
    )
    private void tangyuan$cachedHotbarItem(
            GuiGraphics gui,
            LivingEntity entity,
            ItemStack stack,
            int x,
            int y,
            int seed
    ) {
        HotbarItemFboCache.renderHotbarItem(gui, entity, stack, x, y, seed);
    }
}
