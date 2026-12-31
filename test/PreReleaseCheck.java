package tangyuan.verify;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.DataInputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import tangyuan.Settings;
import tangyuan.mixin.TangyuanMixinPlugin;

/**
 * Automated pre-release audit checks:
 * 1. Dedicated-server safety: Tangyuan.class has zero client/GPU/GUI/soft-dep references.
 * 2. Soft-dep isolation: TangyuanClientBootstrap.class has zero Embeddium/Sodium references.
 * 3. Mixin config cleanliness: client-only, empty/absent mixins & server arrays, expected plugin.
 * 4. Default config hygiene: LOG_STATS defaults to false and logStats() returns false unloaded.
 * 5. Mixin plugin gating: standard client mixins enabled; absent optional targets safely gated.
 */
public final class PreReleaseCheck {
    private static final String[] TANGYUAN_FORBIDDEN = {
            "net/minecraft/client/",
            "com/mojang/blaze3d/",
            "org/lwjgl/",
            "org/embeddedt/",
            "me/jellysquid/",
            "tangyuan/gl/",
            "tangyuan/hud/",
            "tangyuan/vanilla/",
            "tangyuan/gui/"
    };

    private static final String[] BOOTSTRAP_FORBIDDEN = {
            "org/embeddedt/",
            "me/jellysquid/"
    };

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkText(String context, String text, String[] forbidden, List<String> violations) {
        if (text == null) return;
        for (String prefix : forbidden) {
            if (text.contains(prefix)) {
                violations.add(context + " references forbidden '" + prefix + "' in: " + text);
            }
        }
    }

    private static void checkAnnotations(String context, List<AnnotationNode> anns, String[] forbidden, List<String> violations) {
        if (anns == null) return;
        for (AnnotationNode ann : anns) {
            checkText(context + " annotation", ann.desc, forbidden, violations);
        }
    }

