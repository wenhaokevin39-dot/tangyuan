package tangyuan.verify;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Verifies every mixin declared in tangyuan.mixins.json against actual target jars
 * using ASM tree parsing. Ensures target classes, @Inject methods, @Accessor fields,
 * and @Invoker methods exist with matching descriptors.
 */
public final class MixinVerifyCheck {
    private static final String MIXIN_ANN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String INJECT_ANN = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String REDIRECT_ANN = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String MODIFY_ARG_ANN = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
    private static final String MODIFY_ARGS_ANN = "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;";
    private static final String MODIFY_VAR_ANN = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
    private static final String ACCESSOR_ANN = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
    private static final String INVOKER_ANN = "Lorg/spongepowered/asm/mixin/gen/Invoker;";

    private final List<JarFile> jars = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private int mixinsChecked;
    private int targetsChecked;
    private int hooksChecked;

    private MixinVerifyCheck(List<Path> jarPaths) throws IOException {
        for (Path p : jarPaths) {
            if (Files.isRegularFile(p)) {
                jars.add(new JarFile(p.toFile()));
            } else {
                throw new IOException("Missing target jar for mixin verification: " + p);
            }
        }
    }

    private void close() throws IOException {
        for (JarFile jf : jars) jf.close();
    }

    private ClassNode loadClassFromJars(String internalName) throws IOException {
        String entryName = internalName + ".class";
        for (JarFile jf : jars) {
            JarEntry entry = jf.getJarEntry(entryName);
            if (entry != null) {
                try (InputStream is = jf.getInputStream(entry)) {
                    ClassNode cn = new ClassNode();
                    new ClassReader(is).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                    return cn;
                }
            }
        }
        return null;
    }

    private static ClassNode loadClassFromDir(Path dir, String internalName) throws IOException {
        Path p = dir.resolve(internalName + ".class");
        if (!Files.isRegularFile(p)) return null;
        try (InputStream is = Files.newInputStream(p)) {
            ClassNode cn = new ClassNode();
            new ClassReader(is).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return cn;
        }
    }

    private static AnnotationNode findAnn(MethodNode mn, String desc) {
        AnnotationNode an = findAnn(mn.invisibleAnnotations, desc);
        return an != null ? an : findAnn(mn.visibleAnnotations, desc);
    }

    private static AnnotationNode findAnn(ClassNode cn, String desc) {
        AnnotationNode an = findAnn(cn.invisibleAnnotations, desc);
        return an != null ? an : findAnn(cn.visibleAnnotations, desc);
    }

    private static AnnotationNode findAnn(List<AnnotationNode> anns, String desc) {
        if (anns == null) return null;
        for (AnnotationNode an : anns) {
            if (desc.equals(an.desc)) return an;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T annValue(AnnotationNode an, String key) {
        if (an == null || an.values == null) return null;
        for (int i = 0; i < an.values.size(); i += 2) {
            if (key.equals(an.values.get(i))) {
                return (T) an.values.get(i + 1);
            }
        }
        return null;
    }

    private static List<String> extractStrings(AnnotationNode an, String key) {
        Object val = annValue(an, key);
        if (val == null) return List.of();
        if (val instanceof String s) return List.of(s);
        if (val instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof String s) out.add(s);
            }
            return out;
        }
        return List.of();
    }

