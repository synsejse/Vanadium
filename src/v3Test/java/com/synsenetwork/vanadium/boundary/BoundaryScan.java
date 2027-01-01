package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.boundary.BoundaryRules.Finding;
import com.synsenetwork.vanadium.boundary.BoundaryRules.Kind;
import com.synsenetwork.vanadium.boundary.CompiledClasses.Lambda;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows the calls from some methods and applies the {@link BoundaryRules} to everything on the way. A call on an
 * interface or a class that others extend goes to all checked classes that the object could have, and to all lambdas
 * that could be behind it, whoever made them. So it finds more than can happen rather than less.
 *
 * <p>It can't see everything:
 * <ul>
 * <li>It enters Minecraft, fastutil and JCTools, but only the method that the call names, not what mods or
 * subclasses there make of it. Of the JDK and other libraries it knows the methods that the rules name, and which
 * are synchronized, not what goes on inside or whom they call back.
 * <li>It sees the declared type of an object. A lock behind a plain {@code Map} or a {@code BlockingQueue} held as a
 * {@code Queue} has to be found in a recording.
 * <li>It skips static initializers, reflection, and overrides of {@code Object}'s methods called on a plain object.
 * <li>Mixins are not applied, and nothing proves that an object which looks immutable is, or that a loop ends.
 * </ul>
 */
final class BoundaryScan {
    private static final List<String> ENTERED_PACKAGES = List.of("com/synsenetwork/vanadium/", "net/minecraft/",
            "com/mojang/", "it/unimi/dsi/fastutil/", "org/jctools/");

    /**
     * @param site the method with the instruction
     * @param line of its source, or 0 if that is unknown
     * @param path how the scan got there
     */
    record Breach(Kind kind, MethodId site, int line, String detail, String path) {
        @Override
        public String toString() {
            return this.kind + ": " + this.site + this.site.descriptor() + " line " + this.line + " " + this.detail
                    + "\n    by " + this.path;
        }
    }

    /** Keeps the declared types of objects, which {@link BasicInterpreter} makes one of. */
    private static final class DeclaredTypes extends BasicInterpreter {
        private DeclaredTypes() {
            super(Opcodes.ASM9);
        }

        @Override
        public BasicValue newValue(@Nullable Type type) {
            return type != null && type.getSort() == Type.OBJECT ? new BasicValue(type) : super.newValue(type);
        }

        @Override
        public BasicValue merge(BasicValue first, BasicValue second) {
            if (!first.equals(second) && first.isReference() && second.isReference()) {
                return BasicValue.REFERENCE_VALUE;
            }
            return super.merge(first, second);
        }
    }

    private final CompiledClasses classes;
    private final BoundaryRules rules;

    /** Where the turn ends and something else begins. */
    private final Set<MethodId> stops;

    /** Everything that was reached, with the method it was first reached from; null for where the scan began. */
    private final Map<MethodId, @Nullable MethodId> reached = new LinkedHashMap<>();
    private final ArrayDeque<MethodId> waiting = new ArrayDeque<>();
    private final Set<Lambda> followed = new HashSet<>();
    private final Set<MethodId> stoppedAt = new HashSet<>();
    private final List<Breach> breaches = new ArrayList<>();

    /** @param stops are not entered, nor what overrides them */
    BoundaryScan(CompiledClasses classes, BoundaryRules rules, Set<MethodId> stops) {
        this.classes = classes;
        this.rules = rules;
        this.stops = stops;
    }

    void run(Collection<MethodId> roots) {
        for (MethodId root : roots) {
            MethodNode method = this.classes.method(root);
            if (method == null || method.instructions.size() == 0) {
                throw new AssertionError("There is no code to begin with in " + root);
            }
            if (!this.reached.containsKey(root)) {
                this.reached.put(root, null);
                this.waiting.add(root);
            }
        }

        while (!this.waiting.isEmpty()) {
            this.scan(this.waiting.remove());
        }
    }

