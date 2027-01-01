package com.synsenetwork.vanadium.boundary;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.util.List;
import java.util.Set;

/**
 * What a turn must not do, one instruction at a time: wait, take a lock, do IO, or touch what belongs to the server
 * thread. A rule about a class holds for its subclasses, too.
 */
final class BoundaryRules {
    enum Kind {
        /** A synchronized method or block. */
        MONITOR,
        /** Something that waits, locks or does IO. */
        BLOCKING,
        /** An object that the server thread changes. */
        LIVE_WORLD,
        /** A static field that is written after its class was initialized. */
        STATIC_STATE,
        /** A class that neither the jar nor the class path has, so nobody knows what it does. */
        UNRESOLVED
    }

    record Finding(Kind kind, String detail) {
    }

    /** @param methods those that are forbidden; none stands for all of the class */
    private record Forbidden(String owner, Set<String> methods) {
        private static Forbidden all(String owner) {
            return new Forbidden(owner, Set.of());
        }

        private static Forbidden only(String owner, String... methods) {
            return new Forbidden(owner, Set.of(methods));
        }
    }

    private static final List<Forbidden> BLOCKING = List.of(
            Forbidden.only("java/lang/Object", "wait"),
            Forbidden.only("java/lang/Thread", "sleep", "join", "yield", "onSpinWait"),
            Forbidden.only("java/lang/Process", "waitFor"),
            Forbidden.only("java/lang/ProcessBuilder", "start"),
            Forbidden.only("java/util/concurrent/locks/LockSupport", "park", "parkNanos", "parkUntil"),
            Forbidden.all("java/util/concurrent/locks/Lock"),
            Forbidden.all("java/util/concurrent/locks/ReadWriteLock"),
            Forbidden.all("java/util/concurrent/locks/StampedLock"),
            Forbidden.all("java/util/concurrent/locks/Condition"),
            Forbidden.all("java/util/concurrent/locks/AbstractQueuedSynchronizer"),
            Forbidden.only("java/util/concurrent/Future", "get"),
            Forbidden.only("java/util/concurrent/CompletableFuture", "join"),
            Forbidden.only("java/util/concurrent/ForkJoinTask", "join", "invoke"),
            Forbidden.only("java/util/concurrent/ForkJoinPool", "invoke", "managedBlock", "awaitQuiescence"),
            Forbidden.only("java/util/concurrent/ExecutorService", "invokeAll", "invokeAny", "awaitTermination",
                    "close"),
            Forbidden.only("java/util/concurrent/CountDownLatch", "await"),
            Forbidden.only("java/util/concurrent/CyclicBarrier", "await"),
            Forbidden.only("java/util/concurrent/Phaser", "awaitAdvance", "awaitAdvanceInterruptibly",
                    "arriveAndAwaitAdvance"),
            Forbidden.only("java/util/concurrent/Semaphore", "acquire", "acquireUninterruptibly", "tryAcquire"),
            Forbidden.only("java/util/concurrent/Exchanger", "exchange"),
            Forbidden.all("java/util/concurrent/BlockingQueue"),
            // They run the caller's code under the lock of a bin, where other keys wait for it.
            Forbidden.only("java/util/concurrent/ConcurrentHashMap", "compute", "computeIfAbsent", "computeIfPresent",
                    "merge"),
            Forbidden.only("io/netty/util/concurrent/Future", "await", "awaitUninterruptibly", "sync",
                    "syncUninterruptibly"),
            Forbidden.only("com/google/common/collect/Interner", "intern"),
            Forbidden.all("com/google/common/cache/Cache"),
            // Appenders lock and write.
            Forbidden.all("org/apache/logging/log4j/Logger"),
            Forbidden.all("org/slf4j/Logger"));

    private static final List<String> IO_PACKAGES = List.of("java/io/", "java/net/", "java/nio/file/",
            "java/nio/channels/");