    private static List<String> extractTargetClasses(AnnotationNode mixinAnn) {
        List<String> targets = new ArrayList<>();
        Object values = annValue(mixinAnn, "value");
        if (values instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Type t) targets.add(t.getInternalName());
            }
        }
        for (String t : extractStrings(mixinAnn, "targets")) {
            targets.add(t.replace('.', '/'));
        }
        return targets;
    }

    private static final String CALLBACK_INFO = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CALLBACK_INFO_RET = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";

    private static List<MethodNode> findMethods(ClassNode cn, String spec) {
        List<MethodNode> matched = new ArrayList<>();
        int paren = spec.indexOf('(');
        String name = paren >= 0 ? spec.substring(0, paren) : spec;
        String desc = paren >= 0 ? spec.substring(paren) : null;
        if (cn.methods == null) return matched;
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals(name) && (desc == null || mn.desc.equals(desc))) {
                matched.add(mn);
            }
        }
        return matched;
    }

    private static boolean hasMethod(ClassNode cn, String spec) {
        return !findMethods(cn, spec).isEmpty();
    }

    private static FieldNode findField(ClassNode cn, String name) {
        if (cn.fields == null) return null;
        for (FieldNode fn : cn.fields) {
            if (fn.name.equals(name)) return fn;
        }
        return null;
    }

    private void verifyMixin(Path classesDir, String fullClassName) throws IOException {
        String internal = fullClassName.replace('.', '/');
        ClassNode mixinNode = loadClassFromDir(classesDir, internal);
        if (mixinNode == null) {
            errors.add("Missing compiled mixin class: " + fullClassName);
            return;
        }
        AnnotationNode mixinAnn = findAnn(mixinNode, MIXIN_ANN);
        if (mixinAnn == null) {
            errors.add("Missing @Mixin annotation on: " + fullClassName);
            return;
        }
        List<String> targetNames = extractTargetClasses(mixinAnn);
        if (targetNames.isEmpty()) {
            errors.add("No @Mixin targets on: " + fullClassName);
            return;
        }
        mixinsChecked++;
        boolean isEmbeddiumRebuild = fullClassName.endsWith(".EmbeddiumRebuildMixin");
        if (isEmbeddiumRebuild
                || fullClassName.endsWith(".BufferSourceMixin")
                || fullClassName.endsWith(".OculusBufferSourceMixin")
                || fullClassName.endsWith(".LevelRenderWorldMixin")) {
            Integer priority = annValue(mixinAnn, "priority");
            if (priority == null || priority != 1500) {
                errors.add(fullClassName + ": expected @Mixin priority = 1500, got " + priority);
            }
        }
        if (fullClassName.endsWith(".ItemRendererMixin")) {
            Integer priority = annValue(mixinAnn, "priority");
            if (priority == null || priority != 50) {
                errors.add(fullClassName + ": expected @Mixin priority = 50 (< 100 to run before Flerovium/AR/Embeddium), got " + priority);
            }
        }
        if (fullClassName.endsWith(".ModelPartRenderMixin")
                || fullClassName.endsWith(".ModelBlockRendererMixin")) {
            Integer priority = annValue(mixinAnn, "priority");
            if (priority == null || priority != 500) {
                errors.add(fullClassName + ": expected @Mixin priority = 500 (< 800 to run before AR/Embeddium at HEAD), got " + priority);
            }
        }
        List<ClassNode> targetNodes = new ArrayList<>();
        for (String tName : targetNames) {
            ClassNode tn = loadClassFromJars(tName);
            if (tn == null) {
                errors.add(fullClassName + ": target class not found in jars: " + tName);
            } else {
                targetsChecked++;
                targetNodes.add(tn);
            }
        }
        if (targetNodes.isEmpty() || mixinNode.methods == null) return;

        List<String> foundEmbeddiumHooks = new ArrayList<>();
        for (MethodNode mn : mixinNode.methods) {
            verifyInjector(fullClassName, targetNodes, mn, INJECT_ANN, false, true);
            verifyInjector(fullClassName, targetNodes, mn, REDIRECT_ANN, true, false);
            verifyInjector(fullClassName, targetNodes, mn, MODIFY_ARG_ANN, false, false);
            verifyInjector(fullClassName, targetNodes, mn, MODIFY_ARGS_ANN, false, false);
            verifyInjector(fullClassName, targetNodes, mn, MODIFY_VAR_ANN, false, false);
            if (isEmbeddiumRebuild) {
                AnnotationNode inj = findAnn(mn, INJECT_ANN);
                if (inj != null) foundEmbeddiumHooks.addAll(extractStrings(inj, "method"));
            }

            AnnotationNode accessor = findAnn(mn, ACCESSOR_ANN);
            if (accessor != null) {
                String fieldName = annValue(accessor, "value");
                if (fieldName == null || fieldName.isEmpty()) {
                    errors.add(fullClassName + "." + mn.name + ": @Accessor missing explicit field name");
                } else {
                    hooksChecked++;
                    for (ClassNode tn : targetNodes) {
                        FieldNode fn = findField(tn, fieldName);
                        if (fn == null) {
                            errors.add(fullClassName + "." + mn.name + ": @Accessor field '" + fieldName + "' not found in " + tn.name);
                        } else {
                            Type expectedFieldType = Type.getReturnType(mn.desc);
                            if (expectedFieldType.getSort() == Type.VOID) {
                                Type[] args = Type.getArgumentTypes(mn.desc);
                                if (args.length == 1) expectedFieldType = args[0];
                            }
                            if (!expectedFieldType.getDescriptor().equals(fn.desc)) {
                                errors.add(fullClassName + "." + mn.name + ": @Accessor field '" + fieldName
                                        + "' descriptor mismatch (handler " + expectedFieldType.getDescriptor()
                                        + ", target " + fn.desc + ")");
                            }
                        }
                    }
                }
            }

            AnnotationNode invoker = findAnn(mn, INVOKER_ANN);
            if (invoker != null) {
                String methodName = annValue(invoker, "value");
                if (methodName == null || methodName.isEmpty()) {
                    errors.add(fullClassName + "." + mn.name + ": @Invoker missing explicit method name");
                } else {
                    hooksChecked++;
                    for (ClassNode tn : targetNodes) {
                        if (!hasMethod(tn, methodName + mn.desc) && !hasMethod(tn, methodName)) {
                            errors.add(fullClassName + "." + mn.name + ": @Invoker method '" + methodName + "' not found in " + tn.name);
                        }
                    }
                }
            }
        }
        if (isEmbeddiumRebuild) {
            for (String required : new String[]{"onSectionAdded(III)V", "onSectionRemoved(III)V", "destroy()V"}) {
                if (!foundEmbeddiumHooks.contains(required)) {
                    errors.add(fullClassName + ": missing required @Inject hook for " + required);
                }
            }
        }
    }

    private void verifyInjector(String mixinName, List<ClassNode> targetNodes, MethodNode mn, String annDesc, boolean isRedirect, boolean isInject) {
        AnnotationNode an = findAnn(mn, annDesc);
        if (an == null) return;
        List<String> methods = extractStrings(an, "method");
        for (String spec : methods) {
            hooksChecked++;
            for (ClassNode tn : targetNodes) {
                if (isRedirect && (tn.name.endsWith("CopycatBlockEntity") || tn.name.endsWith("BlockEntityUtils"))) {
                    errors.add(mixinName + "." + mn.name + ": forbidden @Redirect on " + tn.name + "." + spec);
                }
                List<MethodNode> matches = findMethods(tn, spec);
                if (matches.isEmpty()) {
                    errors.add(mixinName + "." + mn.name + ": target method '" + spec + "' not found in " + tn.name);
                } else if (isInject) {
                    for (MethodNode target : matches) {
                        verifyInjectDescriptor(mixinName, tn.name, mn, target);
                    }
                }
            }
        }
    }

    private void verifyInjectDescriptor(String mixinName, String targetClassName, MethodNode handler, MethodNode target) {
        String loc = mixinName + "." + handler.name + handler.desc + " -> " + targetClassName + "." + target.name + target.desc;

        // a) Handler must return void (V)
        Type handlerRet = Type.getReturnType(handler.desc);
        if (handlerRet.getSort() != Type.VOID) {
            errors.add(loc + ": @Inject handler must return void, got " + handlerRet.getDescriptor());
        }

        // b) Staticness must match
        boolean targetStatic = (target.access & Opcodes.ACC_STATIC) != 0;
        boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
        if (targetStatic != handlerStatic) {
            errors.add(loc + ": static mismatch (target static=" + targetStatic + ", handler static=" + handlerStatic + ")");
        }

        // c) Trailing callback parameter must match target return type
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        Type[] targetArgs = Type.getArgumentTypes(target.desc);
        Type targetRet = Type.getReturnType(target.desc);
        String expectedCb = (targetRet.getSort() == Type.VOID) ? CALLBACK_INFO : CALLBACK_INFO_RET;

        if (handlerArgs.length == 0) {
            errors.add(loc + ": missing trailing callback parameter " + expectedCb);
            return;
        }
        String lastDesc = handlerArgs[handlerArgs.length - 1].getDescriptor();
        if (!expectedCb.equals(lastDesc)) {
            errors.add(loc + ": invalid callback type " + lastDesc + " (expected " + expectedCb + " for target return " + targetRet.getDescriptor() + ")");
        }

        // d) Leading parameters (if any) must match target parameter types in order (allow Object for erased/pseudo types)
        int prefixCount = handlerArgs.length - 1;
        if (prefixCount > 0) {
            if (prefixCount != targetArgs.length) {
                errors.add(loc + ": parameter count mismatch before callback (handler has " + prefixCount + ", target has " + targetArgs.length + ")");
            } else {
                for (int i = 0; i < prefixCount; i++) {
                    String hDesc = handlerArgs[i].getDescriptor();
                    String tDesc = targetArgs[i].getDescriptor();
                    if (!hDesc.equals(tDesc)) {
                        boolean erasedObject = "Ljava/lang/Object;".equals(hDesc) && targetArgs[i].getSort() == Type.OBJECT;
                        if (!erasedObject) {
                            errors.add(loc + ": param[" + i + "] mismatch (handler " + hDesc + ", target " + tDesc + ")");
                        }
                    }
                }
            }
        }
    }

    private static List<String> parseMixinNames(Path jsonPath) throws IOException {
        String raw = Files.readString(jsonPath, StandardCharsets.UTF_8);
        Matcher pkgM = Pattern.compile("\"package\"\\s*:\\s*\"([^\"]+)\"").matcher(raw);
        if (!pkgM.find()) throw new IOException("No package in " + jsonPath);
        String pkg = pkgM.group(1);

        List<String> out = new ArrayList<>();
        for (String key : new String[]{"mixins", "client"}) {
            Matcher arrM = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[([^]]*)]").matcher(raw);
            if (!arrM.find()) continue;
            Matcher itemM = Pattern.compile("\"([^\"]+)\"").matcher(arrM.group(1));
            while (itemM.find()) {
                out.add(pkg + "." + itemM.group(1));
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException("Usage: MixinVerifyCheck <mixins.json> <classesDir> <jar...>");
        }
        Path jsonPath = Path.of(args[0]);
        Path classesDir = Path.of(args[1]);
        List<Path> jarPaths = new ArrayList<>();
        for (int i = 2; i < args.length; i++) jarPaths.add(Path.of(args[i]));

        List<String> mixins = parseMixinNames(jsonPath);
        MixinVerifyCheck verifier = new MixinVerifyCheck(jarPaths);
        try {
            for (String m : mixins) {
                verifier.verifyMixin(classesDir, m);
            }
        } finally {
            verifier.close();
        }
        if (!verifier.errors.isEmpty()) {
            for (String e : verifier.errors) System.err.println("MIXIN VERIFY ERROR: " + e);
            throw new AssertionError("Mixin verification failed with " + verifier.errors.size() + " error(s)");
        }
        if (verifier.hooksChecked == 0) {
            throw new AssertionError("Mixin verification found 0 hooks to check!");
        }
        System.out.println("MixinVerifyCheck: " + verifier.mixinsChecked + " mixins, "
                + verifier.targetsChecked + " target classes, "
                + verifier.hooksChecked + " hooks verified");
    }
}
