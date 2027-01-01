package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;
import org.jspecify.annotations.Nullable;

/**
 * A furnace at the end of one slot of the clock, and what comes of it as long as nobody else touches it. Nothing but
 * its timers changes until its next event: fuel catches fire, an ingredient is done or the fire goes out. So the
 * timers of every slot before that follow from this state, and nobody has to count them.
 *
 * <p>Each step gives what vanilla's {@code serverTick} gives after as many ticks, in all numbers. Immutable, and knows
 * nothing of a live world. Any thread.
 */
final class FurnaceState {
    /** {@link #eventAt} of a furnace that does nothing more by itself, except for cooling down. */
    static final long NEVER = Long.MAX_VALUE;

    private enum Phase {
        /** The next tick does something. */
        EVENT,
        /** The fire burns and the ingredient cooks. */
        COOKING,
        /** The fire burns for nothing. */
        BURNING,
        /** Without a fire, and without fuel or an ingredient, cooking goes back. */
        COOLING,
        RESTING
    }

    /** What vanilla takes back from the cooking time per tick without a fire. */
    private static final int COOLING_SPEED = 2;

    private final long slot;
    private final FurnaceContents contents;
    private final FurnaceTimers timers;
    private final @Nullable FurnaceRecipe recipe;
    private final @Nullable FurnaceFuel fuel;
    private final int smelted;
    private final Phase phase;
    private final long eventAt;

    /**
     * @param slot    the last slot whose tick is over
     * @param timers  {@linkplain FurnaceTimers#isOrdinary ordinary} ones
     * @param recipe  of what is in the input slot; null if that is empty or can't be cooked
     * @param fuel    what is in the fuel slot; null only if that is empty
     * @param smelted how many ingredients were done since somebody else touched the furnace
     */
    FurnaceState(long slot, FurnaceContents contents, FurnaceTimers timers, @Nullable FurnaceRecipe recipe,
                 @Nullable FurnaceFuel fuel, int smelted) {
        this.slot = slot;
        this.contents = contents;
        this.timers = timers;
        this.recipe = recipe;
        this.fuel = fuel;
        this.smelted = smelted;
        this.phase = this.findPhase();
        this.eventAt = switch (this.phase) {
            case EVENT -> slot + 1;
            case COOKING -> slot + Math.max(1, Math.min(timers.lit(), timers.cookTotal() - timers.cooked()));
            case BURNING -> slot + timers.lit();
            case COOLING, RESTING -> NEVER;
        };
    }

    private Phase findPhase() {
        int lit = this.timers.lit();
        int cooked = this.timers.cooked();
        boolean hasRoom = this.recipe != null && this.contents.hasRoomFor(this.recipe);
        if (lit == 1) {
            return Phase.EVENT;
        }
        if (lit > 1) {
            return hasRoom ? Phase.COOKING : Phase.BURNING;
        }

        if (this.contents.input() == null || this.fuel == null) {
            if (cooked == 0) {
                return Phase.RESTING;
            }
            // Vanilla never leaves more than the total, which takes a tick of its own where it was more.
            return cooked - COOLING_SPEED > this.timers.cookTotal() ? Phase.EVENT : Phase.COOLING;
        }
        // Not even cooling down, as in vanilla.
        if (this.recipe == null) {
            return Phase.RESTING;
        }
        if (!hasRoom) {
            return cooked == 0 ? Phase.RESTING : Phase.EVENT;
        }
        return this.fuel.burnTime() > 0 || !this.hasTriedFuel(this.recipe, this.fuel) ? Phase.EVENT : Phase.RESTING;
    }

    /** Whether the tick in which vanilla finds that the fuel doesn't burn has left its numbers. */
    private boolean hasTriedFuel(FurnaceRecipe recipe, FurnaceFuel fuel) {
        int cookTotal = this.timers.cookTotal();
        return this.timers.cooked() == 0 && this.timers.litTotal() == 0 && this.timers.speed() == fuel.speed()
                && (cookTotal == 0 || cookTotal == recipe.cookTotal(fuel.speed()));
    }

    long slot() {
        return this.slot;
    }

    FurnaceContents contents() {
        return this.contents;
    }

    /** How many ingredients were done since somebody else touched the furnace. */
    int smelted() {
        return this.smelted;
    }

    boolean isLit() {
        return this.timers.lit() > 0;
    }

