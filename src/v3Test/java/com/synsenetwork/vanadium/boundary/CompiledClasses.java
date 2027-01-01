package com.synsenetwork.vanadium.boundary;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The classes that a {@link BoundaryScan} is about, and what they use from the test class path: Minecraft, the
 * libraries and the JDK. All of them are read as bytes, and none is loaded or initialized.
 */
final class CompiledClasses {
    private static final String ROOT = "com/synsenetwork/vanadium/";
    private static final ClassLoader CLASS_PATH = CompiledClasses.class.getClassLoader();

    /**
     * A lambda or method reference in a checked class.
     *
     * @param interfaceName what it implements, with slashes
     * @param method        the interface's method
     * @param type          that method's, with the type arguments filled in
     * @param body          what is run
     * @param maker         the method that makes it
     */
    record Lambda(String interfaceName, String method, Type type, Handle body, MethodId maker) {
    }

    /** By name, in one order whatever the jar's is. */
    private final Map<String, ClassNode> checked = new TreeMap<>();
    private final List<Lambda> lambdas = new ArrayList<>();

    /** Those asked for so far; null for one that the class path doesn't have. */
    private final Map<String, @Nullable ClassNode> libraries = new HashMap<>();
    private final Map<String, Set<String>> supertypes = new HashMap<>();

    private CompiledClasses() {
    }

