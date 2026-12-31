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
     * Names and descriptors of the methods the pinned C2ME release merges, by target internal name, as read from its
     * nested {@code c2me-fabric-rewrites-chunk-system} jar ({@code MixinPointOfInterestStorage},
     * {@code MixinWorldChunk}). Live checks exercise the hooks into them.
     */
    private static final Map<String, List<String>> C2ME_MERGED = Map.of(
            "net/minecraft/world/entity/ai/village/poi/PoiManager",
            List.of("c2me$shouldUnloadPoi(Lnet/minecraft/world/level/ChunkPos;)Z"),
            "net/minecraft/world/level/chunk/LevelChunk",
            List.of("c2me$setBlockTicking(Z)V"));

    /** The same for each Lithium mixin class. */
    private final Map<String, List<String>> lithiumMerged = new HashMap<>();

    MixinTargetsTest() throws IOException {
        for (String name : mixins("lithium.mixins.json")) {
            ClassNode mixin = read(name.replace('.', '/'));
            for (String target : targets(mixin)) {
                this.lithiumMerged.computeIfAbsent(target, _ -> new ArrayList<>()).addAll(methods(mixin));
            }
        }
    }

    @TestFactory
    List<DynamicTest> vanillaBindings() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (String name : mixins("vanadium.mixins.json")) {
            ClassNode mixin = read(name.replace('.', '/'));
            List<ClassNode> targets = new ArrayList<>();
            for (String target : targets(mixin)) {
                targets.add(read(target));
            }

            assertFalse(targets.isEmpty(), "No mixin targets: " + name);
            for (ClassNode target : targets) {
                tests.add(DynamicTest.dynamicTest(
                        name + " -> " + target.name, () -> this.check(mixin, target, targets)));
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

    /** @param targets all of the mixin's */
    private void check(ClassNode mixin, ClassNode target, List<ClassNode> targets) throws IOException {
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
                boolean needsMember = kind.equals("Shadow") || kind.equals("Overwrite");
                if (needsMember && !hasMethod(target, method.name, method.desc)) {
                    missing.add(kind.toLowerCase(Locale.ROOT) + " " + method.name + method.desc);
                }
                List<?> selectors = list(annotation, "method");
                for (Object selector : selectors) {
                    // Each target may have a method of its own for one injection.
                    if (targets.stream().noneMatch(other -> this.finds(other, selector.toString()))) {
                        missing.add("injection " + selector);
                    }
                }
                if (!selectors.isEmpty()
                        && selectors.stream().noneMatch(selector -> this.finds(target, selector.toString()))) {
                    missing.add("any injection of " + method.name);
                }
                if (kind.equals("WrapMethod")) {
                    checkSignature(target, method, selectors, missing);
                }
            }
        }
        assertTrue(missing.isEmpty(), String.join("\n", missing));
    }

    /** Whether the target has the method that an injection names, by itself or from Lithium or C2ME. */
    private boolean finds(ClassNode target, String selector) {
        List<String> found = select(methods(target), selector);
        found.addAll(select(this.lithiumMerged.getOrDefault(target.name, List.of()), selector));
        found.addAll(select(C2ME_MERGED.getOrDefault(target.name, List.of()), selector));
        return !found.isEmpty() || selector.contains("*");
    }

    /** A selector is a method's name, with or without its descriptor. */
    private static List<String> select(List<String> methods, String selector) {
        List<String> selected = new ArrayList<>();
        for (String method : methods) {
            if (method.equals(selector) || method.startsWith(selector + "(")) {
                selected.add(method);
            }
        }
        return selected;
    }

    private static List<String> methods(ClassNode node) {
        return node.methods.stream().map(method -> method.name + method.desc).toList();
    }

    /** A {@code @WrapMethod} handler has the parameters of what it wraps, and the {@code Operation} after them. */
    private static void checkSignature(ClassNode target, MethodNode handler, List<?> selectors, List<String> missing) {
        Type[] parameters = Type.getArgumentTypes(handler.desc);
        String wrapped = Type.getMethodDescriptor(Type.getReturnType(handler.desc),
                Arrays.copyOf(parameters, parameters.length - 1));
        for (Object selector : selectors) {
            List<String> selected = select(methods(target), selector.toString());
            if (!selected.isEmpty() && selected.stream().noneMatch(method -> method.endsWith(wrapped))) {
                missing.add(handler.name + " wraps " + wrapped + ", but there is " + selected);
            }
        }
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
