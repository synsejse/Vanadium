package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.furnace.FurnaceMirrors.Tick;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnPool;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Recipe;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live furnaces against their turns. Most tests hold the pool's turns and take their part themselves, so that they say
 * what happens between which two ticks. The clock's slots count with the game time.
 */
@Timeout(60)
final class FurnaceMirrorsTest {
    private static final int WORKERS = 2;
    /** The publishers after the workers'. */
    private static final int HOST = WORKERS;
    private static final int TEST_WORKER = WORKERS + 1;

    private static final long NOW = 100;

    /** Of the first ingredient, if the fire is lit in the tick at {@link #NOW}. */
    private static final long DONE = NOW + FurnaceFixture.IRON_TIME - 1;

    private static final long PLACE = BlockPos.asLong(-1, 64, -1);
    private static final long OTHER_PLACE = BlockPos.asLong(0, 64, 0);

    private static final int RACED_INGOTS = 30;
    private static final Duration RACE_LIMIT = Duration.ofSeconds(30);

    private static final ResourceKey<Recipe<?>> RECIPE =
            ResourceKey.create(Registries.RECIPE, Identifier.withDefaultNamespace("iron_ingot"));

    /** Vanilla's furnace, as far as the mirrors know it. */
    private static final class TestFurnace implements FurnaceAccess {
        private final ItemStack[] stacks = {ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY};
        private FurnaceTimers timers = new FurnaceTimers(0, 0, 0, FurnaceFixture.IRON_TIME, 1.0F);
        private int recipeUses;
        private boolean touched = true;
        private int refusedVersion;

        TestFurnace(int ingredients, int coal) {
            this.put(FurnaceContents.INPUT, Items.RAW_IRON, ingredients);
            this.put(FurnaceContents.FUEL, Items.COAL, coal);
        }

        /** What a player or a hopper does. */
        void put(int slot, Item item, int count) {
            this.stacks[slot] = count == 0 ? ItemStack.EMPTY : new ItemStack(item, count);
            this.vanadium$touch();
        }

        /** As vanilla's {@code setItem} does for another ingredient. */
        void forgetProgress() {
            this.timers = new FurnaceTimers(this.timers.lit(), this.timers.litTotal(), 0, this.timers.cookTotal(),
                    this.timers.speed());
        }

        int count(Item item) {
            int count = 0;
            for (ItemStack stack : this.stacks) {
                count += stack.is(item) ? stack.getCount() : 0;
            }
            return count;
        }

        @Override
        public boolean vanadium$isCold() {
            return this.timers.lit() == 0 && this.timers.cooked() == 0
                    && (this.stacks[0].isEmpty() || this.stacks[1].isEmpty());
        }

        @Override
        public ItemStack vanadium$stack(int slot) {
            return this.stacks[slot];
        }

        @Override
        public void vanadium$setStack(int slot, ItemStack stack) {
            this.stacks[slot] = stack;
        }

        @Override
        public FurnaceTimers vanadium$timers() {
            return this.timers;
        }

        @Override
        public void vanadium$setTimers(FurnaceTimers timers) {
            this.timers = timers;
        }

        @Override
        public void vanadium$count(int lit, int cooked) {
            this.timers = new FurnaceTimers(lit, this.timers.litTotal(), cooked, this.timers.cookTotal(),
                    this.timers.speed());
        }

        @Override
        public void vanadium$addRecipeUses(ResourceKey<Recipe<?>> recipe, int uses) {
            assertSame(RECIPE, recipe);
            this.recipeUses += uses;
        }

        @Override
        public boolean vanadium$isTouched() {
            return this.touched;
        }

        @Override
        public void vanadium$touch() {
            this.touched = true;
            this.refusedVersion = 0;
        }

        @Override
        public void vanadium$settle() {
            this.touched = false;
        }

        @Override
        public void vanadium$refuse(int version) {
            this.refusedVersion = version;
        }

        @Override
        public int vanadium$refusedVersion() {
            return this.refusedVersion;
        }
    }