    /** Checks Vanadium's own classes in a release jar. */
    static CompiledClasses ofJar(Path jar) throws IOException {
        CompiledClasses classes = new CompiledClasses();
        try (ZipFile file = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : file.stream().toList()) {
                if (!entry.getName().startsWith(ROOT) || !entry.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream stream = file.getInputStream(entry)) {
                    classes.check(read(stream));
                }
            }
        }
        return classes;
    }

    /** Checks some classes of the class path, without those nested in them. */
    static CompiledClasses of(Class<?>... types) {
        CompiledClasses classes = new CompiledClasses();
        for (Class<?> type : types) {
            ClassNode node = readLibrary(Type.getInternalName(type));
            if (node == null) {
                throw new IllegalArgumentException(type + " has no class file");
            }
            classes.check(node);
        }
        return classes;
    }

    private static ClassNode read(InputStream stream) throws IOException {
        ClassNode node = new ClassNode();
        new ClassReader(stream).accept(node, ClassReader.SKIP_FRAMES);
        return node;
    }

    private static @Nullable ClassNode readLibrary(String name) {
        try (InputStream stream = CLASS_PATH.getResourceAsStream(name + ".class")) {
            return stream == null ? null : read(stream);
        } catch (IOException e) {
            throw new UncheckedIOException("Can't read " + name, e);
        }
    }

    private void check(ClassNode node) {
        this.checked.put(node.name, node);
        for (MethodNode method : node.methods) {
            MethodId maker = new MethodId(node.name, method.name, method.desc);
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof InvokeDynamicInsnNode dynamic && makesLambda(dynamic)) {
                    this.lambdas.add(new Lambda(Type.getReturnType(dynamic.desc).getInternalName(), dynamic.name,
                            (Type) dynamic.bsmArgs[2], body(dynamic), maker));
                }
            }
        }
    }

    /** Others put strings together, compare records or choose the case of a switch. */
    static boolean makesLambda(InvokeDynamicInsnNode dynamic) {
        return dynamic.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory");
    }

    static Handle body(InvokeDynamicInsnNode lambda) {
        return (Handle) lambda.bsmArgs[1];
    }

    Iterable<ClassNode> checked() {
        return this.checked.values();
    }

    boolean isChecked(String name) {
        return this.checked.containsKey(name);
    }

    List<Lambda> lambdas() {
        return this.lambdas;
    }

    /** Null if neither the checked classes nor the class path have it. */
    @Nullable ClassNode find(String name) {
        ClassNode own = this.checked.get(name);
        if (own != null) {
            return own;
        }
        if (!this.libraries.containsKey(name)) {
            this.libraries.put(name, readLibrary(name));
        }
        return this.libraries.get(name);
    }

    /** The class itself, its superclasses from the nearest up, and then all interfaces. */
    Set<String> supertypes(String name) {
        Set<String> known = this.supertypes.get(name);
        if (known != null) {
            return known;
        }

        Set<String> types = new LinkedHashSet<>();
        List<String> interfaces = new ArrayList<>();
        String type = name;
        while (type != null) {
            types.add(type);
            ClassNode node = this.find(type);
            if (node != null) {
                interfaces.addAll(node.interfaces);
            }
            type = node == null ? null : node.superName;
        }
        for (String implemented : interfaces) {
            types.addAll(this.supertypes(implemented));
        }
        this.supertypes.put(name, types);
        return types;
    }

    boolean isSubtype(String name, String ancestor) {
        return this.supertypes(name).contains(ancestor);
    }

    /** The checked classes that an object of this type can have: no interfaces and no abstract ones. */
    List<String> checkedObjectsOf(String type) {
        List<String> names = new ArrayList<>();
        for (ClassNode node : this.checked.values()) {
            if ((node.access & Opcodes.ACC_ABSTRACT) == 0 && this.isSubtype(node.name, type)) {
                names.add(node.name);
            }
        }
        return names;
    }

    /** Null if the class has no such method itself. */
    @Nullable MethodNode method(MethodId id) {
        ClassNode node = this.find(id.owner());
        if (node == null) {
            return null;
        }
        for (MethodNode method : node.methods) {
            if (method.name.equals(id.name()) && method.desc.equals(id.descriptor())) {
                return method;
            }
        }
        return null;
    }

    /** What a call on exactly this class runs, inherited or not. An abstract method if there is no other, or null. */
    @Nullable MethodId resolve(String type, String name, String descriptor) {
        MethodId declared = null;
        for (String owner : this.supertypes(type)) {
            MethodId id = new MethodId(owner, name, descriptor);
            MethodNode method = this.method(id);
            if (method == null) {
                continue;
            }
            if ((method.access & Opcodes.ACC_ABSTRACT) == 0) {
                return id;
            }
            if (declared == null) {
                declared = id;
            }
        }
        return declared;
    }

    /** The methods of a class with one of these names, overloads and bridges too. Fails for a name that is gone. */
    List<MethodId> declared(String owner, String... names) {
        ClassNode node = this.find(owner);
        if (node == null) {
            throw new AssertionError("There is no class " + owner);
        }

        List<MethodId> found = new ArrayList<>();
        for (String name : names) {
            int before = found.size();
            for (MethodNode method : node.methods) {
                if (method.name.equals(name)) {
                    found.add(new MethodId(owner, method.name, method.desc));
                }
            }
            if (found.size() == before) {
                throw new AssertionError("There is no method " + name + " in " + owner);
            }
        }
        return found;
    }

    /** What the checked classes and lambdas have for a method of an interface. */
    List<MethodId> implementations(MethodId method) {
        Set<MethodId> found = new LinkedHashSet<>();
        for (String type : this.checkedObjectsOf(method.owner())) {
            MethodId implementation = this.resolve(type, method.name(), method.descriptor());
            if (implementation == null) {
                throw new AssertionError(type + " has no " + method);
            }
            found.add(implementation);
        }

        for (Lambda lambda : this.lambdas) {
            if (!lambda.method().equals(method.name()) || !this.isSubtype(lambda.interfaceName(), method.owner())) {
                continue;
            }
            Handle body = lambda.body();
            MethodId implementation = this.resolve(body.getOwner(), body.getName(), body.getDesc());
            if (implementation == null) {
                throw new AssertionError("The body of a lambda in " + lambda.maker() + " is missing");
            }
            found.add(implementation);
        }
        return List.copyOf(found);
    }
}
