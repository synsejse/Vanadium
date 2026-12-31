package com.synsenetwork.vanadium.compat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks member bindings without initializing Minecraft or applying mixins, against vanilla and the pinned Lithium jar
 * on the test classpath. Injections may target methods Lithium's own mixins merge into a class, and the C2ME-merged
 * methods listed in {@link #C2ME_MERGED} (C2ME is not on the test classpath).
 */
final class MixinTargetsTest {
    private static final ClassLoader RESOURCES = MixinTargetsTest.class.getClassLoader();

    /**
     * Methods the pinned C2ME release merges, by target internal name, as read from its nested
     * {@code c2me-fabric-rewrites-chunk-system} jar ({@code MixinPointOfInterestStorage}, {@code MixinWorldChunk}).
     * Hooks into them are optional ({@code require = 0}): {@code VanadiumMixinPlugin} enforces the POI unload hook
     * wherever its target exists, and live checks exercise both hooks.
     */
    private static final Map<String, List<MergedMethod>> C2ME_MERGED = Map.of(
            "net/minecraft/world/entity/ai/village/poi/PoiManager",
            List.of(new MergedMethod("c2me$shouldUnloadPoi", "(Lnet/minecraft/world/level/ChunkPos;)Z")),
            "net/minecraft/world/level/chunk/LevelChunk",
            List.of(new MergedMethod("c2me$setBlockTicking", "(Z)V")));

    /** A method that another mod's mixin adds to its targets. */
    private record MergedMethod(String name, String descriptor) {
    }

    /** Methods each Lithium mixin class adds to its targets, by target internal name. */
    private final Map<String, List<MergedMethod>> lithiumMerged = new HashMap<>();

    MixinTargetsTest() throws IOException {
        for (String name : mixins("lithium.mixins.json")) {
            ClassNode mixin = read(name.replace('.', '/'));
            for (String target : targets(mixin)) {
                List<MergedMethod> merged = this.lithiumMerged.computeIfAbsent(target, _ -> new ArrayList<>());
                for (MethodNode method : mixin.methods) {
                    merged.add(new MergedMethod(method.name, method.desc));
                }
            }
        }
    }

    @TestFactory
    List<DynamicTest> vanillaBindings() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (String name : mixins("vanadium.mixins.json")) {
            ClassNode mixin = read(name.replace('.', '/'));
            List<String> targets = targets(mixin);
            assertFalse(targets.isEmpty(), "No mixin targets: " + name);
            for (String targetName : targets) {
                ClassNode target = read(targetName);
                tests.add(DynamicTest.dynamicTest(name + " -> " + target.name, () -> this.check(mixin, target)));
            }
        }
        return tests;
    }

    /** The class names of the mixins that a config registers for both sides. */
    private static List<String> mixins(String file) throws IOException {
        try (Reader reader = new InputStreamReader(RESOURCES.getResourceAsStream(file), StandardCharsets.UTF_8)) {
            JsonObject config = JsonParser.parseReader(reader).getAsJsonObject();
            List<String> names = new ArrayList<>();
            for (JsonElement mixin : config.getAsJsonArray("mixins")) {
                names.add(config.get("package").getAsString() + "." + mixin.getAsString());
            }
            return names;
        }
    }

    private static ClassNode read(String internalName) throws IOException {
        try (InputStream stream = RESOURCES.getResourceAsStream(internalName + ".class")) {
            if (stream == null) {
                throw new IOException("Missing class " + internalName);
            }

            ClassNode node = new ClassNode();
            new ClassReader(stream).accept(node,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        }
    }

    /** The internal names of a mixin's targets; none if the class isn't a mixin. */
    private static List<String> targets(ClassNode mixin) {
        List<String> targets = new ArrayList<>();
        for (AnnotationNode annotation : annotations(mixin.visibleAnnotations, mixin.invisibleAnnotations)) {
            if (!annotation.desc.endsWith("/Mixin;")) {
                continue;
            }

            for (Object target : list(annotation, "value")) {
                targets.add(((Type) target).getInternalName());
            }
            for (Object target : list(annotation, "targets")) {
                targets.add(((String) target).replace('.', '/'));
            }
        }
        return targets;
    }

    private static List<AnnotationNode> annotations(@Nullable List<AnnotationNode> visible,
                                                    @Nullable List<AnnotationNode> invisible) {
        List<AnnotationNode> annotations = new ArrayList<>();
        if (visible != null) {
            annotations.addAll(visible);
        }
        if (invisible != null) {
            annotations.addAll(invisible);
        }
        return annotations;
    }

    /** The values of an element that is an array; none if the annotation doesn't set it. */
    private static List<?> list(AnnotationNode annotation, String element) {
        Object values = value(annotation, element);
        return values != null ? (List<?>) values : List.of();
    }

    private static @Nullable Object value(AnnotationNode annotation, String element) {
        if (annotation.values == null) {
            return null;
        }

        // The elements' names and values take turns.
        for (int i = 0; i < annotation.values.size(); i += 2) {
            if (annotation.values.get(i).equals(element)) {
                return annotation.values.get(i + 1);
            }
        }
        return null;
    }

    private void check(ClassNode mixin, ClassNode target) throws IOException {
        List<String> missing = new ArrayList<>();
        if (!hasSuperclass(target, mixin.superName)) {
            missing.add("superclass " + mixin.superName);
        }
        for (FieldNode field : mixin.fields) {
            boolean shadow = annotations(field.visibleAnnotations, field.invisibleAnnotations).stream()
                    .anyMatch(annotation -> annotation.desc.endsWith("/Shadow;"));
            if (shadow && !hasField(target, field.name, field.desc)) {
                missing.add("field " + field.name + " " + field.desc);
            }
        }
        for (MethodNode method : mixin.methods) {
            for (AnnotationNode annotation : annotations(method.visibleAnnotations, method.invisibleAnnotations)) {
                String kind = annotation.desc.substring(
                        annotation.desc.lastIndexOf('/') + 1, annotation.desc.length() - 1);
                checkMember(target, method, kind, value(annotation, "value"), missing);
                for (Object selector : list(annotation, "method")) {
                    this.checkInjection(target, method, kind, selector.toString(), missing);
                }
            }
        }
        assertTrue(missing.isEmpty(), String.join("\n", missing));
    }

    /**
     * Whether the target has the member that a method of a mixin stands for.
     *
     * @param kind the simple name of the method's annotation
     * @param member the name that the annotation gives, if it does
     */
    private static void checkMember(ClassNode target, MethodNode method, String kind, @Nullable Object member,
                                    List<String> missing) throws IOException {
        switch (kind) {
            case "Shadow", "Overwrite" -> {
                if (!hasMethod(target, method.name, method.desc)) {
                    missing.add(kind.toLowerCase(Locale.ROOT) + " " + method.name + method.desc);
                }
            }
            case "Accessor" -> {
                Type type = Type.getReturnType(method.desc);
                if (type.equals(Type.VOID_TYPE)) {
                    type = Type.getArgumentTypes(method.desc)[0];
                }
                if (!hasField(target, (String) member, type.getDescriptor())) {
                    missing.add("accessor " + member + " " + type.getDescriptor());
                }
            }
            case "Invoker" -> {
                if (!hasMethod(target, (String) member, method.desc)) {
                    missing.add("invoker " + member + method.desc);
                }
            }
        }
    }

    /** Whether there is the method that an injection names, and whether what wraps it has the same signature. */
    private void checkInjection(ClassNode target, MethodNode handler, String kind, String selector,
                                List<String> missing) {
        if (selector.contains("*")) {
            return;
        }

        int parameters = selector.indexOf('(');
        String name = parameters < 0 ? selector : selector.substring(0, parameters);
        String descriptor = parameters < 0 ? null : selector.substring(parameters);
        for (MethodNode method : target.methods) {
            if (!method.name.equals(name) || descriptor != null && !method.desc.equals(descriptor)) {
                continue;
            }

            if (kind.equals("WrapMethod") && !wrappedDescriptor(handler).equals(method.desc)) {
                missing.add(handler.name + " wraps " + wrappedDescriptor(handler) + ", but " + selector + " is "
                        + method.desc);
            }
            return;
        }

        List<MergedMethod> merged = new ArrayList<>(this.lithiumMerged.getOrDefault(target.name, List.of()));
        merged.addAll(C2ME_MERGED.getOrDefault(target.name, List.of()));
        if (merged.stream().noneMatch(method -> method.name().equals(name)
                && (descriptor == null || method.descriptor().equals(descriptor)))) {
            missing.add("injection " + selector);
        }
    }

    /** What a {@code @WrapMethod} handler takes the place of: its last parameter is the {@code Operation}. */
    private static String wrappedDescriptor(MethodNode handler) {
        Type[] parameters = Type.getArgumentTypes(handler.desc);
        return Type.getMethodDescriptor(Type.getReturnType(handler.desc),
                Arrays.copyOf(parameters, parameters.length - 1));
    }

    private static boolean hasSuperclass(ClassNode target, String name) throws IOException {
        return target.name.equals(name) || target.superName != null && hasSuperclass(read(target.superName), name);
    }

    private static boolean hasField(ClassNode target, String name, String descriptor) throws IOException {
        return target.fields.stream().anyMatch(field -> field.name.equals(name) && field.desc.equals(descriptor))
                || target.superName != null && hasField(read(target.superName), name, descriptor);
    }

    private static boolean hasMethod(ClassNode target, String name, String descriptor) throws IOException {
        if (target.methods.stream().anyMatch(method -> method.name.equals(name) && method.desc.equals(descriptor))
                || target.superName != null && hasMethod(read(target.superName), name, descriptor)) {
            return true;
        }

        for (String parent : target.interfaces) {
            if (hasMethod(read(parent), name, descriptor)) {
                return true;
            }
        }
        return false;
    }
}