    /** Knows iron, coal and lava. Gold can't be cooked, and only vanilla knows what sponges do. */
    private final class TestHost implements FurnaceHost {
        private int version = 1;
        private int lookups;
        private int changes;
        private final List<Boolean> fires = new ArrayList<>();

        @Override
        public int version() {
            return this.version;
        }

        @Override
        public @Nullable FurnaceSupplies find(FurnaceAccess live, FurnaceContents contents) {
            this.lookups++;
            HeldStack input = contents.input();
            if (input != null && input.item() == FurnaceMirrorsTest.this.fixture.wetSponge.item()) {
                return null;
            }

            FurnaceFuel fuel = null;
            if (contents.fuel() != null) {
                ItemIdentity item = contents.fuel().item();
                for (FurnaceFuel known : List.of(FurnaceMirrorsTest.this.fixture.coal,
                        FurnaceMirrorsTest.this.fixture.lava, FurnaceMirrorsTest.this.fixture.bucket)) {
                    fuel = known.item() == item ? known : fuel;
                }
                assertNotNull(fuel);
            }
            boolean isIron = input != null && input.item() == FurnaceMirrorsTest.this.fixture.rawIron.item();
            return new FurnaceSupplies(this.version, input == null ? null : input.item(),
                    isIron ? FurnaceMirrorsTest.this.fixture.iron : null, isIron ? RECIPE : null, fuel);
        }

        @Override
        public void showFire(FurnaceAccess live, boolean lit) {
            this.fires.add(lit);
        }

        @Override
        public void noteChange(FurnaceAccess live) {
            this.changes++;
        }
    }