    List<Breach> breaches() {
        return this.breaches;
    }

    Set<MethodId> stoppedAt() {
        return this.stoppedAt;
    }

    boolean hasReached(String owner, String name) {
        for (MethodId method : this.reached.keySet()) {
            if (method.owner().equals(owner) && method.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private void scan(MethodId id) {
        MethodNode method = this.classes.method(id);
        if ((method.access & Opcodes.ACC_SYNCHRONIZED) != 0) {
            this.note(new Finding(Kind.MONITOR, "is synchronized"), id, 0);
        }

        Frame<BasicValue>[] frames = frames(id, method);
        int line = 0;
        for (int i = 0; i < frames.length; i++) {
            AbstractInsnNode instruction = method.instructions.get(i);
            switch (instruction) {
                case LineNumberNode number -> line = number.line;
                case MethodInsnNode call -> this.call(id, line, call.getOpcode(), call.owner, call.name, call.desc,
                        argumentTypes(frames[i], call.desc));
                case InvokeDynamicInsnNode dynamic -> {
                    this.note(this.rules.ofCapture(dynamic.desc), id, line);
                    if (CompiledClasses.makesLambda(dynamic)) {
                        // Whoever gets it runs it, as far as anyone here knows.
                        this.callBody(id, line, CompiledClasses.body(dynamic));
                    }
                }
                case FieldInsnNode field -> this.note(
                        this.rules.ofField(field.getOpcode(), field.owner, field.name, field.desc), id, line);
                case TypeInsnNode type when type.getOpcode() == Opcodes.CHECKCAST ->
                        this.note(this.rules.ofCast(type.desc), id, line);
                default -> {
                    if (instruction.getOpcode() == Opcodes.MONITORENTER) {
                        this.note(new Finding(Kind.MONITOR, "has a synchronized block"), id, line);
                    }
                }
            }
        }
    }

    private static Frame<BasicValue>[] frames(MethodId id, MethodNode method) {
        try {
            return new Analyzer<>(new DeclaredTypes()).analyze(id.owner(), method);
        } catch (AnalyzerException e) {
            throw new IllegalStateException("Can't follow the types in " + id, e);
        }
    }

    /**
     * The classes that the arguments are declared with, null for those without one.
     *
     * @param frame before the call; null if the call is never reached
     */
    private static List<@Nullable String> argumentTypes(@Nullable Frame<BasicValue> frame, String descriptor) {
        int count = Type.getArgumentTypes(descriptor).length;
        List<@Nullable String> types = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Type type = frame == null ? null : frame.getStack(frame.getStackSize() - count + i).getType();
            boolean known = type != null && type.getSort() == Type.OBJECT && !type.equals(BasicInterpreter.NULL_TYPE);
            types.add(known ? type.getInternalName() : null);
        }
        return types;
    }

    private void callBody(MethodId from, int line, Handle body) {
        int opcode = switch (body.getTag()) {
            case Opcodes.H_INVOKESTATIC -> Opcodes.INVOKESTATIC;
            case Opcodes.H_INVOKEVIRTUAL -> Opcodes.INVOKEVIRTUAL;
            case Opcodes.H_INVOKEINTERFACE -> Opcodes.INVOKEINTERFACE;
            case Opcodes.H_INVOKESPECIAL, Opcodes.H_NEWINVOKESPECIAL -> Opcodes.INVOKESPECIAL;
            default -> throw new IllegalStateException("A lambda in " + from + " runs no method: " + body);
        };
        this.call(from, line, opcode, body.getOwner(), body.getName(), body.getDesc(),
                argumentTypes(null, body.getDesc()));
    }

    private void call(MethodId from, int line, int opcode, String owner, String name, String descriptor,
                      List<@Nullable String> arguments) {
        // Arrays only have clone and what Object has.
        if (owner.startsWith("[")) {
            return;
        }
        Finding finding = this.rules.ofCall(opcode, owner, name, descriptor);
        if (finding != null) {
            this.note(finding, from, line);
            return;
        }
        if (this.classes.find(owner) == null) {
            if (this.classes.isChecked(from.owner())) {
                this.note(new Finding(Kind.UNRESOLVED, "calls " + name + " of the missing class " + owner), from, line);
            }
            return;
        }

        MethodId target = this.classes.resolve(owner, name, descriptor);
        if (target != null) {
            if (this.stops.contains(target)) {
                this.stoppedAt.add(target);
                return;
            }
            this.reach(from, line, target);
        }
        boolean isVirtual = opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE;
        if (isVirtual && !owner.equals("java/lang/Object")) {
            this.dispatch(from, line, owner, name, descriptor, arguments);
        }
    }

    /** To whatever could be behind the type that the call names. */
    private void dispatch(MethodId from, int line, String owner, String name, String descriptor,
                          List<@Nullable String> arguments) {
        for (String type : this.classes.checkedObjectsOf(owner)) {
            MethodId target = this.classes.resolve(type, name, descriptor);
            if (target != null) {
                this.reach(from, line, target);
            }
        }

        for (Lambda lambda : this.classes.lambdas()) {
            if (lambda.method().equals(name) && this.classes.isSubtype(lambda.interfaceName(), owner)
                    && this.canTake(lambda, arguments) && this.followed.add(lambda)) {
                this.callBody(from, line, lambda.body());
            }
        }
    }

    /** Tells a {@code Predicate} of plans from one of blocks: both have the same method in bytecode. */
    private boolean canTake(Lambda lambda, List<@Nullable String> arguments) {
        Type[] parameters = lambda.type().getArgumentTypes();
        if (parameters.length != arguments.size()) {
            return false;
        }
        for (int i = 0; i < parameters.length; i++) {
            String argument = arguments.get(i);
            if (argument != null && parameters[i].getSort() == Type.OBJECT
                    && !this.canBeBoth(argument, parameters[i].getInternalName())) {
                return false;
            }
        }
        return true;
    }

    /** Whether one object can have both types. */
    private boolean canBeBoth(String first, String second) {
        if (this.classes.isSubtype(first, second) || this.classes.isSubtype(second, first)) {
            return true;
        }

        ClassNode one = this.classes.find(first);
        ClassNode other = this.classes.find(second);
        if (one == null || other == null) {
            return true;
        }
        if ((one.access & Opcodes.ACC_FINAL) != 0 || (other.access & Opcodes.ACC_FINAL) != 0) {
            return false;
        }
        return (one.access & Opcodes.ACC_INTERFACE) != 0 || (other.access & Opcodes.ACC_INTERFACE) != 0;
    }

    private void reach(MethodId from, int line, MethodId target) {
        MethodNode method = this.classes.method(target);
        if (this.reached.containsKey(target) || this.stops.contains(target) || method == null) {
            return;
        }

        if (!this.isEntered(target.owner())) {
            // The lock of a failure that is on its way out, as in every try with resources, is nobody else's.
            if ((method.access & Opcodes.ACC_SYNCHRONIZED) != 0 && !target.owner().equals("java/lang/Throwable")) {
                this.note(new Finding(Kind.MONITOR, "calls the synchronized " + target), from, line);
            }
            return;
        }
        if (method.instructions.size() > 0) {
            this.reached.put(target, from);
            this.waiting.add(target);
        }
    }

    private boolean isEntered(String owner) {
        for (String entered : ENTERED_PACKAGES) {
            if (owner.startsWith(entered)) {
                return true;
            }
        }
        return false;
    }

    private void note(@Nullable Finding finding, MethodId site, int line) {
        if (finding == null) {
            return;
        }

        StringBuilder path = new StringBuilder(site.toString());
        for (MethodId caller = this.reached.get(site); caller != null; caller = this.reached.get(caller)) {
            path.insert(0, caller + " > ");
        }
        this.breaches.add(new Breach(finding.kind(), site, line, finding.detail(), path.toString()));
    }
}
