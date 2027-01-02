package com.synsenetwork.vanadium.palette;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.mixin.world.level.chunk.PaletteWritesMixin;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sharing of {@link PaletteWritesMixin}, and what it relies on in Minecraft's class. The mixin is not applied here,
 * but runs as a class of its own. What it does in a container is for the live suite.
 */
@Timeout(60)
final class SharedWordsTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static final int WIDTH = 16;
    private static final int ENTRIES = WIDTH * WIDTH * WIDTH;
    private static final int REGISTERED = 300;

    /** Leaves room in a palette of 16, so that a write can add a value without a wider one. */
    private static final int USED = 10;

    /** One of those that are not in the palette to begin with. */
    private static final int NEW = 20;

    private static final int RACES = 50;

    private static final String CONTAINER = "net/minecraft/world/level/chunk/PalettedContainer";
    private static final String DATA = CONTAINER + "$Data";

    /** The methods of a storage that write, and the one that hands out the array. */
    private static final Set<String> WRITING_WORDS = Set.of("set", "getAndSet", "fill", "getRaw");

    /** The methods of a palette that can give it a new value. */
    private static final Set<String> WRITING_VALUES = Set.of("idFor", "read");

    /** The private methods with an index, and the one for packets. */
    private static final Set<String> OWNING = Set.of("set(ILjava/lang/Object;)V",
            "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;",
            "read(Lnet/minecraft/network/FriendlyByteBuf;)V");

    private static final Field CONTAINER_DATA = Reflection.field(PalettedContainer.class, "data");
    private static final Field MIXIN_DATA = Reflection.field(PaletteWritesMixin.class, "data");
    private static final Field SHARED = Reflection.field(PaletteWritesMixin.class, "vanadium$shared");
    private static final Method OWN_DATA = Reflection.method(PaletteWritesMixin.class, "vanadium$ownData",
            PalettedContainer.Data.class);

    private record Value(int number) {
    }

    private static final IdMapper<Value> REGISTRY = new IdMapper<>();

    static {
        for (int i = 0; i < REGISTERED; i++) {
            REGISTRY.add(new Value(i));
        }
    }

    private static final Strategy<Value> STRATEGY = Strategy.createForBlockStates(REGISTRY);

    /** What the mixin adds to a container, with data that vanilla has made. */
    private static final class Container extends PaletteWritesMixin<Value> {
        private Container(PalettedContainer.Data<Value> data) {
            Reflection.set(MIXIN_DATA, this, data);
        }

        /** With each of the first values. */
        static Container filled() {
            PalettedContainer<Value> vanilla = new PalettedContainer<>(REGISTRY.byIdOrThrow(0), STRATEGY);
            for (int i = 0; i < ENTRIES; i++) {
                vanilla.set(i % WIDTH, i / (WIDTH * WIDTH), i / WIDTH % WIDTH, REGISTRY.byIdOrThrow(i % USED));
            }
            return new Container(Reflection.get(CONTAINER_DATA, vanilla));
        }

        PalettedContainer.Data<Value> data() {
            return Reflection.get(MIXIN_DATA, this);
        }

        /** Marks both as the mixin does it in vanilla's constructor, which only the live suite runs. */
        Container copy() {
            Reflection.set(SHARED, this, true);
            Container copy = new Container(this.data());
            Reflection.set(SHARED, copy, true);
            return copy;
        }

        /** The steps of vanilla's method with the mixin in it. */
        void set(int index, int value) {
            PalettedContainer.Data<Value> own = Reflection.call(OWN_DATA, this, this.data());
            int id = own.palette().idFor(REGISTRY.byIdOrThrow(value), PaletteResize.noResizeExpected());
            this.data().storage().set(index, id);
        }

        void fill(int value) {
            for (int i = 0; i < ENTRIES; i++) {
                this.set(i, value);
            }
        }

        int[] values() {
            return SharedWordsTest.values(this.data());
        }
    }

    private static int[] values(PalettedContainer.Data<Value> data) {
        int[] values = new int[ENTRIES];
        for (int i = 0; i < ENTRIES; i++) {
            values[i] = data.palette().valueFor(data.storage().get(i)).number();
        }
        return values;
    }

    private static int[] filled(int value) {
        int[] values = new int[ENTRIES];
        Arrays.fill(values, value);
        return values;
    }

    private static ClassNode read(Class<?> type) throws IOException {
        try (InputStream bytes = Objects.requireNonNull(
                type.getResourceAsStream(type.getName().substring(type.getPackageName().length() + 1) + ".class"))) {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG);
            return node;
        }
    }

    private static boolean isWrite(MethodInsnNode call) {
        return call.owner.endsWith("BitStorage") && WRITING_WORDS.contains(call.name)
                || call.owner.endsWith("Palette") && WRITING_VALUES.contains(call.name)
                || call.owner.equals(DATA) && call.name.equals("copyFrom");
    }

    /**
     * Another write could be one that the mixin misses, and would change the copies as well. Look at it before adding
     * it here.
     */
    @Test
    void everyWriteIsKnown() throws IOException {
        Set<String> writers = new TreeSet<>();
        for (Class<?> type : PalettedContainer.class.getNestMembers()) {
            for (MethodNode method : read(type).methods) {
                for (AbstractInsnNode instruction : method.instructions) {
                    if (instruction instanceof MethodInsnNode call && isWrite(call)) {
                        writers.add(type.getSimpleName() + "." + method.name + " " + call.name);
                    }
                }
            }
        }

        assertEquals(new TreeSet<>(Set.of(
                // With data of their own since the mixin, and the last one with new data.
                "PalettedContainer.getAndSet idFor", "PalettedContainer.getAndSet getAndSet",
                "PalettedContainer.set idFor", "PalettedContainer.set set",
                "PalettedContainer.read read", "PalettedContainer.read getRaw",
                // Only inside one of those. New data, or the container's own.
                "PalettedContainer.onResize copyFrom", "PalettedContainer.onResize idFor",
                "Data.copyFrom fill", "Data.copyFrom set", "Data.copyFrom idFor",
                // New containers, and the new palette of a pack.
                "PalettedContainer.<init> idFor", "PalettedContainer.reencodeContents idFor",
                // These only read the array. The one of a pack is new and its own.
                "PalettedContainer.pack getRaw", "Data.getSerializedSize getRaw", "Data.write getRaw")), writers);
    }

    /** The mixin exchanges there what is written to, which has to be before the palette gets a value. */
    @Test
    void writersReadTheFieldFirst() throws IOException {
        Set<String> found = new TreeSet<>();
        for (MethodNode method : read(PalettedContainer.class).methods) {
            if (!OWNING.contains(method.name + method.desc)) {
                continue;
            }

            boolean isRead = false;
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof FieldInsnNode access && access.getOpcode() == Opcodes.GETFIELD
                        && access.owner.equals(CONTAINER) && access.name.equals("data")) {
                    isRead = true;
                    found.add(method.name + method.desc);
                } else if (instruction instanceof MethodInsnNode call && isWrite(call)) {
                    assertTrue(isRead, method.name + " writes before it reads the field");
                }
            }
        }
        assertEquals(new TreeSet<>(OWNING), found);
    }

    /** Otherwise a shared container could grow without one of the writes that take its own data. */
    @Test
    void onlyPalettesAskForMoreRoom() throws IOException {
        for (Class<?> type : PalettedContainer.class.getNestMembers()) {
            for (MethodNode method : read(type).methods) {
                for (AbstractInsnNode instruction : method.instructions) {
                    assertFalse(instruction instanceof MethodInsnNode call && call.name.equals("onResize"),
                            () -> type.getSimpleName() + "." + method.name + " grows a container itself");
                }
            }
        }
    }

    /** What is shared stays as it was, also for a thread that reads it without a lock and found it before the write. */
    @Test
    void whoeverWritesFirstTakesACopy() {
        Container original = Container.filled();
        int[] before = original.values();
        PalettedContainer.Data<Value> shared = original.data();
        Container copy = original.copy();
        assertSame(shared, copy.data());

        original.fill(NEW);
        assertNotSame(shared, original.data());
        assertSame(shared, copy.data());
        assertArrayEquals(before, copy.values());

        copy.fill(NEW + 1);
        assertArrayEquals(filled(NEW), original.values());
        assertArrayEquals(filled(NEW + 1), copy.values());
        assertArrayEquals(before, values(shared));
        assertEquals(USED, shared.palette().getSize());
    }

    /** Otherwise each block that is set would copy the section. */
    @Test
    void laterWritesCopyNothing() {
        Container original = Container.filled();
        PalettedContainer.Data<Value> alone = original.data();
        original.fill(NEW);
        assertSame(alone, original.data());

        original.copy();
        original.set(0, NEW);
        PalettedContainer.Data<Value> own = original.data();
        assertNotSame(alone, own);
        original.fill(NEW + 1);
        assertSame(own, original.data());
    }

    /** One that took its own data has to share it again with its next copy. */
    @Test
    void copiesOfCopiesAndLaterCopiesAreApart() {
        Container original = Container.filled();
        int[] before = original.values();
        Container first = original.copy();
        Container second = first.copy();

        original.fill(NEW);
        Container third = original.copy();
        original.fill(NEW + 1);
        first.fill(NEW + 2);

        assertArrayEquals(filled(NEW + 1), original.values());
        assertArrayEquals(filled(NEW + 2), first.values());
        assertArrayEquals(before, second.values());
        assertArrayEquals(filled(NEW), third.values());
    }

    /** Only the record is made again for a write. Its palette and its empty storage are vanilla's shared ones. */
    @Test
    void aSingleValueHasNothingToCopy() {
        PalettedContainer<Value> vanilla = new PalettedContainer<>(REGISTRY.byIdOrThrow(0), STRATEGY);
        Container original = new Container(Reflection.get(CONTAINER_DATA, vanilla));
        Container copy = original.copy();
        original.set(0, 0);
        assertSame(original.data().palette(), copy.data().palette());
        assertSame(original.data().storage(), copy.data().storage());
    }

    /** Both take their copies of the same data together, while two more threads copy a third container. */
    @Test
    void ownersWriteTogether() {
        for (int race = 0; race < RACES; race++) {
            Container original = Container.filled();
            int[] before = original.values();
            Container changed = original.copy();
            Container kept = changed.copy();

            Threads.runTogether(4, LIMIT, index -> {
                Container own = switch (index) {
                    case 0 -> original;
                    case 1 -> changed;
                    default -> kept.copy();
                };
                own.fill(NEW + index);
                assertArrayEquals(filled(NEW + index), own.values());
                assertArrayEquals(before, kept.values());
            });
            assertArrayEquals(filled(NEW), original.values());
            assertArrayEquals(filled(NEW + 1), changed.values());
        }
    }
}
