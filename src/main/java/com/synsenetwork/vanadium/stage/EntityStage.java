package com.synsenetwork.vanadium.stage;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.TravellerAccess;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.config.DeveloperProperties;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.navigation.BlockChangesAccess;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WaveHomes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.entity.projectile.LlamaSpit;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.arrow.SpectralArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball;
import net.minecraft.world.entity.projectile.throwableitemprojectile.Snowball;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEgg;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownExperienceBottle;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecartContainer;
import net.minecraft.world.entity.vehicle.minecart.MinecartCommandBlock;
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The ENTITY stage: every level's entities in one wave with no regions. Each task owns its entity
 * ({@link Interactions}) and runs what vanilla's {@code ServerLevel.tick} does for it. Tasks persist across ticks
 * ({@link PersistentTickTasks}): the levels' tick lists report adds and removes ({@code EntityTickListMixin}), and
 * mounting reports possible serial-rule changes ({@code EntityTickRuleMixin}), so an unchanged server dispatches
 * without visiting its entities.
 */
public final class EntityStage implements PersistentTickTasks.TickList<Entity> {
    /** Whether the entity wave has homes ({@link WaveHomes}); false claims it in list order. */
    private static final boolean HOMES = DeveloperProperties.flag("vanadium.entityHomes", true);

    /** Vanilla stops ticking a level's entities and block entities this long after its last chunk ticket went. */
    private static final int EMPTY_LEVEL_TICKS = 300;

    /**
     * Exact-class whitelist of vanilla projectiles whose foreign writes (damage, effects, fire, block hits, arrow
     * pickup, redirection) are covered by {@link Interactions} scopes and whose ticks never teleport immediately.
     * Modded subclasses and player-coupled/explosive/AoE/teleporting projectiles (ender pearls, fishing hooks,
     * fireworks, tridents, shulker bullets, potions, large fireballs, wither skulls, dragon fireballs, wind charges)
     * stay serial on the server thread.
     */
    private static final Set<Class<?>> PARALLEL_PROJECTILES = Set.of(Arrow.class, SpectralArrow.class, Snowball.class,
            ThrownEgg.class, ThrownExperienceBottle.class, LlamaSpit.class, SmallFireball.class);

    private final MinecraftServer server;
    private final TickScheduler scheduler;
    private final Interactions interactions;
    private final PersistentTickTasks<Entity> tasks = new PersistentTickTasks<>(this);

    // Kept as objects: a reference made per entity would allocate.
    private final Consumer<Entity> tickNonPassenger =
            entity -> ((ServerLevel) entity.level()).tickNonPassenger(entity);

    private final Consumer<Entity> attempt = entity -> Attempt.tick(this.tickNonPassenger, entity);
    private final Consumer<Entity> body = this::tickEntity;

    EntityStage(MinecraftServer server, TickScheduler scheduler, Interactions interactions) {
        this.server = server;
        this.scheduler = scheduler;
        this.interactions = interactions;
    }

    public PersistentTickTasks<Entity> tasks() {
        return this.tasks;
    }

    /**
     * Runs this tick's entities: serial-rule entities inline, in order, then the rest as one wave, entity types with
     * the costliest ticks first ({@link PersistentTickTasks}), on as many threads as finish the rest while the longest
     * tick runs ({@link TickScheduler#flatParticipants}). The wave has a home per possible participant
     * ({@link WaveHomes}): each thread ticks the same entities from tick to tick, so their data stays in its core's
     * caches.
     *
     * <p>When the game does not run ({@code /tick freeze}, between {@code /tick step}s), only players and vehicles
     * carrying one tick ({@code TickRateManager.isEntityFrozen}), so a wave would wake workers only to check each
     * entity. The tick lists are then visited on this thread, as vanilla does; the tasks keep collecting membership
     * changes, and the next normal tick dispatches them. With parallel entities off the tasks drop their state as well
     * ({@link PersistentTickTasks#stop}).
     *
     * <p>After {@code nanos} ({@link Long#MAX_VALUE} for no limit) only what {@link #canWait} says no to still ticks.
     */
    void run(long nanos) {
        for (ServerLevel level : this.server.getAllLevels()) {
            ((BlockChangesAccess) level).vanadium$blockChanges().publish();
        }

        VanadiumConfig config = Vanadium.config();
        if (!config.parallelEntities) {
            this.tasks.stop();
        }
        if (!config.parallelEntities || !this.server.tickRateManager().runsNormally()) {
            this.forEachMember(this.body);
            return;
        }

        int homes = HOMES ? this.scheduler.workerCount() + 1 : 0;
        long deadline = nanos == Long.MAX_VALUE ? PersistentTickTasks.NO_DEADLINE : System.nanoTime() + nanos;
        long waited = this.tasks.waited();
        this.tasks.dispatch(config.serialEntityRulesKey(), homes, this.body, deadline);

        TickProfile profile = this.scheduler.profile();
        if (profile != null) {
            this.tasks.recordLastWave(profile, Stage.ENTITY);
            profile.recordCarriedOver(Stage.ENTITY, this.tasks.waited() - waited);
        }
    }

