package com.synsenetwork.vanadium.projectile;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.arrow.SpectralArrow;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Lets the flying arrows of one level find the blocks in their way in turns of their own. After each tick of an arrow
 * its turn traces the next one. Then the arrow's own tick runs as in vanilla, with that answer in place of its search
 * through the blocks. So the entities in its way are those that are there at that moment, and damage, fire, piercing,
 * deflection and removal happen once, together, as vanilla has them.
 *
 * <p>An arrow whose turn isn't done stands still for that tick and holds up no other. If the arrow was moved or pushed,
 * or terrain that the turn saw has changed, the answer doesn't count, and vanilla searches itself in the same tick.
 *
 * <p>The vanilla arrow is all the state there is. A save has it as it is, and nothing has to be settled when it
 * unloads. One per level, which closes it. Server thread.
 */
public final class ArrowTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");
    private static final ArrowPaths PATHS = ArrowPaths.ofRegisteredBlocks();

    /**
     * Vanilla ticks faster arrows itself, in blocks per tick. It bounds what a turn does and reads. A crossbow's are
     * below 4 if the shooter stands. Chosen, not measured.
     */
    private static final double MAX_SPEED = 16.0;

    private record FlyingArrow(AbstractArrow arrow, ArrowFlight flight, TurnHandle handle) {
    }

    private final Publications publications;
    private final TurnPool pool;
    private final ColumnDirectory columns;

    /** By entity id. */
    private final Int2ObjectOpenHashMap<FlyingArrow> flying = new Int2ObjectOpenHashMap<>();

    /** Of the arrows that get turns from now on. */
    private FlightGate gate = FlightGate.OPEN;

    private long handedOver;
    private long repeated;
    private long held;
    private boolean warnedOfFullPool;
    private boolean closed;

    /** Before the level ticks, once the registries are frozen. */
    public ArrowTurns(VanadiumServer server, ColumnDirectory columns) {
        this.publications = server.publications();
        this.pool = server.turns();
        this.columns = columns;
    }

    /** For tests: every step of the arrows that get turns from now on passes this gate. */
    public void setGate(FlightGate gate) {
        this.gate = gate;
    }

    public FlightProgress progress() {
        return new FlightProgress(this.handedOver, this.repeated, this.held);
    }

    /**
     * In place of {@code ServerLevel.tickNonPassenger} for an entity, before its {@code commonTick}. Returns whether
     * the tick is done; if not, vanilla has to do all of it.
     */
    public boolean tick(Entity entity) {
        // By exact class: a trident has a tick of its own, and a mod's arrow may do more.
        if (this.closed || entity.getClass() != Arrow.class && entity.getClass() != SpectralArrow.class) {
            return false;
        }
        AbstractArrow arrow = (AbstractArrow) entity;
        if (!isOrdinary(arrow)) {
            this.remove(arrow);
            return false;
        }

        FlyingArrow known = this.flying.get(arrow.getId());
        if (known == null) {
            known = this.adopt(arrow);
            if (known == null) {
                return false;
            }
            tickVanilla(arrow, null);
        } else {
            FlightStep step = Objects.requireNonNull(known.flight.step(), "an arrow with turns has a step");
            boolean isUnmoved = step.beginsWith(arrow.position(), arrow.getDeltaMovement());
            if (isUnmoved && !step.isTraced()) {
                this.held++;
                return true;
            }

            if (isUnmoved && step.hit() != null && known.flight.isCurrent()) {
                tickVanilla(arrow, step);
                if (step.used()) {
                    this.handedOver++;
                } else {
                    this.repeated++;
                }
            } else {
                this.repeated++;
                tickVanilla(arrow, null);
            }
        }

        // Its tick can have removed it or taken it where nothing ticks.
        if (this.flying.get(arrow.getId()) == known) {
            this.goOn(known);
        }
        return true;
    }

    /**
     * Ends the turns of an entity that the level no longer ticks. The vanilla entity has all its state, so this may be
     * called from the level's entity callbacks. Does nothing for others.
     */
    public void remove(Entity entity) {
        FlyingArrow known = this.flying.get(entity.getId());
        if (known != null && known.arrow == entity) {
            this.flying.remove(entity.getId());
            known.handle.retire();
        }
    }

    /** Before the level is saved for the last time. Calling it again does nothing. */
    @Override
    public void close() {
        this.closed = true;
        for (FlyingArrow known : this.flying.values()) {
            known.handle.retire();
        }
        this.flying.clear();
    }

    /** Whether the next tick is one of free flight. In the ground vanilla doesn't search for blocks. */
    private static boolean isOrdinary(AbstractArrow arrow) {
        return !arrow.isRemoved() && !arrow.isPassenger() && !arrow.isVehicle() && !arrow.isNoPhysics()
                && !((ArrowAccess) arrow).vanadium$isInGround()
                && arrow.getDeltaMovement().lengthSqr() <= MAX_SPEED * MAX_SPEED;
    }

    private @Nullable FlyingArrow adopt(AbstractArrow arrow) {
        ArrowFlight flight = new ArrowFlight(arrow.getUUID(), PATHS, this.gate,
                this.publications.newPlan(), this.columns::view);
        int home = (HashCommon.mix(arrow.getId()) >>> 1) % this.pool.workerCount();
        TurnHandle handle = this.pool.admit(TurnPriority.PLAYER, home, flight);
        if (handle == null) {
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("There are too many arrows for Vanadium to simulate: Minecraft ticks the others itself");
            }
            return null;
        }

        FlyingArrow known = new FlyingArrow(arrow, flight, handle);
        this.flying.put(arrow.getId(), known);
        return known;
    }

    /** Asks for the arrow's next step, or ends its turns if it doesn't fly on. */
    private void goOn(FlyingArrow known) {
        AbstractArrow arrow = known.arrow;
        if (!isOrdinary(arrow)) {
            this.remove(arrow);
            return;
        }

        Vec3 movement = arrow.getDeltaMovement();
        FlightStep step = new FlightStep(arrow.position(), movement);
        known.flight.submit(step);
        if (!known.handle.signal()) {
            // Nobody would ever answer.
            this.remove(arrow);
            return;
        }
        // The step after it, whose terrain is copied before the next tick of the entities.
        this.columns.prepare(new AABB(step.to(), step.to().add(movement)));
    }

    /** @param step what the tick uses in place of its own search, or null if it has to search */
    private static void tickVanilla(AbstractArrow arrow, @Nullable FlightStep step) {
        ArrowAccess access = (ArrowAccess) arrow;
        access.vanadium$setStep(step);
        try {
            arrow.commonTick();
            arrow.tick();
        } finally {
            access.vanadium$setStep(null);
        }
    }
}