    private static void checkConstantPool(String className, byte[] bytes, String[] forbidden, List<String> violations) throws Exception {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = in.readInt();
            check(magic == 0xCAFEBABE, "Invalid class magic for " + className);
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int cpCount = in.readUnsignedShort();
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> { // CONSTANT_Utf8
                        String utf8 = in.readUTF();
                        checkText(className + " cp#" + i, utf8, forbidden, violations);
                    }
                    case 3, 4 -> in.skipBytes(4); // Int, Float
                    case 5, 6 -> { in.skipBytes(8); i++; } // Long, Double (2 slots)
                    case 7, 8, 16, 19, 20 -> in.skipBytes(2); // Class, String, MethodType, Module, Package
                    case 9, 10, 11, 12, 17, 18 -> in.skipBytes(4); // Fieldref, Methodref, InterfaceMethodref, NameAndType, Dynamic, InvokeDynamic
                    case 15 -> in.skipBytes(3); // MethodHandle
                    default -> throw new AssertionError("Unknown constant pool tag " + tag + " in " + className);
                }
            }
        }
    }

    private static void checkClassRefs(Path classFile, String label, String[] forbidden) throws Exception {
        check(Files.exists(classFile), "Missing compiled class: " + classFile);
        byte[] bytes = Files.readAllBytes(classFile);
        List<String> violations = new ArrayList<>();

        ClassReader cr = new ClassReader(bytes);
        ClassNode cn = new ClassNode(Opcodes.ASM9);
        cr.accept(cn, 0);

        checkText(label + " superName", cn.superName, forbidden, violations);
        if (cn.interfaces != null) {
            for (String iface : cn.interfaces) {
                checkText(label + " interface", iface, forbidden, violations);
            }
        }
        checkAnnotations(label, cn.visibleAnnotations, forbidden, violations);
        checkAnnotations(label, cn.invisibleAnnotations, forbidden, violations);

        if (cn.fields != null) {
            for (FieldNode f : cn.fields) {
                checkText(label + " field " + f.name + " desc", f.desc, forbidden, violations);
                checkText(label + " field " + f.name + " sig", f.signature, forbidden, violations);
                checkAnnotations(label + " field " + f.name, f.visibleAnnotations, forbidden, violations);
                checkAnnotations(label + " field " + f.name, f.invisibleAnnotations, forbidden, violations);
            }
        }

        if (cn.methods != null) {
            for (MethodNode m : cn.methods) {
                String mc = label + "." + m.name;
                checkText(mc + " desc", m.desc, forbidden, violations);
                checkText(mc + " sig", m.signature, forbidden, violations);
                if (m.exceptions != null) {
                    for (String ex : m.exceptions) {
                        checkText(mc + " exception", ex, forbidden, violations);
                    }
                }
                checkAnnotations(mc, m.visibleAnnotations, forbidden, violations);
                checkAnnotations(mc, m.invisibleAnnotations, forbidden, violations);
                if (m.tryCatchBlocks != null) {
                    for (TryCatchBlockNode tcb : m.tryCatchBlocks) {
                        checkText(mc + " catch", tcb.type, forbidden, violations);
                    }
                }
                if (m.localVariables != null) {
                    for (LocalVariableNode lv : m.localVariables) {
                        checkText(mc + " local " + lv.name, lv.desc, forbidden, violations);
                        checkText(mc + " local sig " + lv.name, lv.signature, forbidden, violations);
                    }
                }
                if (m.instructions != null) {
                    for (AbstractInsnNode insn : m.instructions) {
                        if (insn instanceof TypeInsnNode ti) {
                            checkText(mc + " typeInsn", ti.desc, forbidden, violations);
                        } else if (insn instanceof FieldInsnNode fi) {
                            checkText(mc + " fieldInsn owner", fi.owner, forbidden, violations);
                            checkText(mc + " fieldInsn desc", fi.desc, forbidden, violations);
                        } else if (insn instanceof MethodInsnNode mi) {
                            checkText(mc + " methodInsn owner", mi.owner, forbidden, violations);
                            checkText(mc + " methodInsn desc", mi.desc, forbidden, violations);
                        } else if (insn instanceof InvokeDynamicInsnNode idi) {
                            checkText(mc + " indy desc", idi.desc, forbidden, violations);
                            checkHandle(mc + " indy bsm", idi.bsm, forbidden, violations);
                            if (idi.bsmArgs != null) {
                                for (Object arg : idi.bsmArgs) {
                                    checkConstArg(mc + " indy arg", arg, forbidden, violations);
                                }
                            }
                        } else if (insn instanceof LdcInsnNode ldc) {
                            checkConstArg(mc + " ldc", ldc.cst, forbidden, violations);
                        }
                    }
                }
            }
        }

        checkConstantPool(label, bytes, forbidden, violations);
        check(violations.isEmpty(), label + " reference audit failed:\n  " + String.join("\n  ", violations));
    }

    private static void checkHandle(String context, Handle h, String[] forbidden, List<String> violations) {
        if (h == null) return;
        checkText(context + " owner", h.getOwner(), forbidden, violations);
        checkText(context + " desc", h.getDesc(), forbidden, violations);
    }

    private static void checkConstArg(String context, Object arg, String[] forbidden, List<String> violations) {
        if (arg instanceof Type t) {
            checkText(context, t.getDescriptor(), forbidden, violations);
        } else if (arg instanceof Handle h) {
            checkHandle(context, h, forbidden, violations);
        } else if (arg instanceof String s) {
            checkText(context, s, forbidden, violations);
        }
    }

    private static void checkArrayAbsentOrEmpty(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return;
        JsonArray arr = obj.getAsJsonArray(key);
        check(arr.size() == 0, "Expected '" + key + "' to be empty or absent in tangyuan.mixins.json, got size " + arr.size());
    }

    public static void main(String[] args) throws Exception {
        check(args.length >= 2, "Usage: PreReleaseCheck <classesDir> <mixinsJsonPath>");
        Path classesDir = Path.of(args[0]);
        Path mixinsJson = Path.of(args[1]);

        // 1. Tangyuan.class dedicated-server safety
        checkClassRefs(classesDir.resolve("tangyuan/Tangyuan.class"), "tangyuan.Tangyuan", TANGYUAN_FORBIDDEN);

        // 2. TangyuanClientBootstrap.class Embeddium/Sodium soft-dep isolation
        checkClassRefs(classesDir.resolve("tangyuan/TangyuanClientBootstrap.class"), "tangyuan.TangyuanClientBootstrap", BOOTSTRAP_FORBIDDEN);

        // 3. tangyuan.mixins.json audit
        String rawJson = Files.readString(mixinsJson, StandardCharsets.UTF_8);
        JsonObject root = new Gson().fromJson(rawJson, JsonObject.class);
        check(root != null, "Failed to parse tangyuan.mixins.json");
        checkArrayAbsentOrEmpty(root, "mixins");
        checkArrayAbsentOrEmpty(root, "server");
        check(root.has("client") && root.getAsJsonArray("client").size() > 0,
                "Expected non-empty 'client' array in tangyuan.mixins.json");
        check("tangyuan.mixin.TangyuanMixinPlugin".equals(root.get("plugin").getAsString()),
                "Unexpected mixin plugin: " + root.get("plugin"));

        // 4. Default config hygiene
        check(Boolean.FALSE.equals(Settings.LOG_STATS.getDefault()),
                "Settings.LOG_STATS default must be false, got " + Settings.LOG_STATS.getDefault());
        check(!Settings.logStats(),
                "Settings.logStats() must return false when config is unloaded");

        // 5. Mixin plugin gating check (Mooncake/Oculus absent on test classpath)
        TangyuanMixinPlugin plugin = new TangyuanMixinPlugin();
        plugin.onLoad("tangyuan.mixin");
        check(plugin.shouldApplyMixin("net.minecraft.client.model.geom.ModelPart", "tangyuan.mixin.ModelPartRenderMixin"),
                "Standard client mixin must be applied");
        check(plugin.shouldApplyMixin("net.minecraft.client.renderer.LevelRenderer", "tangyuan.mixin.LevelRenderWorldMixin"),
                "Standard client mixin LevelRenderWorldMixin must be applied");
        check(!plugin.shouldApplyMixin("mooncake.Probes", "tangyuan.mixin.MooncakeWindowMixin"),
                "MooncakeWindowMixin must be gated off when mooncake.Probes is absent");
        check(!plugin.shouldApplyMixin("net.irisshaders.batchedentityrendering.impl.FullyBufferedMultiBufferSource",
                "tangyuan.mixin.OculusBufferSourceMixin"),
                "OculusBufferSourceMixin must be gated off when target class is absent");
        check(!plugin.shouldApplyMixin("net.irisshaders.iris.shadows.ShadowRenderer",
                "tangyuan.mixin.OculusShadowRendererMixin"),
                "OculusShadowRendererMixin must be gated off when target class is absent");

        System.out.println("PreReleaseCheck PASSED: Tangyuan server-safe, bootstrap isolated, mixins client-only, LOG_STATS=false, optional mixins gated");
    }
}