    private final FurnaceFixture fixture = new FurnaceFixture();
    private final TestHost host = new TestHost();
    private final Publications publications = new Publications(WORKERS + 2, 8, 16);
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final TurnClock clock = new TurnClock(0, 1_000_000);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1,
            (handle, thrown) -> this.failure.compareAndSet(null, thrown));
    private final FurnaceMirrors mirrors = new FurnaceMirrors(0, this.host, this.fixture.identities,
            this.publications, this.publications.publisher(HOST), this.pool, this.clock, _ -> this.running.get());

    @AfterEach
    void endTurns() {
        this.mirrors.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private Tick tick(TestFurnace furnace, long now) {
        return this.mirrors.tick(PLACE, furnace, now, now);
    }

    /** What the furnace's turn would publish at a slot. */
    private Plan plan(long now) {
        MirroredFurnace furnace = this.mirrors.find(PLACE);
        assertNotNull(furnace, "the furnace has no turns");
        Plan plan = this.publications.newPlan();
        assertNotNull(((FurnaceTurn) furnace.handle.turn()).stage(plan, now));
        return plan;
    }

    private PublishResult publish(Plan plan) {
        return this.publications.publisher(TEST_WORKER).publish(plan);
    }

    private void work(long now) {
        assertEquals(PublishResult.APPLIED, this.publish(this.plan(now)));
    }

    /** Lit at {@link #NOW} on its only piece of coal, and installed in the tick after that. */
    private TestFurnace burning(int ingredients) {
        TestFurnace furnace = new TestFurnace(ingredients, 1);
        assertEquals(Tick.DONE, this.tick(furnace, NOW));
        this.work(NOW);
        assertEquals(Tick.DONE, this.tick(furnace, NOW + 1));
        assertEquals(0, furnace.count(Items.COAL));
        return furnace;
    }

    @Test
    void resultsReachTheLiveFurnaceOnce() {
        TestFurnace furnace = new TestFurnace(2, 1);
        this.tick(furnace, NOW);
        this.work(NOW);
        assertEquals(1, furnace.count(Items.COAL), "a turn changed the live furnace");

        this.tick(furnace, NOW + 1);
        assertEquals(List.of(true), this.host.fires);
        assertEquals(new FurnaceTimers(FurnaceFixture.COAL_TIME - 1, FurnaceFixture.COAL_TIME, 2,
                FurnaceFixture.IRON_TIME, 1.0F), furnace.timers);

        // The ticks in between only count, and the last one waits for the turn.
        this.tick(furnace, DONE);
        assertEquals(FurnaceFixture.IRON_TIME - 1, furnace.timers.cooked());
        assertEquals(1, this.host.changes);

        this.work(DONE);
        this.tick(furnace, DONE);
        this.tick(furnace, DONE + 1);
        assertEquals(1, furnace.count(Items.RAW_IRON));
        assertEquals(1, furnace.count(Items.IRON_INGOT));
        assertEquals(1, furnace.recipeUses);
        assertEquals(2, this.host.changes);
        assertEquals(1, this.host.lookups);
        assertEquals(new FurnaceProgress(1, 0), this.mirrors.progress());
    }

    /** The server thread has no tick until everything is done, and then gets it at once. */
    @Test
    void turnsGoOnWithoutTheServerThread() {
        TestFurnace furnace = new TestFurnace(5, 2);
        this.tick(furnace, NOW);
        this.work(NOW);
        this.work(DONE);
        this.work(DONE + 1_000);
        assertEquals(5, furnace.count(Items.RAW_IRON));

        assertEquals(Tick.RESTING, this.tick(furnace, DONE + 1_001));
        assertEquals(0, furnace.count(Items.RAW_IRON) + furnace.count(Items.COAL));
        assertEquals(5, furnace.count(Items.IRON_INGOT));
        assertEquals(5, furnace.recipeUses);
        // It was lit and went out again, which the block never showed.
        assertEquals(List.of(), this.host.fires);
        assertNull(this.mirrors.find(PLACE));
    }

    @Test
    void whatIsAddedMeanwhileStays() {
        TestFurnace furnace = this.burning(2);
        this.work(DONE);
        furnace.put(FurnaceContents.INPUT, Items.RAW_IRON, 7);
        furnace.put(FurnaceContents.FUEL, Items.COAL, 3);
        this.tick(furnace, DONE + 1);
        assertEquals(6, furnace.count(Items.RAW_IRON));
        assertEquals(3, furnace.count(Items.COAL));
        assertEquals(1, furnace.count(Items.IRON_INGOT));
        assertEquals(1, furnace.timers.cooked());

        // A player takes the result while the next one is on its way.
        this.work(DONE + FurnaceFixture.IRON_TIME);
        furnace.put(FurnaceContents.OUTPUT, Items.IRON_INGOT, 0);
        this.tick(furnace, DONE + FurnaceFixture.IRON_TIME + 1);
        assertEquals(5, furnace.count(Items.RAW_IRON));
        assertEquals(1, furnace.count(Items.IRON_INGOT));
        assertEquals(new FurnaceProgress(2, 0), this.mirrors.progress());
    }

    @Test
    void anotherIngredientRefusesTheResult() {
        TestFurnace furnace = this.burning(2);
        this.work(DONE);
        Plan late = this.plan(DONE + FurnaceFixture.IRON_TIME);
        furnace.put(FurnaceContents.INPUT, Items.RAW_GOLD, 2);
        furnace.forgetProgress();

        this.tick(furnace, DONE + 1);
        assertEquals(PublishResult.RETRY, this.publish(late));
        this.work(DONE + 1_000);
        this.tick(furnace, DONE + 1_001);
        assertEquals(2, furnace.count(Items.RAW_GOLD));
        assertEquals(0, furnace.count(Items.IRON_INGOT));
        assertEquals(0, furnace.recipeUses);
        assertEquals(1, this.mirrors.progress().refused());
    }

    @Test
    void takenFuelLightsNoFire() {
        TestFurnace furnace = new TestFurnace(2, 1);
        this.tick(furnace, NOW);
        this.work(NOW);
        furnace.put(FurnaceContents.FUEL, Items.COAL, 0);

        assertEquals(Tick.RESTING, this.tick(furnace, NOW + 1));
        assertEquals(List.of(), this.host.fires);
        assertEquals(0, furnace.timers.lit());
        assertEquals(1, this.mirrors.progress().refused());
    }

    /** The fire burned for a while, and the server thread was late. The ingredient begins when it arrives. */
    @Test
    void anIngredientDoesNotCookBeforeItIsThere() {
        TestFurnace furnace = new TestFurnace(0, 0);
        furnace.timers = new FurnaceTimers(20, FurnaceFixture.COAL_TIME, 0, FurnaceFixture.IRON_TIME, 1.0F);
        this.tick(furnace, NOW);

        furnace.put(FurnaceContents.INPUT, Items.RAW_IRON, 1);
        this.tick(furnace, NOW + 15);
        assertEquals(4, furnace.timers.lit());
        assertEquals(1, furnace.timers.cooked());
    }

    @Test
    void reloadedRecipesRefuseWhatTheOldOnesMade() {
        TestFurnace furnace = this.burning(2);
        this.work(DONE);
        this.host.version++;
        this.tick(furnace, DONE + 1);
        assertEquals(2, furnace.count(Items.RAW_IRON));
        assertEquals(0, furnace.count(Items.IRON_INGOT));
        assertEquals(2, this.host.lookups);
        assertEquals(1, this.mirrors.progress().refused());

        // The fire and the progress are still those that the live furnace showed last.
        this.work(DONE + 1_000);
        this.tick(furnace, DONE + 1_001);
        assertEquals(2, furnace.count(Items.IRON_INGOT));
    }

    @Test
    void lavaLeavesItsBucket() {
        TestFurnace furnace = new TestFurnace(1, 0);
        furnace.put(FurnaceContents.FUEL, Items.LAVA_BUCKET, 1);
        this.tick(furnace, NOW);
        this.work(NOW);
        this.tick(furnace, NOW + 1);
        assertEquals(1, furnace.count(Items.BUCKET));
        assertEquals(0, furnace.count(Items.LAVA_BUCKET));
    }

    /** Unloaded, or in a chunk that no longer ticks. What isn't installed never happened. */
    @Test
    void aFurnaceThatIsNoLongerTickedLosesItsTurns() {
        TestFurnace furnace = this.burning(2);
        this.work(DONE);
        MirroredFurnace released = this.mirrors.find(PLACE);
        Plan late = this.plan(DONE + FurnaceFixture.IRON_TIME);
        this.mirrors.sweep(DONE + 1);
        assertNull(this.mirrors.find(PLACE));
        assertEquals(PublishResult.RETRY, this.publish(late));
        assertEquals(2, furnace.count(Items.RAW_IRON));
        assertEquals(0, furnace.count(Items.IRON_INGOT));

        // Another one at the place has a slot of its own, and the old turn finds nothing any more.
        TestFurnace successor = new TestFurnace(1, 1);
        this.tick(successor, DONE + 2);
        assertNull(((FurnaceTurn) released.handle.turn()).stage(this.publications.newPlan(), DONE + 1_000));
        this.work(DONE + 1_000);
        this.tick(successor, DONE + 1_001);
        assertEquals(1, successor.count(Items.IRON_INGOT));
        assertEquals(0, furnace.count(Items.IRON_INGOT));
    }

    @Test
    void aReplacedFurnaceTakesNothingAlong() {
        this.burning(2);
        this.work(DONE);
        TestFurnace replacement = new TestFurnace(2, 1);
        this.tick(replacement, DONE + 1);
        assertEquals(2, replacement.count(Items.RAW_IRON));
        assertEquals(1, replacement.count(Items.COAL));
        assertEquals(0, replacement.count(Items.IRON_INGOT));
    }

    @Test
    void aFurnaceWithNothingToDoHasNoTurns() {
        assertEquals(Tick.RESTING, this.tick(new TestFurnace(0, 1), NOW));
        assertEquals(Tick.RESTING, this.tick(new TestFurnace(1, 0), NOW));
        assertEquals(0, this.host.lookups);

        TestFurnace full = new TestFurnace(1, 1);
        full.put(FurnaceContents.OUTPUT, Items.IRON_INGOT, FurnaceFixture.MAX_STACK);
        assertEquals(Tick.RESTING, this.tick(full, NOW));
        TestFurnace useless = new TestFurnace(0, 1);
        useless.put(FurnaceContents.INPUT, Items.RAW_GOLD, 1);
        assertEquals(Tick.RESTING, this.tick(useless, NOW));
        assertNull(this.mirrors.find(PLACE));
        assertEquals(0, this.pool.ownerCount());

        // There is room again.
        full.put(FurnaceContents.OUTPUT, Items.IRON_INGOT, FurnaceFixture.MAX_STACK - 1);
        assertEquals(Tick.DONE, this.tick(full, NOW + 1));
    }

    /** Looked up once, and not again before somebody touches it or the recipes change. */
    @Test
    void vanillaKeepsWhatOnlyItKnows() {
        TestFurnace furnace = new TestFurnace(0, 1);
        furnace.put(FurnaceContents.INPUT, Items.WET_SPONGE, 1);
        assertEquals(Tick.VANILLA, this.tick(furnace, NOW));
        assertEquals(Tick.VANILLA, this.tick(furnace, NOW + 1));
        assertEquals(1, this.host.lookups);
        this.host.version++;
        assertEquals(Tick.VANILLA, this.tick(furnace, NOW + 2));
        assertEquals(2, this.host.lookups);
        furnace.put(FurnaceContents.INPUT, Items.RAW_IRON, 1);
        assertEquals(Tick.DONE, this.tick(furnace, NOW + 3));
    }

    /** One furnace's turn is stuck on its worker. The one beside it goes on, and the first catches up afterwards. */
    @Test
    void aHeldFurnaceHoldsUpNoOther() {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        this.mirrors.setGate(position -> {
            if (position == PLACE) {
                held.countDown();
                Threads.await(released);
            }
        });
        this.running.set(true);

        TestFurnace stuck = new TestFurnace(1, 1);
        TestFurnace free = new TestFurnace(2, 1);
        try {
            this.mirrors.tick(PLACE, stuck, this.clock.slot(), 1);
            Threads.await(held);
            Threads.await(() -> {
                this.mirrors.tick(PLACE, stuck, this.clock.slot(), 1);
                this.mirrors.tick(OTHER_PLACE, free, this.clock.slot(), 1);
                return free.count(Items.IRON_INGOT) == 2;
            }, "the other furnace waits for the held one");
            assertEquals(1, stuck.count(Items.COAL));
            assertEquals(1, stuck.count(Items.RAW_IRON));
        } finally {
            released.countDown();
        }

        Threads.await(() -> {
            this.mirrors.tick(PLACE, stuck, this.clock.slot(), 1);
            return stuck.count(Items.IRON_INGOT) == 1;
        }, "the held furnace does not go on");
        assertEquals(0, stuck.count(Items.COAL) + stuck.count(Items.RAW_IRON));
    }

    /** Somebody moves ingredients in and out and takes results, between any two ticks. */
    @Test
    void noItemIsLostOrDoubledUnderInterference() {
        this.running.set(true);
        Random random = new Random(1);
        TestFurnace furnace = new TestFurnace(10, FurnaceFixture.MAX_STACK);
        int total = RACED_INGOTS + 10;
        int heldIron = total - furnace.count(Items.RAW_IRON);
        int heldIngots = 0;

        long deadline = System.nanoTime() + RACE_LIMIT.toNanos();
        while (furnace.recipeUses < RACED_INGOTS) {
            assertTrue(System.nanoTime() < deadline, "the furnace does not go on");
            this.tick(furnace, this.clock.slot());
            int iron = furnace.count(Items.RAW_IRON);
            int ingots = furnace.count(Items.IRON_INGOT);
            assertEquals(total, iron + ingots + heldIron + heldIngots);
            assertEquals(furnace.recipeUses, ingots + heldIngots);

            // Several times in a slot of the clock.
            if (random.nextInt(64) == 0) {
                int left = random.nextInt(iron + heldIron + 1);
                heldIron += iron - left;
                furnace.put(FurnaceContents.INPUT, Items.RAW_IRON, left);
            }
            if (random.nextInt(128) == 0) {
                heldIngots += ingots;
                furnace.put(FurnaceContents.FUEL, Items.COAL, FurnaceFixture.MAX_STACK);
                furnace.put(FurnaceContents.OUTPUT, Items.IRON_INGOT, 0);
            }
            Thread.onSpinWait();
        }
        assertTrue(this.mirrors.progress().smelted() >= RACED_INGOTS);
    }
}
