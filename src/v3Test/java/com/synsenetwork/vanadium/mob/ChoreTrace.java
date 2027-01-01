package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Shows the meals and eggs that the turns of a level's animals have published, begins a meal without waiting for
 * chance, and holds the turn that bites. The gate runs on the workers. Everything else is the server thread's, except
 * {@link #release}.
 */
public final class ChoreTrace implements TurnGate {
    /** After it the held turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;

    private final VanadiumServer server;
    private final WorldSimulation simulation;

    /** By mob, how many turns it has completed. */
    private final Map<UUID, Integer> turns = new ConcurrentHashMap<>();

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    /** Whose bite is held, or null. Written by the server thread, read by workers. */
    private volatile @Nullable UUID biter;

    public ChoreTrace(VanadiumServer server, WorldSimulation simulation) {
        this.server = server;
        this.simulation = simulation;
    }

    public void install() {
        this.simulation.mobs().setGate(this);
    }

    @Override
    public void drafted(UUID mob, Vec3 published, Vec3 planned) {
    }

    @Override
    public void bite(UUID mob) {
        if (!mob.equals(this.biter) || this.released.getCount() == 0) {
            return;
        }

        this.held.countDown();
        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held bite was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held bite was interrupted", e);
        }
    }

    @Override
    public void published(UUID mob) {
        this.turns.merge(mob, 1, Integer::sum);
    }

    public int turns(Animal mob) {
        return this.turns.getOrDefault(mob.getUUID(), 0);
    }

    /** Whether the mob has turns of its own. */
    public boolean isAdopted(Animal mob) {
        return this.simulation.mobs().adopted(mob) != null;
    }

    /** How many bites the mob's turns have taken since it was adopted last. */
    public int bites(Animal mob) {
        return this.chores(mob).bites();
    }

    /** How many eggs the mob's turns have laid since it was adopted last. */
    public int eggs(Animal mob) {
        return this.chores(mob).eggs();
    }

    public boolean isEating(Animal mob) {
        return this.chores(mob).isEating();
    }

    private MobChores chores(Animal mob) {
        return body(this.known(mob)).intent().chores();
    }

    /** Retry if a turn published meanwhile, or an earlier meal isn't over and settled. */
    public boolean beginMeal(Sheep sheep) {
        AdoptedMob known = this.known(sheep);
        Plan plan = this.server.publications().newPlan();
        Image<MobBody> image = plan.require(known.turn.bodySlot());
        MobBody body = Objects.requireNonNull(image.value(), "the sheep has no body");
        MobChores chores = body.intent().chores();
        if (chores.isEating() || chores.bites() != known.bites) {
            return false;
        }
        plan.update(image, body.withChores(chores.beginMeal(this.server.clock().slot())));
        return this.server.hostPublisher().publish(plan) == PublishResult.APPLIED;
    }

    /** Holds the turn that takes the bite of the meal under way, once it has worked it out. Once per trace. */
    public void holdBite(Sheep sheep) {
        this.biter = sheep.getUUID();
    }

    public boolean isBiteHeld() {
        return this.held.getCount() == 0;
    }

    /** Lets the held turn go on. One that has not come yet will not be held. Any thread. */
    public void release() {
        this.released.countDown();
    }

    private AdoptedMob known(Animal mob) {
        return Objects.requireNonNull(this.simulation.mobs().adopted(mob), () -> mob + " has no turns");
    }

    private static MobBody body(AdoptedMob known) {
        return Objects.requireNonNull(known.body(), () -> known.mob + " has no body");
    }
}
