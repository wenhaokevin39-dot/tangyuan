package tangyuan.mixin;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.NamedGuiOverlay;
import net.minecraftforge.eventbus.api.Event;
import net.minecraftforge.eventbus.api.IEventBus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import tangyuan.hud.HudBatchPipeline;
import tangyuan.hud.OverlayEventFastDispatcher;
import tangyuan.profile.HudProfiler;
import tangyuan.profile.RenderProfiler;

/**
 * Brackets ForgeGui.render() with HudBatchPipeline frame boundaries, inserts
 * strict painter's-algorithm flush barriers around every overlay and event hook,
 * routes overlay Pre/Post through OverlayEventFastDispatcher when enabled, and
 * profiles RenderGuiEvent.Pre/Post + NamedGuiOverlay pre/render/post.
 */
@Mixin(value = ForgeGui.class, remap = false)
abstract class ForgeGuiMixin {
    @Inject(method = "m_280421_(Lnet/minecraft/client/gui/GuiGraphics;F)V", at = @At("HEAD"))
    private void tangyuan$hudBegin(GuiGraphics gui, float partialTick, CallbackInfo ci) {
        HudBatchPipeline.beginHudFrame();
    }

    @Inject(method = "m_280421_(Lnet/minecraft/client/gui/GuiGraphics;F)V", at = @At("RETURN"))
    private void tangyuan$hudEnd(GuiGraphics gui, float partialTick, CallbackInfo ci) {
        HudBatchPipeline.endHudFrame();
        HudProfiler.endHudFrame();
    }

    @Redirect(
            method = "m_280421_(Lnet/minecraft/client/gui/GuiGraphics;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/eventbus/api/IEventBus;post(Lnet/minecraftforge/eventbus/api/Event;)Z",
                    ordinal = 0
            )
    )
    private boolean tangyuan$postGuiPre(IEventBus bus, Event event) {
        if (!RenderProfiler.isSampling()) {
            try {
                return bus.post(event);
            } finally {
                HudBatchPipeline.flushBarrier();
            }
        }
        HudProfiler.enter("event:RenderGuiEvent.Pre", "event");
        try {
            return bus.post(event, HudProfiler.DISPATCHER_GUI_PRE);
        } finally {
            HudBatchPipeline.flushBarrier();
            HudProfiler.exit();
        }
    }

    @Redirect(
            method = "m_280421_(Lnet/minecraft/client/gui/GuiGraphics;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/eventbus/api/IEventBus;post(Lnet/minecraftforge/eventbus/api/Event;)Z",
                    ordinal = 1
            )
    )
    private boolean tangyuan$postGuiPost(IEventBus bus, Event event) {
        HudBatchPipeline.flushBarrier();
        if (!RenderProfiler.isSampling()) {
            try {
                return bus.post(event);
            } finally {
                HudBatchPipeline.flushBarrier();
            }
        }
        HudProfiler.enter("event:RenderGuiEvent.Post", "event");
        try {
            return bus.post(event, HudProfiler.DISPATCHER_GUI_POST);
        } finally {
            HudBatchPipeline.flushBarrier();
            HudProfiler.exit();
        }
    }

    @Inject(
            method = "pre(Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;Lnet/minecraft/client/gui/GuiGraphics;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$overlayPreEnter(NamedGuiOverlay overlay, GuiGraphics gui, CallbackInfoReturnable<Boolean> cir) {
        HudProfiler.enterOverlayPre(overlay);
        if (HudBatchPipeline.isEnabled() && !OverlayEventFastDispatcher.isLatched()) {
            boolean canceled;
            try {
                canceled = OverlayEventFastDispatcher.postPre((ForgeGui) (Object) this, overlay, gui);
            } finally {
                HudBatchPipeline.flushBarrier();
                HudProfiler.exit();
            }
            cir.setReturnValue(canceled);
        }
    }

    @Inject(
            method = "pre(Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;Lnet/minecraft/client/gui/GuiGraphics;)Z",
            at = @At("RETURN")
    )
    private void tangyuan$overlayPreExit(NamedGuiOverlay overlay, GuiGraphics gui, CallbackInfoReturnable<Boolean> cir) {
        HudBatchPipeline.flushBarrier();
        HudProfiler.exit();
    }

    @Inject(
            method = "post(Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;Lnet/minecraft/client/gui/GuiGraphics;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tangyuan$overlayPostEnter(NamedGuiOverlay overlay, GuiGraphics gui, CallbackInfo ci) {
        HudProfiler.enterOverlayPost(overlay);
        if (HudBatchPipeline.isEnabled() && !OverlayEventFastDispatcher.isLatched()) {
            try {
                OverlayEventFastDispatcher.postPost((ForgeGui) (Object) this, overlay, gui);
            } finally {
                HudBatchPipeline.flushBarrier();
                HudProfiler.exit();
            }
            ci.cancel();
        }
    }

    @Inject(
            method = "post(Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;Lnet/minecraft/client/gui/GuiGraphics;)V",
            at = @At("RETURN")
    )
    private void tangyuan$overlayPostExit(NamedGuiOverlay overlay, GuiGraphics gui, CallbackInfo ci) {
        HudBatchPipeline.flushBarrier();
        HudProfiler.exit();
    }

    @Inject(
            method = "lambda$render$0(Lnet/minecraft/client/gui/GuiGraphics;FLnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/gui/overlay/IGuiOverlay;render(Lnet/minecraftforge/client/gui/overlay/ForgeGui;Lnet/minecraft/client/gui/GuiGraphics;FII)V",
                    shift = At.Shift.BEFORE
            )
    )
    private void tangyuan$overlayRenderEnter(GuiGraphics gui, float partialTick, NamedGuiOverlay overlay, CallbackInfo ci) {
        HudProfiler.enterOverlayRender(overlay);
    }

    @Inject(
            method = "lambda$render$0(Lnet/minecraft/client/gui/GuiGraphics;FLnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/gui/overlay/IGuiOverlay;render(Lnet/minecraftforge/client/gui/overlay/ForgeGui;Lnet/minecraft/client/gui/GuiGraphics;FII)V",
                    shift = At.Shift.AFTER
            )
    )
    private void tangyuan$overlayRenderExit(GuiGraphics gui, float partialTick, NamedGuiOverlay overlay, CallbackInfo ci) {
        HudBatchPipeline.flushBarrier();
        HudProfiler.exit();
    }
}
