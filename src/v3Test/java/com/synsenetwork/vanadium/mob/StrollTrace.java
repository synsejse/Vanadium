package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Gives an idle animal one destination and records the walk that its own turns publish. The gate runs on the
 * worker. Only the server thread touches the live animal.
 */
public final class StrollTrace implements TurnGate {
    /**
     * What one turn has published.
     *
     * @param worker   the thread that ran the turn
     * @param walking  whether the mob is on its way to somewhere
     * @param onDetour whether it follows a way that a search has found
     */
    public record Step(Thread worker, Vec3 position, boolean onGround, boolean walking, boolean onDetour) {
    }

    private final VanadiumServer server;
    private final WorldSimulation simulation;
    private final Animal mob;
    private final UUID id;
    private final ConcurrentLinkedQueue<Step> steps = new ConcurrentLinkedQueue<>();

    /** The mob as it was when the stroll began, or null before. Written by the server thread, read by workers. */
    private volatile @Nullable AdoptedMob strolling;

    public StrollTrace(VanadiumServer server, WorldSimulation simulation, Animal mob) {
        this.server = server;
        this.simulation = simulation;
        this.mob = mob;
        this.id = mob.getUUID();
    }

    /** Whether the mob has turns of its own. */
    public boolean isAdopted() {
        return this.simulation.mobs().adopted(this.mob) != null;
    }

    /** Whether the mob has had the same turns ever since the stroll began, and vanilla hasn't got it back. */
    public boolean isStillAdopted() {
        AdoptedMob known = this.strolling;
        if (known == null || this.simulation.mobs().adopted(this.mob) != known) {
            return false;
        }
        MobBody body = known.body();
        return body != null && !body.handedBack();
    }

    /** The mob stays idle so it cannot start a second stroll. Retry if a turn published meanwhile. */
    public boolean begin(int blocksX, int blocksZ) {
        AdoptedMob known = Objects.requireNonNull(this.simulation.mobs().adopted(this.mob), "the mob has no turns");
        Plan plan = this.server.publications().newPlan();
        Image<MobBody> image = plan.require(known.turn.bodySlot());
        MobBody body = Objects.requireNonNull(image.value(), "the mob has no body");
        check(known.input.idle() && !body.intent().isWalking(), "the mob may have begun a stroll by itself");
        Vec3 start = body.pose().position();
        MobIntent walk = body.intent().walkTo(start.x + blocksX, start.z + blocksZ, MobNavigation.MAX_WALK_TURNS);
        plan.update(image, new MobBody(body.traits(), body.pose(), walk, body.impulse(), body.landings(),
                body.landedFrom(), body.lastTurn(), false));

        this.strolling = known;
        this.simulation.mobs().setGate(this);
        return this.server.hostPublisher().publish(plan) == PublishResult.APPLIED;
    }

    @Override
    public void drafted(UUID mob, Vec3 published, Vec3 planned) {
    }

    /** On the turn's worker, before its viewers hear of the pose and before the mob's next turn. */
    @Override
    public void published(UUID mob) {
        AdoptedMob known = this.strolling;
        if (known == null || !mob.equals(this.id)) {
            return;
        }
        MobBody body = known.body();
        if (body != null) {
            this.steps.add(new Step(Thread.currentThread(), body.pose().position(), body.pose().onGround(),
                    body.intent().isWalking(), body.intent().route() instanceof MobRoute.Path));
        }
    }

    /** What has been published since {@link #begin}, in the order of the turns. Any thread. */
    public List<Step> steps() {
        return List.copyOf(this.steps);
    }
}
