package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What follows from a state without counting its ticks, against a furnace that counts each of them. */
final class FurnaceStateTest {
    private static final int SEEDS = 4_000;
    private static final int TICKS = 400;
    private static final FurnaceTimers COLD = new FurnaceTimers(0, 0, 0, FurnaceFixture.IRON_TIME, 1.0F);

    private final FurnaceFixture fixture = new FurnaceFixture();

    /** Vanilla 26.3's {@code AbstractFurnaceBlockEntity.serverTick}, line by line, without a level. */
    private static final class TickedFurnace {
        private final FurnaceRecipe recipe;
        private final ItemIdentity ingredient;
        private @Nullable FurnaceFuel fuel;
        private int inputs;
        private int fuels;
        private int outputs;
        private int lit;
        private int litTotal;
        private int cooked;
        private int cookTotal;
        private float speed;

        /** @param recipe null if the ingredient can't be cooked */
        private TickedFurnace(@Nullable FurnaceRecipe recipe, ItemIdentity ingredient, FurnaceContents contents,
                              @Nullable FurnaceFuel fuel, FurnaceTimers timers) {
            this.recipe = recipe;
            this.ingredient = ingredient;
            this.fuel = fuel;
            this.inputs = contents.input() == null ? 0 : contents.input().count();
            this.fuels = contents.fuel() == null ? 0 : contents.fuel().count();
            this.outputs = contents.output() == null ? 0 : contents.output().count();
            this.lit = timers.lit();
            this.litTotal = timers.litTotal();
            this.cooked = timers.cooked();
            this.cookTotal = timers.cookTotal();
            this.speed = timers.speed();
        }

        private void tick() {
            boolean isLit = false;
            if (this.lit > 0) {
                this.lit--;
                isLit = this.lit > 0;
            }

            boolean hasIngredient = this.inputs > 0;
            boolean hasFuel = this.fuels > 0;
            if (isLit || hasFuel && hasIngredient) {
                if (hasIngredient) {
                    if (this.recipe != null) {
                        if (this.outputs == 0
                                || this.outputs + this.recipe.result().count() <= this.recipe.maxOutput()) {
                            if (!isLit) {
                                this.lit = this.fuel.burnTime();
                                this.litTotal = this.lit;
                                this.speed = this.fuel.speed();
                                if (this.cookTotal > 0 && this.cooked < this.cookTotal) {
                                    float ratio = (float) this.cooked / this.cookTotal;
                                    this.cookTotal = this.totalCookTime();
                                    this.cooked = (int) Math.ceil(ratio * this.cookTotal);
                                }
                                if (this.lit > 0) {
                                    this.consumeFuel();
                                    isLit = true;
                                }
                            }
                            if (isLit) {
                                this.cooked++;
                                if (this.cooked >= this.cookTotal) {
                                    this.cooked = 0;
                                    this.cookTotal = this.totalCookTime();
                                    this.burn();
                                }
                            } else {
                                this.cooked = 0;
                            }
                        } else {
                            this.cooked = 0;
                        }
                    }
                } else {
                    this.cooked = 0;
                }
            } else if (this.cooked > 0) {
                this.cooked = Math.clamp(this.cooked - 2, 0, this.cookTotal);
            }
        }

        private int totalCookTime() {
            int time = this.recipe.cookingTime();
            return this.speed > 0.0F ? (int) Math.ceil(time / this.speed) : time;
        }

        private void consumeFuel() {
            this.fuels--;
            if (this.fuels == 0) {
                this.fuel = this.fuel.leftover();
                this.fuels = this.fuel == null ? 0 : 1;
            }
        }

        private void burn() {
            this.outputs += this.recipe.result().count();
            if (this.recipe.fillsBucket() && this.fuel != null && this.fuel.filled() != null) {
                this.fuel = this.fuel.filled();
                this.fuels = 1;
            }
            this.inputs--;
        }

        private FurnaceContents contents(@Nullable HeldStack output) {
            return new FurnaceContents(this.inputs == 0 ? null : new HeldStack(this.ingredient, this.inputs),
                    this.fuels == 0 ? null : new HeldStack(this.fuel.item(), this.fuels),
                    this.outputs == 0 ? null : output.withCount(this.outputs));
        }

        private FurnaceTimers timers() {
            return new FurnaceTimers(this.lit, this.litTotal, this.cooked, this.cookTotal, this.speed);
        }
    }

    private static @Nullable HeldStack some(ItemIdentity item, int count) {
        return count == 0 ? null : new HeldStack(item, count);
    }

