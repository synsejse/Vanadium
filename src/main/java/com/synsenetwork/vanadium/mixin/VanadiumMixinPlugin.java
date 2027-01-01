package com.synsenetwork.vanadium.mixin;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Vanadium's Mixin config plugin. After every mixin has been applied to a target (so other mods' merged code is covered
 * too), it stamps ACC_SYNCHRONIZED on every instance method of the {@code SyncAllMixin} targets (non-thread-safe
 * helpers Vanadium touches from worker threads), replaces {@code Level.randValue} in the {@code RandValueMixin} targets
 * by random numbers of each thread's own, and checks that the optional hook into Lithium's merged {@code takeAt} bound
 * if that method exists.
 *
 * <p>Mixins are matched by class name: {@code VanadiumMixinPluginTest} checks the constants below against
 * {@code vanadium.mixins.json}.
 */
public final class VanadiumMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LogManager.getLogger();

    static final String SYNC_ALL = "com.synsenetwork.vanadium.mixin.SyncAllMixin";
    static final String RAND_VALUE = "com.synsenetwork.vanadium.mixin.RandValueMixin";

    private static final Set<String> RAND_VALUE_OWNERS = Set.of("net/minecraft/world/level/Level",
            "net/minecraft/server/level/ServerLevel");

    private static final String THREAD_LOCAL_RANDOM = Type.getInternalName(ThreadLocalRandom.class);

    static final String POI_TAKE_AT = "com.synsenetwork.vanadium.mixin.world.entity.ai.village.poi.PoiTakeAtMixin";
    private static final String TAKE_AT = "lithium$takeAt";
    static final String TAKE_AT_HOOK = "vanadium$claimOrEmpty";

    /**
     * Methods that only read volatile or concurrent state; locking them would serialize hot read paths.
     * {@code PoiSection.getRecords} builds a lazy stream over the concurrent per-type sets, consumed after the
     * monitor would be released anyway; it runs under the POI distance graph's monitor, which takes no other lock.
     */
    static final Set<String> UNSYNCHRONIZED = Set.of(
            "net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint#hasWork",
            "net.minecraft.world.entity.ai.village.poi.PoiSection#getRecords");

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        switch (mixinClassName) {
            case SYNC_ALL -> synchronizeAll(targetClassName, targetClass);
            case RAND_VALUE -> drawRandValues(targetClassName, targetClass);
            case POI_TAKE_AT -> checkTakeAtHook(targetClassName, targetClass);
            default -> {
            }
        }
    }

    private static void synchronizeAll(String targetClassName, ClassNode targetClass) {
        int excludedMethodFlags = Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT
                | Opcodes.ACC_BRIDGE;
        int count = 0;
        for (MethodNode method : targetClass.methods) {
            if ((method.access & excludedMethodFlags) == 0 && !method.name.equals("<init>")
                    && !method.name.startsWith("vanadium$")
                    && !UNSYNCHRONIZED.contains(targetClassName + "#" + method.name)) {
                method.access |= Opcodes.ACC_SYNCHRONIZED;
                count++;
            }
        }
        LOGGER.info("Made {} methods synchronized in {}.", count, targetClassName);
    }

    /**
     * The hook into {@code takeAt} is {@code require = 0} only because the method is missing while Lithium's
     * {@code ai.poi} is off. With the method present, an unbound hook would silently lose the guarantee. It is a plain
     * {@code @Inject}, applied before this runs (MixinExtras' late injectors are not, so they cannot be checked here).
     */
    private static void checkTakeAtHook(String targetClassName, ClassNode targetClass) {
        MethodNode target = null;
        for (MethodNode method : targetClass.methods) {
            if (method.name.equals(TAKE_AT)) {
                target = method;
            }
        }
        if (target == null) {
            LOGGER.info("No {} in {} (Lithium's ai.poi is off); its hook is not applied.", TAKE_AT, targetClassName);
            return;
        }

        boolean called = false;
        for (AbstractInsnNode insn = target.instructions.getFirst(); insn != null && !called; insn = insn.getNext()) {
            called = insn instanceof MethodInsnNode call && call.owner.equals(targetClass.name)
                    && (call.name.equals(TAKE_AT_HOOK) || call.name.endsWith("$" + TAKE_AT_HOOK));
        }
        if (!called) {
            throw new IllegalStateException(TAKE_AT + " in " + targetClassName + " does not call " + TAKE_AT_HOOK
                    + ": a claim without a ticket would return the position (Lithium changed the method?)");
        }

        LOGGER.info("Bound {} in {}#{}.", TAKE_AT_HOOK, targetClassName, TAKE_AT);
    }

    /** Outside constructors, reading the field draws a number of the calling thread's, and writing it does nothing. */
    private static void drawRandValues(String targetClassName, ClassNode targetClass) {
        int rewritten = 0;
        for (MethodNode method : targetClass.methods) {
            if (method.name.equals("<init>")) {
                continue;
            }

            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
                AbstractInsnNode next = insn.getNext();
                if (insn instanceof FieldInsnNode field && field.name.equals("randValue") && field.desc.equals("I")
                        && RAND_VALUE_OWNERS.contains(field.owner)) {
                    // The level is on the stack, and for a write the new value on top of it.
                    boolean read = field.getOpcode() == Opcodes.GETFIELD;
                    if (read) {
                        method.instructions.insert(field, new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                                THREAD_LOCAL_RANDOM, "nextInt", "()I", false));
                        method.instructions.insert(field, new MethodInsnNode(Opcodes.INVOKESTATIC,
                                THREAD_LOCAL_RANDOM, "current", "()L" + THREAD_LOCAL_RANDOM + ";", false));
                    }
                    method.instructions.set(field, new InsnNode(read ? Opcodes.POP : Opcodes.POP2));
                    rewritten++;
                }
                insn = next;
            }
        }
        LOGGER.info("Rewrote {} randValue accesses in {}.", rewritten, targetClassName);
    }
}
