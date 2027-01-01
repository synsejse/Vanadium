package com.synsenetwork.vanadium.mob;

/**
 * What a body does besides moving: a sheep's meals and a chicken's eggs. Its turns decide when, and count what has
 * happened. {@link AnimalChores} gives the world what was counted since it last looked, so nothing happens twice,
 * however many drafts of a turn were thrown away.
 *
 * @param biteSlot  when the sheep bites, {@link #NEVER} if it doesn't eat or has bitten already
 * @param mealEnd   when it stops eating, {@link #NEVER} if it doesn't eat
 * @param meals     how many meals it has begun
 * @param bites     how many bites it has taken
 * @param biteBlock the packed position of the block that its feet were in at the last bite
 * @param eggSlot   when the chicken lays its next egg, {@link #NEVER} for other mobs
 * @param eggs      how many eggs it has laid
 */
record MobChores(long biteSlot, long mealEnd, int meals, int bites, long biteBlock, long eggSlot, int eggs) {
    static final long NEVER = Long.MAX_VALUE;
    static final MobChores NONE = new MobChores(NEVER, NEVER, 0, 0, 0, NEVER, 0);

    /** Vanilla's {@code EatBlockGoal} bites 34 ticks after it begins, as it counts down in steps of two ticks. */
    static final int TURNS_BEFORE_BITE = 34;
    /** As long as the animation that clients show. */
    static final int MEAL_TURNS = 40;

    static MobChores laying(long eggSlot) {
        return new MobChores(NEVER, NEVER, 0, 0, 0, eggSlot, 0);
    }

    boolean isEating() {
        return this.mealEnd != NEVER;
    }

    MobChores beginMeal(long slot) {
        return new MobChores(slot + TURNS_BEFORE_BITE, slot + MEAL_TURNS, this.meals + 1, this.bites, this.biteBlock,
                this.eggSlot, this.eggs);
    }

    MobChores bite(long block) {
        return new MobChores(NEVER, this.mealEnd, this.meals, this.bites + 1, block, this.eggSlot, this.eggs);
    }

    /** The food has gone before the bite. */
    MobChores missBite() {
        return new MobChores(NEVER, this.mealEnd, this.meals, this.bites, this.biteBlock, this.eggSlot, this.eggs);
    }

    MobChores endMeal() {
        return new MobChores(NEVER, NEVER, this.meals, this.bites, this.biteBlock, this.eggSlot, this.eggs);
    }

    MobChores layEgg(long nextEggSlot) {
        return new MobChores(this.biteSlot, this.mealEnd, this.meals, this.bites, this.biteBlock, nextEggSlot,
                this.eggs + 1);
    }
}