    /** The slot whose tick does more than count, or {@link #NEVER}. */
    long eventAt() {
        return this.eventAt;
    }

    /** Whether no later slot has other timers or contents. */
    boolean isRestingAt(long slot) {
        return this.phase == Phase.RESTING || this.phase == Phase.COOLING && this.cookedAt(slot) == 0;
    }

    /** Slots since this state, without that of the next event or any after it. */
    private long countedAt(long slot) {
        return Math.max(0, Math.min(slot, this.eventAt - 1) - this.slot);
    }

    /** {@link FurnaceTimers#lit} at the end of a slot, or before the next event if that comes first. */
    int litAt(long slot) {
        return this.phase == Phase.COOKING || this.phase == Phase.BURNING
                ? (int) (this.timers.lit() - this.countedAt(slot)) : this.timers.lit();
    }

    /** {@link FurnaceTimers#cooked}, in the same way. */
    int cookedAt(long slot) {
        long counted = this.countedAt(slot);
        int cooked = this.timers.cooked();
        return switch (this.phase) {
            case COOKING -> (int) (cooked + counted);
            // Vanilla forgets the progress if there is no ingredient or no room, but not if there is no recipe.
            case BURNING -> counted > 0 && (this.contents.input() == null || this.recipe != null) ? 0 : cooked;
            case COOLING -> counted >= cooked ? 0 : (int) Math.max(0, cooked - COOLING_SPEED * counted);
            case EVENT, RESTING -> cooked;
        };
    }

    FurnaceTimers timersAt(long slot) {
        return new FurnaceTimers(this.litAt(slot), this.timers.litTotal(), this.cookedAt(slot),
                this.timers.cookTotal(), this.timers.speed());
    }

    /** After the tick of the next event, of which there has to be one. The branches are those of {@code serverTick}. */
    FurnaceState next() {
        if (this.eventAt == NEVER) {
            throw new IllegalStateException("a furnace without a next event");
        }

        int lit = Math.max(0, this.litAt(this.eventAt - 1) - 1);
        int litTotal = this.timers.litTotal();
        int cooked = this.cookedAt(this.eventAt - 1);
        int cookTotal = this.timers.cookTotal();
        float speed = this.timers.speed();
        HeldStack input = this.contents.input();
        HeldStack fuelStack = this.contents.fuel();
        HeldStack output = this.contents.output();
        FurnaceRecipe recipe = this.recipe;
        FurnaceFuel fuel = this.fuel;
        int smelted = this.smelted;

        if (lit == 0 && (input == null || fuel == null)) {
            cooked = Math.clamp(cooked - COOLING_SPEED, 0, cookTotal);
        } else if (input == null || recipe != null && !this.contents.hasRoomFor(recipe)) {
            cooked = 0;
        } else if (recipe != null) {
            if (lit == 0) {
                lit = fuel.burnTime();
                litTotal = lit;
                speed = fuel.speed();
                if (cookTotal > 0 && cooked < cookTotal) {
                    float part = (float) cooked / cookTotal;
                    cookTotal = recipe.cookTotal(speed);
                    cooked = (int) Math.ceil(part * cookTotal);
                }
                if (lit > 0) {
                    fuelStack = FurnaceContents.withFewer(fuelStack, 1);
                    if (fuelStack == null) {
                        fuel = fuel.leftover();
                        fuelStack = fuel == null ? null : new HeldStack(fuel.item(), 1);
                    }
                }
            }

            cooked = lit > 0 ? cooked + 1 : 0;
            if (lit > 0 && cooked >= cookTotal) {
                cooked = 0;
                cookTotal = recipe.cookTotal(speed);
                HeldStack result = recipe.result();
                output = output == null ? result : output.withCount(output.count() + result.count());
                if (recipe.fillsBucket() && fuel != null && fuel.filled() != null) {
                    fuel = fuel.filled();
                    fuelStack = new HeldStack(fuel.item(), 1);
                }
                input = FurnaceContents.withFewer(input, 1);
                if (input == null) {
                    recipe = null;
                }
                smelted++;
            }
        }
        return new FurnaceState(this.eventAt, new FurnaceContents(input, fuelStack, output),
                new FurnaceTimers(lit, litTotal, cooked, cookTotal, speed), recipe, fuel, smelted);
    }
}
