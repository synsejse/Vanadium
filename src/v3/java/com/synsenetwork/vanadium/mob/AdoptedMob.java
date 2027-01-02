package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * A vanilla mob that has turns of its own, and what the server thread has made of them: the vanilla mob follows the
 * published one, and whatever differs from what it was given comes from somebody else. All of it is the server
 * thread's, except {@link #body} and {@link #home}.
 */
final class AdoptedMob {
    final Mob mob;
    final MobTurn turn;
    final TurnHandle handle;

    /** The latest that is published. */
    HostInput input;

    /** All pushes so far, also those that could not be published yet. */
    Vec3 impulse = Vec3.ZERO;

    /** {@link MobBody#landings} that have been settled in the world. */
    int landings;

    /** {@link MobChores#meals} that clients have been told of. */
    int meals;

    /** {@link MobChores#bites} that have been settled in the world, as the {@link #eggs}. */
    int bites;
    int eggs;

    /** What a vanilla chicken's {@code eggTime} was given last, in ticks. 0 for others. */
    int eggTime;

    /** The game time at which a hostile mob last saw its prey, and from which on it may hit again. */
    long preySeen;
    long nextAttack;

    /** The slot of the last turn that got a hit, or whose shot was looked at. Before the first there was none. */
    long attackTurn = Long.MIN_VALUE;

    /** The bow that the vanilla skeleton draws for its turns, or null. Whatever else it uses is somebody else's. */
    @Nullable ItemStack drawnBow;

    /** About the blocks around the pose that the vanilla mob was given last, or null if there is none. */
    @Nullable ProjectionEvidence evidence;

    /** The {@code moveDist} at which it makes its next step. */
    float nextStep;

    /** The game time of the vanilla mob's last tick. */
    long lastTick;

    /** What the vanilla mob was given last. */
    private Vec3 position;
    private Vec3 velocity;
    private float yRot;
    private float xRot;

    AdoptedMob(Mob mob, MobTurn turn, TurnHandle handle, HostInput input) {
        this.mob = mob;
        this.turn = turn;
        this.handle = handle;
        this.input = input;
        this.eggTime = mob instanceof Chicken chicken ? chicken.eggTime : 0;
        this.nextStep = (int) mob.moveDist + 1;
        this.position = mob.position();
        this.velocity = mob.getDeltaMovement();
        this.yRot = mob.getYRot();
        this.xRot = mob.getXRot();
    }

    /** The published state, or null if the mob has gone back to vanilla. Any thread. */
    @Nullable MobBody body() {
        return this.turn.body();
    }

    /** The worker that runs the turns if it has time. Any thread. */
    int home() {
        return this.handle.home();
    }

    /** After the vanilla mob was given another pose. */
    void noteGiven() {
        this.position = this.mob.position();
        this.yRot = this.mob.getYRot();
        this.xRot = this.mob.getXRot();
        this.velocity = this.mob.getDeltaMovement();
    }

    /** Whether somebody put the vanilla mob elsewhere or turned it, such as a command or a piston. */
    boolean wasMoved() {
        return !this.mob.position().equals(this.position) || this.mob.getYRot() != this.yRot
                || this.mob.getXRot() != this.xRot;
    }

    /** Adds what has pushed the vanilla mob since the last call. */
    void collectPushes() {
        Vec3 current = this.mob.getDeltaMovement();
        if (!current.equals(this.velocity)) {
            this.impulse = this.impulse.add(current.subtract(this.velocity));
            this.velocity = current;
        }
    }
}
