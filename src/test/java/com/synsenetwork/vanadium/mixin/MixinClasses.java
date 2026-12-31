package com.synsenetwork.vanadium.mixin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The mixin configs and classes on the test classpath, read without loading or applying any of them. */
final class MixinClasses {
    private static final ClassLoader RESOURCES = MixinClasses.class.getClassLoader();

    private MixinClasses() {
    }

    static JsonObject config(String file) throws IOException {
        try (Reader reader = new InputStreamReader(RESOURCES.getResourceAsStream(file), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    /** The class names of the mixins that a config registers for both sides. */
    static List<String> registered(JsonObject config) {
        List<String> names = new ArrayList<>();
        for (JsonElement mixin : config.getAsJsonArray("mixins")) {
            names.add(config.get("package").getAsString() + "." + mixin.getAsString());
        }
        return names;
    }

    /** @param name with dots or, as in bytecode, with slashes */
    static ClassNode read(String name) throws IOException {
        try (InputStream stream = RESOURCES.getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (stream == null) {
                throw new IOException("Missing class " + name);
            }

            ClassNode node = new ClassNode();
            new ClassReader(stream).accept(node,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        }
    }

    /** The internal names of a mixin's targets; none if the class isn't a mixin. */
    static List<String> targets(ClassNode mixin) {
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

    static List<AnnotationNode> annotations(@Nullable List<AnnotationNode> visible,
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
    static List<?> list(AnnotationNode annotation, String element) {
        if (annotation.values == null) {
            return List.of();
        }

        // The elements' names and values take turns.
        for (int i = 0; i < annotation.values.size(); i += 2) {
            if (annotation.values.get(i).equals(element)) {
                return (List<?>) annotation.values.get(i + 1);
            }
        }
        return List.of();
    }
}