    @Test
    void everyTickIsVanillas() {
        for (int seed = 0; seed < SEEDS; seed++) {
            Random random = new Random(seed);
            FurnaceFuel[] fuels = {null, this.fixture.coal, this.fixture.lava, this.fixture.bucket,
                    new FurnaceFuel(this.fixture.coal.item(), 1 + random.nextInt(30), random.nextInt(5) / 2.0F, null,
                            null)};
            FurnaceFuel fuel = fuels[random.nextInt(fuels.length)];
            boolean isSponge = random.nextInt(3) == 0;
            FurnaceRecipe cooking = new FurnaceRecipe(isSponge ? this.fixture.sponge : this.fixture.ingot,
                    random.nextInt(20), 8, isSponge);
            FurnaceRecipe recipe = random.nextInt(8) == 0 ? null : cooking;
            ItemIdentity ingredient = (isSponge ? this.fixture.wetSponge : this.fixture.rawIron).item();

            int fuelCount = fuel == null ? 0 : fuel.leftover() != null ? 1 : 1 + random.nextInt(3);
            FurnaceContents contents = new FurnaceContents(some(ingredient, random.nextInt(6)),
                    fuel == null ? null : new HeldStack(fuel.item(), fuelCount),
                    some(cooking.result().item(), random.nextInt(9)));
            FurnaceTimers timers = new FurnaceTimers(random.nextBoolean() ? 0 : random.nextInt(40),
                    random.nextInt(40), random.nextInt(25), random.nextInt(25), random.nextInt(5) / 2.0F);

            TickedFurnace expected = new TickedFurnace(recipe, ingredient, contents, fuel, timers);
            FurnaceState state = new FurnaceState(0, contents, timers, contents.input() == null ? null : recipe, fuel,
                    0);
            for (int tick = 1; tick <= TICKS; tick++) {
                expected.tick();
                boolean resting = state.isRestingAt(tick - 1);
                FurnaceTimers before = state.timersAt(tick - 1);
                if (state.eventAt() <= tick) {
                    state = state.next();
                }

                String where = "seed " + seed + ", tick " + tick;
                assertTrue(state.slot() <= tick, where);
                assertEquals(expected.timers(), state.timersAt(tick), where);
                assertEquals(expected.contents(cooking.result()), state.contents(), where);
                if (resting) {
                    assertEquals(before, state.timersAt(tick), where);
                }
            }
        }
    }

    /** A turn that comes late works out the same as one for each event. */
    @Test
    void fuelLastsAcrossIngredients() {
        FurnaceContents contents = new FurnaceContents(this.fixture.rawIron.withCount(5),
                new HeldStack(this.fixture.coal.item(), 2), null);
        FurnaceState state = new FurnaceState(0, contents, COLD, this.fixture.iron, this.fixture.coal, 0);
        assertEquals(1, state.eventAt());
        while (state.eventAt() != FurnaceState.NEVER) {
            state = state.next();
        }

        // Two pieces of coal burn for 50 ticks, and five ingredients take exactly that.
        assertEquals(5, state.smelted());
        assertEquals(new FurnaceContents(null, null, this.fixture.ingot.withCount(5)), state.contents());
        assertFalse(state.isLit());
        assertTrue(state.isRestingAt(state.slot()));
    }

    /** The bucket that lava leaves is filled by the sponge that it dried. */
    @Test
    void aSpongeFillsTheLeftoverBucket() {
        FurnaceContents contents = new FurnaceContents(this.fixture.wetSponge,
                new HeldStack(this.fixture.lava.item(), 1), null);
        FurnaceState lit = new FurnaceState(0, contents, COLD, this.fixture.drying, this.fixture.lava, 0).next();
        assertTrue(lit.isLit());
        assertEquals(new HeldStack(this.fixture.bucket.item(), 1), lit.contents().fuel());

        FurnaceState dried = lit.next();
        assertEquals(FurnaceFixture.IRON_TIME, dried.slot());
        assertEquals(new FurnaceContents(null, new HeldStack(this.fixture.waterBucket.item(), 1), this.fixture.sponge),
                dried.contents());
    }

    @Test
    void workIsAppliedToWhatSomebodyElseChanged() {
        FurnaceContents from = new FurnaceContents(this.fixture.rawIron.withCount(5),
                new HeldStack(this.fixture.coal.item(), 2), this.fixture.ingot.withCount(3));
        FurnaceContents to = new FurnaceContents(this.fixture.rawIron.withCount(3),
                new HeldStack(this.fixture.coal.item(), 1), this.fixture.ingot.withCount(5));
        FurnaceRecipe recipe = this.fixture.iron;

        // A hopper added ingredients, and a player took the results and all but one piece of coal.
        FurnaceContents changed = new FurnaceContents(this.fixture.rawIron.withCount(9),
                new HeldStack(this.fixture.coal.item(), 1), null);
        assertEquals(new FurnaceContents(this.fixture.rawIron.withCount(7), null, this.fixture.ingot.withCount(2)),
                changed.afterWork(from, to, recipe));

        assertNull(new FurnaceContents(this.fixture.rawIron, from.fuel(), null).afterWork(from, to, recipe));
        assertNull(new FurnaceContents(this.fixture.rawGold.withCount(5), from.fuel(), null)
                .afterWork(from, to, recipe));
        assertNull(new FurnaceContents(from.input(), null, null).afterWork(from, to, recipe));
        assertNull(new FurnaceContents(from.input(), from.fuel(), this.fixture.ingot.withCount(63))
                .afterWork(from, to, recipe));
        assertNull(new FurnaceContents(from.input(), from.fuel(), this.fixture.sponge).afterWork(from, to, recipe));

        // What lava left can only take the place of that very bucket.
        FurnaceContents lava = new FurnaceContents(from.input(), new HeldStack(this.fixture.lava.item(), 1), null);
        FurnaceContents burnt = new FurnaceContents(from.input(), new HeldStack(this.fixture.bucket.item(), 1), null);
        assertEquals(burnt, lava.afterWork(lava, burnt, recipe));
        assertNull(new FurnaceContents(from.input(), null, null).afterWork(lava, burnt, recipe));
    }
}
