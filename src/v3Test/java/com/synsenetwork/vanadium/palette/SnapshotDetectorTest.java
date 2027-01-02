package com.synsenetwork.vanadium.palette;

import com.synsenetwork.vanadium.generation.TerrainStatesAccess;
import com.synsenetwork.vanadium.generation.TerrainWrites;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.mixin.world.level.chunk.SnapshotDetectorMixin;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The locking of {@link SnapshotDetectorMixin}, and what it relies on in Minecraft's class. The mixin is not applied
 * here, but runs as a class of its own. What it does in a container is for the live suite. Minecraft isn't started,
 * because a collision must not need it: vanilla's crash report would.
 */
@Timeout(60)
final class SnapshotDetectorTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static final int RACES = 20;

    /** Has no blocks, and nobody builds terrain in it. */
    private static final class Container extends SnapshotDetectorMixin implements TerrainStatesAccess {
        @Override
        public @Nullable TerrainWrites vanadium$terrainWrites() {
            return null;
        }

        @Override
        public void vanadium$setTerrainWrites(@Nullable TerrainWrites writes) {
            throw new UnsupportedOperationException();
        }
    }

    private final Container container = new Container();

    private static ClassNode read(Class<?> type) throws IOException {
        try (InputStream bytes = Objects.requireNonNull(
                type.getResourceAsStream(type.getName().substring(type.getPackageName().length() + 1) + ".class"))) {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG);
            return node;
        }
    }

    /** What another thread fails with when it asks for the container, which doesn't wait for anyone. */
    private IllegalStateException collide() {
        AtomicReferenceArray<IllegalStateException> failures = new AtomicReferenceArray<>(1);
        Threads.runTogether(1, LIMIT, index -> {
            IllegalStateException collision = assertThrows(IllegalStateException.class, this.container::acquire);
            assertTrue(collision.getMessage().contains(Thread.currentThread().getName()), collision.getMessage());
            failures.set(index, collision);
        });
        return failures.get(0);
    }

    /** Another thread tries to unlock what it does not have. */
    private void releaseElsewhere() {
        Threads.runTogether(1, LIMIT, index ->
                assertThrows(IllegalStateException.class, this.container::release));
    }

    private void assertFree() {
        Threads.runTogether(1, LIMIT, index -> {
            this.container.acquire();
            this.container.release();
        });
    }

    /** Anything else that reads the field would find nothing. */
    @Test
    void onlyTheLockingMethodsReadTheDetector() throws IOException {
        Set<String> readers = new TreeSet<>();
        for (Class<?> type : PalettedContainer.class.getNestMembers()) {
            for (MethodNode method : read(type).methods) {
                for (AbstractInsnNode instruction : method.instructions) {
                    if (instruction instanceof FieldInsnNode access && access.getOpcode() == Opcodes.GETFIELD
                            && access.name.equals("threadingDetector")) {
                        readers.add(type.getSimpleName() + "." + method.name);
                    }
                }
            }
        }
        assertEquals(Set.of("PalettedContainer.acquire", "PalettedContainer.release"), readers);
    }

    /** The second thread is done before the owner leaves. In vanilla it would still be waiting for that. */
    @Test
    void aSecondThreadFailsWhileTheOwnerIsInside() {
        this.container.acquire();
        IllegalStateException collision = this.collide();
        assertTrue(collision.getMessage().contains(Objects.toIdentityString(this.container)), collision.getMessage());
        assertTrue(collision.getMessage().contains(Thread.currentThread().getName()), collision.getMessage());

        this.container.release();
        this.assertFree();
    }

    /** The failure has the stack of the second thread, and its cause has the owner's. */
    @Test
    void theFailureShowsBothThreads() {
        this.container.acquire();
        IllegalStateException collision = this.collide();
        this.container.release();

        String second = Arrays.toString(collision.getStackTrace());
        assertTrue(second.contains("SnapshotDetectorMixin.acquire"), second);
        assertFalse(second.contains("theFailureShowsBothThreads"), second);

        Throwable cause = collision.getCause();
        assertTrue(cause.getMessage().contains(Thread.currentThread().getName()), cause.getMessage());
        String owners = Arrays.toString(cause.getStackTrace());
        assertTrue(owners.contains("theFailureShowsBothThreads"), owners);
        assertFalse(owners.contains("SnapshotDetectorMixin.acquire"), owners);
    }

    /** A collision doesn't open the container: each later thread fails too, with a failure of its own. */
    @Test
    void everyOtherThreadFailsUntilTheOwnerLeaves() {
        this.container.acquire();
        IllegalStateException collision = this.collide();
        assertNotSame(collision, this.collide());

        this.container.release();
        this.assertFree();
    }

    @Test
    void theOwnerCannotLockTwice() {
        this.container.acquire();
        assertNull(assertThrows(IllegalStateException.class, this.container::acquire).getCause());

        // It still has the container.
        this.collide();
        this.container.release();
        this.assertFree();
    }

    @Test
    void onlyTheOwnerUnlocks() {
        assertThrows(IllegalStateException.class, this.container::release);

        this.container.acquire();
        this.releaseElsewhere();
        this.container.release();
        assertThrows(IllegalStateException.class, this.container::release);
        this.assertFree();
    }

    /** Neither a collision nor the owner's return gives another thread the right to unlock. */
    @Test
    void onlyTheOwnerUnlocksAfterACollision() {
        for (int turn = 0; turn < 2; turn++) {
            this.container.acquire();
            this.collide();
            this.releaseElsewhere();

            // The refused release has not let anyone in, and the owner leaves as if nobody had asked.
            this.collide();
            this.container.release();
            assertThrows(IllegalStateException.class, this.container::release);
        }
        this.assertFree();
    }

    /** Whoever comes first stays until the other one has asked, so one gets in and the other one fails. */
    @Test
    void oneOfTwoGetsIn() {
        CyclicBarrier together = new CyclicBarrier(2);
        AtomicReferenceArray<RuntimeException> refused = new AtomicReferenceArray<>(2);
        Threads.runTogether(2, LIMIT, index -> {
            for (int race = 0; race < RACES; race++) {
                refused.set(index, null);
                Threads.await(together);
                try {
                    this.container.acquire();
                } catch (IllegalStateException collision) {
                    refused.set(index, collision);
                }
                Threads.await(together);

                RuntimeException others = refused.get(1 - index);
                if (refused.get(index) == null) {
                    assertNotNull(others, "both threads got in");
                    this.container.release();
                } else {
                    assertNull(others, "no thread got in");
                    assertNotNull(refused.get(index).getCause(), "refused as the owner");
                }
                Threads.await(together);
            }
        });
        this.assertFree();
    }
}
