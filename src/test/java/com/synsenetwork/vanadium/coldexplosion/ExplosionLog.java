package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Every {@code ServerLevel.explode} call since startup, recorded by the fixture's {@code ExplosionObserver} mixin on
 * whichever thread runs it. {@code ServerLevel} is transformed at startup, so observing it adds nothing to the first
 * explosion's class loading: the measured span covers constructing {@code ServerExplosion} (its first load and Mixin
 * transform), its {@code explode()} and the explosion packets to nearby players.
 *
 * <p>It is static because the mixin knows no run, and the fixture's JVM has only one.
 */
public final class ExplosionLog {
    private static final ThreadLocal<Pending> PENDING = ThreadLocal.withInitial(Pending::new);
    private static final Queue<Explosion> EXPLOSIONS = new ConcurrentLinkedQueue<>();

    /** How the explosion was reached: inside the flat entity wave on a worker or its caller, or outside it. */
    enum Route { ENTITY_WAVE_WORKER, ENTITY_WAVE_CALLER, OUTSIDE_ENTITY_WAVE }

    /**
     * One call.
     *
     * @param tick       {@code MinecraftServer.tickCount} while it ran: the ID of the tick it belongs to
     * @param startNanos {@code System.nanoTime()} at {@code explode}'s start
     * @param endNanos   and at its end
     */
    record Explosion(@Nullable Entity source, int tick, String thread, Route route, long startNanos, long endNanos) {
        @Override
        public String toString() {
            return (this.source == null ? null : EntityType.getKey(this.source.getType())) + " at tick " + this.tick
                    + " on " + this.thread + " (" + this.route + ")";
        }
    }

    /** The call that a thread is in. */
    private static final class Pending {
        private long startNanos;
        private @Nullable ColdExplosionEvent event;
    }

    private ExplosionLog() {
    }

    /**
     * What this and {@link #end} do for the first time counts for the first explosion. So they use nothing that
     * {@link #prime} has not used, and neither lambdas nor joined strings, which are linked at their first use.
     */
    public static void begin() {
        Pending pending = PENDING.get();
        ColdExplosionEvent event = new ColdExplosionEvent();
        event.begin();
        pending.event = event;
        pending.startNanos = System.nanoTime();
    }

    public static void end(ServerLevel level, @Nullable Entity source) {
        long end = System.nanoTime();
        Pending pending = PENDING.get();
        Route route = Route.OUTSIDE_ENTITY_WAVE;
        if (LiveServer.vanadium().interactions().isActive()) {
            route = CurrentWave.isWorkerThread() ? Route.ENTITY_WAVE_WORKER : Route.ENTITY_WAVE_CALLER;
        }
        int tick = level.getServer().getTickCount();
        EXPLOSIONS.add(new Explosion(source, tick, Thread.currentThread().getName(), route, pending.startNanos, end));

        ColdExplosionEvent event = pending.event;
        if (event == null) {
            return;
        }

        pending.event = null;
        event.end();
        if (event.shouldCommit()) {
            event.tick = tick;
            event.source = source == null ? null : EntityType.getKey(source.getType()).toString();
            event.route = route.name();
            event.commit();
        }
    }

    /**
     * Loads and initialises everything {@link #begin} and {@link #end} use on the server thread at setup, so the
     * observed explosion is not charged for the observer's own first use. Records nothing.
     */
    static void prime() {
        PENDING.get();
        ColdExplosionEvent event = new ColdExplosionEvent();
        event.begin();
        event.end();
        new Explosion(null, 0, "", Route.OUTSIDE_ENTITY_WAVE, 0, 0).route().name();
        LiveServer.vanadium().interactions().isActive();
        CurrentWave.isWorkerThread();
        EntityType.getKey(EntityTypes.CREEPER);
    }

    /** All until now, in the order in which they ended. */
    static List<Explosion> explosions() {
        return List.copyOf(EXPLOSIONS);
    }
}
