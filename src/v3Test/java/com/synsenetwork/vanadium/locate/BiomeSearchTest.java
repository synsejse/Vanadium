package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Biomes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Searches on two workers, which both may run background turns. The test's thread is the server's. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class BiomeSearchTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int WORKERS = 2;
    private static final HolderGetter<Biome> BIOMES =
            VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
    private static final Holder<Biome> WANTED = BIOMES.getOrThrow(Biomes.DESERT);
    private static final Holder<Biome> OTHER = BIOMES.getOrThrow(Biomes.PLAINS);

    /** Enough places for several turns. */
    private static final int PLACES = 5 * BiomeSearch.SAMPLES_PER_TURN + 100;

    /** What vanilla keeps for each thread. */
    private static final class ThreadHints implements BiomeHintAccess {
        private final ThreadLocal<@Nullable Object> hint = new ThreadLocal<>();

        @Override
        public @Nullable Object vanadium$biomeHint() {
            return this.hint.get();
        }

        @Override
        public void vanadium$setBiomeHint(@Nullable Object hint) {
            this.hint.set(hint);
        }
    }

    /** Has the wanted biome at the last place only. Each answer depends on the hint that the one before has left. */
    private static final class HintedBiomes implements BiomeResolver {
        private final ThreadHints hints;
        private Object lastHint;
        private int asked;

        private HintedBiomes(ThreadHints hints, Object firstHint) {
            this.hints = hints;
            this.lastHint = firstHint;
        }

        @Override
        public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ) {
            if (this.hints.vanadium$biomeHint() != this.lastHint) {
                throw new IllegalStateException("the hint of place " + this.asked + " is another one's");
            }
            this.lastHint = new Object();
            this.hints.vanadium$setBiomeHint(this.lastHint);
            this.asked++;
            return this.asked == PLACES ? WANTED : OTHER;
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 64, WORKERS, (_, thrown) -> this.failure.set(thrown));

    /** Lets a search go that a test holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    private static BiomeScan scan(BiomeResolver biomes) {
        return new BiomeScan(biomes, Set.of(WANTED), BlockPos.ZERO, 0, 255, BiomeScan.RADIUS);
    }

    private BiomeSearch start(BiomeResolver biomes, @Nullable BiomeHintAccess hints, LocateGate gate) {
        return Objects.requireNonNull(BiomeSearch.start(this.pool, scan(biomes), hints, gate), "the pool is full");
    }

    /** What the scan finds on one thread. */
    private static Pair<BlockPos, Holder<Biome>> expected() {
        int[] asked = new int[1];
        BiomeScan scan = scan((_, _, _) -> ++asked[0] == PLACES ? WANTED : OTHER);
        assertTrue(scan.advance(PLACES));
        return Objects.requireNonNull(scan.found());
    }

    @Test
    void heldSearchHoldsUpNoOther() {
        CountDownLatch held = new CountDownLatch(1);
        BiomeSearch first = this.start((_, _, _) -> WANTED, null, _ -> {
            held.countDown();
            Threads.await(this.release);
        });
        Threads.await(held);

        BiomeSearch second = this.start((_, _, _) -> WANTED, null, LocateGate.OPEN);
        Threads.await(second::advance, "a search waited for a held one");
        assertEquals(Pair.of(BlockPos.ZERO.above(), WANTED), second.found());
        assertFalse(first.advance(), "the held search is over");

        this.release.countDown();
        Threads.await(first::advance, "the released search did not go on");
        assertEquals(second.found(), first.found());
    }

    /** Two searches with the same lookup, whose turns mix on both workers. The workers keep hints of their own, too. */
    @Test
    void eachSearchKeepsItsHint() {
        ThreadHints hints = new ThreadHints();
        ThreadLocal<@Nullable Object> workersHints = new ThreadLocal<>();
        AtomicInteger turns = new AtomicInteger();
        LocateGate gate = _ -> {
            turns.incrementAndGet();
            if (workersHints.get() == null) {
                workersHints.set(new Object());
                hints.vanadium$setBiomeHint(workersHints.get());
            }
            assertSame(workersHints.get(), hints.vanadium$biomeHint(), "a search has left its hint to the worker");
        };

        Object callersHint = new Object();
        hints.vanadium$setBiomeHint(callersHint);
        BiomeSearch first = this.start(new HintedBiomes(hints, callersHint), hints, gate);
        BiomeSearch second = this.start(new HintedBiomes(hints, callersHint), hints, gate);
        Threads.await(first::advance, "the first search did not end");
        Threads.await(second::advance, "the second search did not end");

        assertEquals(expected(), first.found());
        assertEquals(expected(), second.found());
        assertTrue(turns.get() >= 12, () -> "only " + turns.get() + " turns for two searches of six");
        assertSame(callersHint, hints.vanadium$biomeHint(), "the caller's hint has changed");
    }

    /** The other ones and the server go on. */
    @Test
    void failureEndsOnlyItsOwnSearch() {
        BiomeSearch failing = this.start((_, _, _) -> {
            throw new IllegalStateException("the lookup that is meant to fail");
        }, null, LocateGate.OPEN);
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> Threads.await(failing::advance, "the search did not end"));
        assertEquals("the lookup that is meant to fail", thrown.getCause().getMessage());

        BiomeSearch next = this.start((_, _, _) -> WANTED, null, LocateGate.OPEN);
        Threads.await(next::advance, "no search ends after a failure");
    }

    @Test
    void closedSearchGivesItsPlaceBack() {
        CountDownLatch held = new CountDownLatch(1);
        BiomeSearch search = this.start((_, _, _) -> OTHER, null, _ -> {
            held.countDown();
            Threads.await(this.release);
        });
        Threads.await(held);
        search.close();
        search.close();
        this.release.countDown();
        Threads.await(() -> this.pool.ownerCount() == 0, "a closed search still has a place in the pool");
        assertFalse(search.advance());
    }

    /** As when a frozen clock goes on, which signals everybody. */
    @Test
    void ignoresSignalsAfterTheEnd() {
        AtomicInteger turns = new AtomicInteger();
        BiomeSearch search = this.start((_, _, _) -> WANTED, null, _ -> turns.incrementAndGet());
        Threads.await(search::advance, "the search did not end");

        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.BACKGROUND, 0, (_, _) -> {
        }));
        search.run(handle, 0);
        assertEquals(1, turns.get());
        assertEquals(Pair.of(BlockPos.ZERO.above(), WANTED), search.found());
    }

    @Test
    void startsNothingInAClosedPool() {
        this.pool.close();
        assertNull(BiomeSearch.start(this.pool, scan((_, _, _) -> WANTED), null, LocateGate.OPEN));
    }
}
