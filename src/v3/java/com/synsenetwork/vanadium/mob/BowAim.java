package com.synsenetwork.vanadium.mob;

/**
 * What the turns of a body with a bow remember between two shots, as vanilla's {@code RangedBowAttackGoal} does. A turn
 * only asks for a shot. {@link Skeletons} looks at the live world before there is an arrow, and does so once for each
 * {@link #shotSlot}.
 *
 * @param interval    how many turns pass between a shot and the next draw
 * @param sightTurns  for how many turns it has seen its prey, or below 0, for how many it hasn't
 * @param strafeTurns for how many turns it has strafed in the same direction, {@link #APPROACHING} while it walks
 * @param clockwise   the direction in which it goes around its prey, and {@code backwards} whether also away from it
 * @param drawSlot    the slot in which it began to draw the bow, {@link #NONE} while it doesn't
 * @param nextDraw    the slot from which on it may draw again
 * @param shotSlot    the slot of its last shot at the prey that it hunts, or {@link #NONE}
 */
record BowAim(int interval, int sightTurns, int strafeTurns, boolean clockwise, boolean backwards, long drawSlot,
              long nextDraw, long shotSlot) {
    /** In place of a slot, and before all of them. */
    static final long NONE = Long.MIN_VALUE;
    static final int APPROACHING = -1;

    /** Until the bow is drawn to its full power. */
    static final int DRAW_TURNS = 20;

    /** It keeps the bow drawn for so many turns without seeing the prey. */
    private static final int MEMORY_TURNS = 60;

    /** Of a body that hunts nobody. */
    static BowAim resting(int interval, long nextDraw) {
        return new BowAim(interval, 0, APPROACHING, false, false, NONE, nextDraw, NONE);
    }

    boolean isDrawing() {
        return this.drawSlot != NONE;
    }

    boolean isStrafing() {
        return this.strafeTurns != APPROACHING;
    }

    /** Without prey or with other prey, for which an old shot doesn't count. It still has to wait as long. */
    BowAim rest() {
        return resting(this.interval, this.nextDraw);
    }

    /** After another turn in which it saw the prey or didn't. */
    BowAim look(boolean visible) {
        int turns = visible ? Math.max(0, this.sightTurns) + 1 : Math.min(0, this.sightTurns) - 1;
        return new BowAim(this.interval, turns, this.strafeTurns, this.clockwise, this.backwards, this.drawSlot,
                this.nextDraw, this.shotSlot);
    }

    BowAim strafe(int turns, boolean clockwise, boolean backwards) {
        return new BowAim(this.interval, this.sightTurns, turns, clockwise, backwards, this.drawSlot, this.nextDraw,
                this.shotSlot);
    }

    /** Begins to draw, goes on, shoots or gives up in this turn, after {@link #look}. */
    BowAim draw(long slot) {
        boolean visible = this.sightTurns > 0;
        if (!this.isDrawing()) {
            return slot >= this.nextDraw && this.sightTurns >= -MEMORY_TURNS
                    ? this.withBow(slot, this.nextDraw, this.shotSlot) : this;
        }
        if (visible && slot - this.drawSlot >= DRAW_TURNS) {
            return this.withBow(NONE, slot + this.interval, slot);
        }
        return this.sightTurns < -MEMORY_TURNS ? this.withBow(NONE, this.nextDraw, this.shotSlot) : this;
    }

    private BowAim withBow(long drawSlot, long nextDraw, long shotSlot) {
        return new BowAim(this.interval, this.sightTurns, this.strafeTurns, this.clockwise, this.backwards, drawSlot,
                nextDraw, shotSlot);
    }
}