    /** What vanilla's {@code ServerLevel.tick} does for each entity of its tick list. */
    private void tickEntity(Entity entity) {
        ServerLevel level = (ServerLevel) entity.level();
        if (entity.isRemoved() || !this.ticksEntities(level) || level.tickRateManager().isEntityFrozen(entity)) {
            return;
        }

        TravellerAccess traveller = (TravellerAccess) entity;
        if (traveller.vanadium$isTravelling()) {
            return;
        }

        entity.checkDespawn();
        DistanceManager distances = level.getChunkSource().chunkMap.getDistanceManager();
        if (!(entity instanceof ServerPlayer) && !distances.inEntityTickingRange(entity.chunkPosition().pack())) {
            return;
        }

        Entity vehicle = entity.getVehicle();
        if (vehicle != null) {
            if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) {
                return;
            }

            entity.stopRiding();
        }

        try {
            level.guardEntityTick(this.attempt, entity);
        } catch (Throwable failure) {
            throw LevelCrash.of(level, failure);
        }
        if (traveller.vanadium$isTravelling()) {
            traveller.vanadium$waitHere();
        }
    }

    /** Whether {@code level}'s entities and block entities tick. */
    boolean ticksEntities(ServerLevel level) {
        return level.emptyTime < EMPTY_LEVEL_TICKS;
    }

    /**
     * Whether {@code entity} ticks on the server thread before the wave. A vehicle and its passengers execute together,
     * so the strictest member decides their thread.
     */
    public boolean requiresSerial(Entity entity) {
        return this.fixedSerial(entity) || this.changingSerial(entity);
    }

    /** Unsafe/modded projectiles, entities that change many others, and configured serial types. */
    @Override
    public boolean fixedSerial(Entity item) {
        if (item instanceof Projectile && !PARALLEL_PROJECTILES.contains(item.getClass()) || changesManyOthers(item)) {
            return true;
        }

        VanadiumConfig config = Vanadium.config();
        return config.hasSerialEntityRules()
                && config.isSerialEntity(BuiltInRegistries.ENTITY_TYPE.getKey(item.getType()));
    }

    /**
     * Entities whose ticks mostly change other things: blocks and entities in bulk (explosives, bosses, lightning,
     * effect clouds, fangs), containers (hopper and chest minecarts, copper golems), listeners that other ticks write
     * to (wardens) or whatever a command names. In the entity wave each of their writes would queue for a lock, so they
     * run on the server thread before it, as projectiles do.
     */
    private static boolean changesManyOthers(Entity entity) {
        return switch (entity) {
            case PrimedTnt _, MinecartTNT _, EndCrystal _, EnderDragon _, WitherBoss _, LightningBolt _,
                 AreaEffectCloud _, EvokerFangs _, AbstractMinecartContainer _, CopperGolem _, Warden _,
                 MinecartCommandBlock _ -> true;
            default -> false;
        };
    }

    /** Serial passengers, which a hook on mounting reports ({@code EntityTickRuleMixin}). */
    @Override
    public boolean changingSerial(Entity item) {
        for (Entity passenger : item.getPassengers()) {
            if (this.requiresSerial(passenger)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int id(Entity item) {
        return item.getId();
    }

    /** By identity: a respawned player reuses the old player's id. The list's map is never swapped (see the mixin). */
    @Override
    public boolean isMember(Entity item) {
        return ((ServerLevel) item.level()).entityTickList.active.get(item.getId()) == item;
    }

    @Override
    public @Nullable Entity owner(Entity item) {
        return item.getVehicle();
    }

    @Override
    public Object kind(Entity item) {
        return item.getType();
    }

    /** Players never miss a tick, nor does what carries them or flies: a pause in those is seen at once. */
    @Override
    public boolean canWait(Entity item) {
        if (item instanceof ServerPlayer || item instanceof Projectile) {
            return false;
        }

        for (Entity passenger : item.getPassengers()) {
            if (!this.canWait(passenger)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void tick(Entity item, Consumer<Entity> body) {
        this.interactions.tick(item, body);
    }

    @Override
    public void forEachMember(Consumer<Entity> action) {
        for (ServerLevel level : this.server.getAllLevels()) {
            level.entityTickList.forEach(action);
        }
    }

    @Override
    public int participants(int members, double longestNanos) {
        return this.scheduler.flatParticipants(Stage.ENTITY, members, longestNanos);
    }

    @Override
    public void runWave(List<? extends Runnable> groups, int members, int participants, @Nullable WaveHomes homes) {
        this.interactions.runWave(
                () -> this.scheduler.runFlat(Stage.ENTITY, groups, members, participants, homes));
    }
}