    /** The roots of what the server thread changes, or what vanilla's code only expects there. */
    private static final List<String> LIVE_TYPES = List.of(
            "net/minecraft/util/thread/BlockableEventLoop",
            "net/minecraft/server/players/PlayerList",
            "net/minecraft/network/Connection",
            "net/minecraft/network/PacketListener",
            "net/minecraft/network/syncher/SynchedEntityData",
            "net/minecraft/world/level/BlockGetter",
            "net/minecraft/world/level/EntityGetter",
            "net/minecraft/world/level/block/entity/BlockEntity",
            "net/minecraft/world/level/chunk/ChunkSource",
            "net/minecraft/world/level/chunk/LevelChunkSection",
            "net/minecraft/world/level/chunk/PalettedContainerRO",
            "net/minecraft/world/level/chunk/storage/SectionStorage",
            "net/minecraft/world/level/entity/EntityAccess",
            "net/minecraft/world/level/entity/EntitySection",
            "net/minecraft/world/level/entity/LevelEntityGetter",
            "net/minecraft/world/level/gameevent/GameEventDispatcher",
            "net/minecraft/world/level/lighting/LevelLightEngine",
            "net/minecraft/world/level/redstone/NeighborUpdater",
            "net/minecraft/world/level/storage/SavedDataStorage",
            "net/minecraft/world/ticks/TickAccess",
            "net/minecraft/world/entity/ai/Brain",
            "net/minecraft/world/entity/ai/attributes/AttributeMap",
            "net/minecraft/world/entity/ai/navigation/PathNavigation",
            "net/minecraft/world/scores/Scoreboard",
            "net/minecraft/world/Container",
            "net/minecraft/world/item/ItemStack");

    private final CompiledClasses classes;

    /** Fails if a rule names something that doesn't exist, which would otherwise forbid nothing. */
    BoundaryRules(CompiledClasses classes) {
        this.classes = classes;
        for (Forbidden forbidden : BLOCKING) {
            // Also finds the class if all of it is forbidden.
            classes.declared(forbidden.owner(), forbidden.methods().toArray(String[]::new));
        }
        for (String type : LIVE_TYPES) {
            classes.declared(type);
        }
    }

    /** @param opcode of the call, or the one that a method reference stands for */
    @Nullable Finding ofCall(int opcode, String owner, String name, String descriptor) {
        String called = owner.replace('/', '.') + "." + name;
        for (Forbidden forbidden : BLOCKING) {
            if ((forbidden.methods().isEmpty() || forbidden.methods().contains(name))
                    && this.classes.isSubtype(owner, forbidden.owner())) {
                return new Finding(Kind.BLOCKING, "calls " + called);
            }
        }
        for (String io : IO_PACKAGES) {
            // Making an exception of theirs does no IO.
            if (owner.startsWith(io) && !this.classes.isSubtype(owner, "java/lang/Throwable")) {
                return new Finding(Kind.BLOCKING, "does IO with " + called);
            }
        }

        // A static method of a live class can be a pure function. The scan looks into it.
        if (opcode != Opcodes.INVOKESTATIC && this.isLive(owner)) {
            return new Finding(Kind.LIVE_WORLD, "calls " + called);
        }
        String passed = this.liveTypeIn(descriptor);
        return passed == null ? null : new Finding(Kind.LIVE_WORLD, "calls " + called + " with a live " + passed);
    }

    @Nullable Finding ofField(int opcode, String owner, String name, String descriptor) {
        String field = owner.replace('/', '.') + "." + name;
        boolean isStatic = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
        if (this.isLive(Type.getType(descriptor)) || !isStatic && this.isLive(owner)) {
            return new Finding(Kind.LIVE_WORLD, "uses the field " + field);
        }
        return opcode == Opcodes.PUTSTATIC ? new Finding(Kind.STATIC_STATE, "writes the static field " + field) : null;
    }

    @Nullable Finding ofCast(String type) {
        return this.isLive(Type.getObjectType(type))
                ? new Finding(Kind.LIVE_WORLD, "casts to " + type.replace('/', '.'))
                : null;
    }

    /** @param descriptor of a call, or what a lambda captures and is */
    @Nullable Finding ofCapture(String descriptor) {
        String captured = this.liveTypeIn(descriptor);
        return captured == null ? null : new Finding(Kind.LIVE_WORLD, "hands on a live " + captured);
    }

    private @Nullable String liveTypeIn(String descriptor) {
        for (Type argument : Type.getArgumentTypes(descriptor)) {
            if (this.isLive(argument)) {
                return argument.getClassName();
            }
        }
        Type returned = Type.getReturnType(descriptor);
        return this.isLive(returned) ? returned.getClassName() : null;
    }

    private boolean isLive(Type type) {
        Type element = type.getSort() == Type.ARRAY ? type.getElementType() : type;
        return element.getSort() == Type.OBJECT && this.isLive(element.getInternalName());
    }

    private boolean isLive(String name) {
        for (String type : this.classes.supertypes(name)) {
            if (LIVE_TYPES.contains(type)) {
                return true;
            }
        }
        return false;
    }
}
