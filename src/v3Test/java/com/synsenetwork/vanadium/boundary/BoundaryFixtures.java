package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Vector;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Turns that break a rule, each in one way, and some that only look like it. {@link BoundaryScanTest} reads their
 * bytecode. Nobody runs them.
 */
final class BoundaryFixtures {
    private BoundaryFixtures() {
    }

    static final class SleepsInAHelper implements Turn {
        @Override
        public void run(TurnHandle handle, int worker) {
            this.prepare(worker);
        }

        private void prepare(int worker) {
            Pause.pause(worker);
        }
    }

    /** Not among the checked classes: a helper that is merely on the class path is followed, too. */
    static final class Pause {
        private Pause() {
        }

        static void pause(int nanos) {
            LockSupport.parkNanos(nanos);
        }
    }

    static final class LocksAMethod implements Turn {
        private int turns;

        @Override
        public void run(TurnHandle handle, int worker) {
            this.count();
        }

        private synchronized void count() {
            this.turns++;
        }
    }

    static final class LocksABlock implements Turn {
        private final Object monitor = new Object();
        private int turns;

        @Override
        public void run(TurnHandle handle, int worker) {
            synchronized (this.monitor) {
                this.turns++;
            }
        }
    }

    static final class TakesALock implements Turn {
        private final ReentrantLock lock = new ReentrantLock();

        @Override
        public void run(TurnHandle handle, int worker) {
            this.lock.lock();
            this.lock.unlock();
        }
    }

    static final class CallsASynchronizedLibrary implements Turn {
        private final Vector<Integer> workers = new Vector<>();

        @Override
        public void run(TurnHandle handle, int worker) {
            this.workers.add(worker);
        }
    }

    static final class ReadsAFile implements Turn {
        private final Path file = Path.of("world");

        @Override
        public void run(TurnHandle handle, int worker) {
            if (Files.exists(this.file)) {
                handle.signal();
            }
        }
    }

    static final class WaitsInALambda implements Turn {
        private final CompletableFuture<Integer> answer = new CompletableFuture<>();

        @Override
        public void run(TurnHandle handle, int worker) {
            Runnable wait = () -> this.answer.join();
            wait.run();
        }
    }

    /** The host makes the callback, so that nothing in the turn names what waits. */
    static final class CallsBackIntoAWait implements Turn {
        private final Predicate<String> mayRun;

        private CallsBackIntoAWait(Predicate<String> mayRun) {
            this.mayRun = mayRun;
        }

        static CallsBackIntoAWait of(CountDownLatch latch) {
            return new CallsBackIntoAWait(owner -> {
                try {
                    latch.await();
                    return true;
                } catch (InterruptedException _) {
                    return owner.isEmpty();
                }
            });
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            if (this.mayRun.test("owner")) {
                handle.signal();
            }
        }
    }

    /** The predicate that waits is about something else than the one that the turn asks. */
    static final class CallsAnotherPredicate implements Turn {
        private final Predicate<String> mayRun = String::isEmpty;

        /** Host. */
        static Predicate<Integer> waiting(CompletableFuture<Integer> answer) {
            return number -> number.equals(answer.join());
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            if (this.mayRun.test("owner")) {
                handle.signal();
            }
        }
    }

    abstract static class SleepingTurn implements Turn {
        @Override
        public void run(TurnHandle handle, int worker) {
            LockSupport.parkNanos(1);
        }
    }

    static final class InheritsItsTurn extends SleepingTurn {
    }

    /** A turn without a class of its own. */
    static final class MakesATurn {
        private MakesATurn() {
        }

        static Turn create() {
            return (_, _) -> LockSupport.parkNanos(1);
        }
    }

    static final class ReadsTheLevel implements Turn {
        private final ServerLevel level;

        private ReadsTheLevel(ServerLevel level) {
            this.level = level;
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            if (this.level.getBlockState(BlockPos.ZERO).isAir()) {
                handle.signal();
            }
        }
    }

    interface Terrain {
        boolean isAir(int x, int y, int z);
    }

    record LiveTerrain(ServerLevel level) implements Terrain {
        @Override
        public boolean isAir(int x, int y, int z) {
            return this.level.getBlockState(new BlockPos(x, y, z)).isAir();
        }
    }

    static final class ReadsTheLevelThroughAnInterface implements Turn {
        private final Terrain terrain;

        private ReadsTheLevelThroughAnInterface(Terrain terrain) {
            this.terrain = terrain;
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            if (this.terrain.isAir(0, 0, 0)) {
                handle.signal();
            }
        }
    }

    static final class AsksTheLevelByMethodReference implements Turn {
        private final LongSupplier time;

        private AsksTheLevelByMethodReference(LongSupplier time) {
            this.time = time;
        }

        static AsksTheLevelByMethodReference of(ServerLevel level) {
            return new AsksTheLevelByMethodReference(level::getGameTime);
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            if (this.time.getAsLong() == 0) {
                handle.signal();
            }
        }
    }

    static final class MovesAnEntity implements Turn {
        private final Object target;

        private MovesAnEntity(Object target) {
            this.target = target;
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            ((Entity) this.target).setPos(Vec3.ZERO);
        }
    }

    static final class WritesAStaticField implements Turn {
        private static int turns;

        @Override
        public void run(TurnHandle handle, int worker) {
            turns++;
        }
    }

    /** What a turn may do, in a class with methods of the host that no turn calls. */
    static final class KeepsToItself implements Turn {
        private final ServerLevel level;
        private final Predicate<Vec3> isHigh = position -> position.y > 0.0;
        private Vec3 position = Vec3.ZERO;

        private KeepsToItself(ServerLevel level) {
            this.level = level;
        }

        /** Host. */
        void project(CompletableFuture<Entity> mob) {
            synchronized (this.level) {
                mob.join().setPos(this.position);
            }
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            this.position = this.position.add(0.0, 1.0, 0.0);
            if (!this.isHigh.test(this.position)) {
                this.run(handle, worker);
            }
            handle.schedule(System.nanoTime() + 1);
        }
    }
}
