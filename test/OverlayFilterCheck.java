package tangyuan.hud;

import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.gui.overlay.NamedGuiOverlay;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import tangyuan.hud.OverlayEventFastDispatcher.FilterKind;
import tangyuan.hud.OverlayEventFastDispatcher.FilterResult;

/**
 * Verifies the conservative ASM entry-guard analyzer in OverlayEventFastDispatcher
 * across all positive whitelist, dead-branch, side-effect, and blacklist patterns.
 */
public final class OverlayFilterCheck {
    public static final ResourceLocation CUSTOM_RL = new ResourceLocation("examplemod", "custom_bar");
    public static int SIDE_EFFECT;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static MethodNode makeMethod(boolean isStatic) {
        int access = Opcodes.ACC_PUBLIC | (isStatic ? Opcodes.ACC_STATIC : 0);
        MethodNode mn = new MethodNode(access, "onOverlay", "(Lnet/minecraftforge/client/event/RenderGuiOverlayEvent;)V", null, null);
        mn.maxLocals = 4;
        mn.maxStack = 4;
        return mn;
    }

    private static void emitGetOverlay(MethodNode mn, int eventSlot) {
        mn.instructions.add(new VarInsnNode(Opcodes.ALOAD, eventSlot));
        mn.instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "net/minecraftforge/client/event/RenderGuiOverlayEvent",
                "getOverlay",
                "()Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;",
                false
        ));
    }

    private static void emitGetOverlayId(MethodNode mn, int eventSlot) {
        emitGetOverlay(mn, eventSlot);
        mn.instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "net/minecraftforge/client/gui/overlay/NamedGuiOverlay",
                "id",
                "()Lnet/minecraft/resources/ResourceLocation;",
                false
        ));
    }

    private static void emitVanillaId(MethodNode mn, String enumName) {
        mn.instructions.add(new FieldInsnNode(
                Opcodes.GETSTATIC,
                "net/minecraftforge/client/gui/overlay/VanillaGuiOverlay",
                enumName,
                "Lnet/minecraftforge/client/gui/overlay/VanillaGuiOverlay;"
        ));
        mn.instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "net/minecraftforge/client/gui/overlay/VanillaGuiOverlay",
                "id",
                "()Lnet/minecraft/resources/ResourceLocation;",
                false
        ));
    }

    private static void emitVanillaType(MethodNode mn, String enumName) {
        mn.instructions.add(new FieldInsnNode(
                Opcodes.GETSTATIC,
                "net/minecraftforge/client/gui/overlay/VanillaGuiOverlay",
                enumName,
                "Lnet/minecraftforge/client/gui/overlay/VanillaGuiOverlay;"
        ));
        mn.instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "net/minecraftforge/client/gui/overlay/VanillaGuiOverlay",
                "type",
                "()Lnet/minecraftforge/client/gui/overlay/NamedGuiOverlay;",
                false
        ));
    }

    public static void main(String[] args) {
        NamedGuiOverlay hotbar = new NamedGuiOverlay(new ResourceLocation("minecraft", "hotbar"), null);
        NamedGuiOverlay food = new NamedGuiOverlay(new ResourceLocation("minecraft", "food_level"), null);
        NamedGuiOverlay health = new NamedGuiOverlay(new ResourceLocation("minecraft", "player_health"), null);
        NamedGuiOverlay custom = new NamedGuiOverlay(CUSTOM_RL, null);
        NamedGuiOverlay other = new NamedGuiOverlay(new ResourceLocation("minecraft", "chat_panel"), null);

        // 1. Single VanillaGuiOverlay.HOTBAR.id().equals(event.getOverlay().id())
        {
            MethodNode mn = makeMethod(false);
            LabelNode ret = new LabelNode();
            emitVanillaId(mn, "HOTBAR");
            emitGetOverlayId(mn, 1);
            mn.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/resources/ResourceLocation", "equals", "(Ljava/lang/Object;)Z", false));
            mn.instructions.add(new JumpInsnNode(Opcodes.IFEQ, ret));
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WHITELIST && r.matches(hotbar) && !r.matches(other), "Case 1 failed: " + r.kind);
        }

        // 2. event.getOverlay() == VanillaGuiOverlay.HOTBAR.type()
        {
            MethodNode mn = makeMethod(true);
            LabelNode ret = new LabelNode();
            emitGetOverlay(mn, 0);
            emitVanillaType(mn, "HOTBAR");
            mn.instructions.add(new JumpInsnNode(Opcodes.IF_ACMPNE, ret));
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, true, true);
            check(r.kind == FilterKind.WHITELIST && r.matches(hotbar) && !r.matches(food), "Case 2 failed: " + r.kind);
        }

        // 3. Static final ResourceLocation CUSTOM_RL equality
        {
            MethodNode mn = makeMethod(false);
            LabelNode ret = new LabelNode();
            emitGetOverlayId(mn, 1);
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "CUSTOM_RL", "Lnet/minecraft/resources/ResourceLocation;"));
            mn.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/resources/ResourceLocation", "equals", "(Ljava/lang/Object;)Z", false));
            mn.instructions.add(new JumpInsnNode(Opcodes.IFEQ, ret));
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WHITELIST && r.matches(custom) && !r.matches(hotbar), "Case 3 failed: " + r.kind);
        }

        // 4. Multi-OR: if (o == FOOD_LEVEL || o == PLAYER_HEALTH) { body } else return;
        {
            MethodNode mn = makeMethod(false);
            LabelNode body = new LabelNode();
            emitGetOverlay(mn, 1);
            emitVanillaType(mn, "FOOD_LEVEL");
            mn.instructions.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, body));
            emitGetOverlay(mn, 1);
            emitVanillaType(mn, "PLAYER_HEALTH");
            mn.instructions.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, body));
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            mn.instructions.add(body);
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WHITELIST && r.matches(food) && r.matches(health) && !r.matches(hotbar),
                    "Case 4 failed: " + r.kind);
        }

        // 5. getPath().equals("hotbar")
        {
            MethodNode mn = makeMethod(false);
            LabelNode ret = new LabelNode();
            emitGetOverlayId(mn, 1);
            mn.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/resources/ResourceLocation", "m_135815_", "()Ljava/lang/String;", false));
            mn.instructions.add(new LdcInsnNode("hotbar"));
            mn.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false));
            mn.instructions.add(new JumpInsnNode(Opcodes.IFEQ, ret));
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WHITELIST && r.matches(hotbar) && !r.matches(food), "Case 5 failed: " + r.kind);
        }

        // 6. instanceof Post on Pre dispatch -> NONE
        {
            MethodNode mn = makeMethod(false);
            LabelNode ret = new LabelNode();
            mn.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
            mn.instructions.add(new TypeInsnNode(Opcodes.INSTANCEOF, "net/minecraftforge/client/event/RenderGuiOverlayEvent$Post"));
            mn.instructions.add(new JumpInsnNode(Opcodes.IFEQ, ret));
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, true, true);
            check(r.kind == FilterKind.NONE && !r.matches(hotbar), "Case 6 failed: " + r.kind);
        }

        // 7. Side-effecting PUTSTATIC before check -> MUST be WILDCARD
        {
            MethodNode mn = makeMethod(false);
            LabelNode ret = new LabelNode();
            mn.instructions.add(new InsnNode(Opcodes.ICONST_1));
            mn.instructions.add(new FieldInsnNode(Opcodes.PUTSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            emitVanillaId(mn, "HOTBAR");
            emitGetOverlayId(mn, 1);
            mn.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/resources/ResourceLocation", "equals", "(Ljava/lang/Object;)Z", false));
            mn.instructions.add(new JumpInsnNode(Opcodes.IFEQ, ret));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WILDCARD, "Case 7 MUST be WILDCARD, got " + r.kind);
        }

        // 8. Blacklist: if (HOTBAR.id().equals(event.getOverlay().id())) return; -> MUST be WILDCARD
        {
            MethodNode mn = makeMethod(false);
            LabelNode ret = new LabelNode();
            emitVanillaId(mn, "HOTBAR");
            emitGetOverlayId(mn, 1);
            mn.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/resources/ResourceLocation", "equals", "(Ljava/lang/Object;)Z", false));
            mn.instructions.add(new JumpInsnNode(Opcodes.IFNE, ret));
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WILDCARD, "Case 8 MUST be WILDCARD, got " + r.kind);
        }

        // 9. javac 2-clause OR pattern: if (overlay == HOTBAR) goto body; if (overlay != EXPERIENCE_BAR) goto ret; body: <work>; ret: return;
        {
            NamedGuiOverlay xp = new NamedGuiOverlay(new ResourceLocation("minecraft", "experience_bar"), null);
            NamedGuiOverlay crosshair = new NamedGuiOverlay(new ResourceLocation("minecraft", "crosshair"), null);
            MethodNode mn = makeMethod(false);
            LabelNode body = new LabelNode();
            LabelNode ret = new LabelNode();
            emitGetOverlay(mn, 1);
            emitVanillaType(mn, "HOTBAR");
            mn.instructions.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, body));
            emitGetOverlay(mn, 1);
            emitVanillaType(mn, "EXPERIENCE_BAR");
            mn.instructions.add(new JumpInsnNode(Opcodes.IF_ACMPNE, ret));
            mn.instructions.add(body);
            mn.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, "tangyuan/hud/OverlayFilterCheck", "SIDE_EFFECT", "I"));
            mn.instructions.add(new InsnNode(Opcodes.POP));
            mn.instructions.add(ret);
            mn.instructions.add(new InsnNode(Opcodes.RETURN));
            FilterResult r = OverlayEventFastDispatcher.analyzeOverlayFilter(OverlayFilterCheck.class, mn, false, true);
            check(r.kind == FilterKind.WHITELIST && r.matches(hotbar) && r.matches(xp) && !r.matches(crosshair),
                    "Case 9 failed: " + r.kind + " ids=" + r.allowedIds);
        }

        System.out.println("OverlayFilterCheck: all 9 symbolic entry-guard patterns passed");
    }
}
