package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The mobs of one level that have turns of their own ({@link OrdinaryMobs}). Their behaviour and motion run on workers,
 * whether or not the server thread gets anywhere. In each of its ticks the vanilla mob is given the newest published
 * pose, and the server thread does what needs the world: damage, effects of blocks, sounds, game events, and pushes
 * between the mob and whatever has no turns. It tells hostile mobs where their prey is, and hits it or shoots at it for
 * them. A creeper goes back to vanilla for its fuse.
 *
 * <p>What the world does to the vanilla mob goes the other way. A push is added to its turns, and a teleport replaces
 * its pose, which makes a turn under way begin again. A mob whose state its turns don't know goes back to vanilla in
 * the same tick, from where clients last saw it.
 *
 * <p>One per level, which closes it once the turns have ended. Server thread, except where it says otherwise.
 */
public final class MobTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /**
     * A mob gets its own turns in this tick of a suitable state. Vanilla's tick before it takes over what changed last,
     * such as equipment that was taken off.
     */
    private static final int SETTLING_TICKS = 2;
    /** The same after a turn came to something that only vanilla can do, and would probably come to it again. */
    private static final int REST_TICKS = 100;

    /** Vanilla's goals don't stroll after so many ticks without a player near. */
    private static final int IDLE_TICKS = 100;

    /** How far a player's eyes move before the turns are told, in blocks. */
    private static final double WATCH_TOLERANCE = 0.25;

    /** Terrain so far around a mob is asked for before its first turn, in blocks. */
    private static final double PREPARED_DISTANCE = 2.0;

    private static final int COMBAT_CHECK_INTERVAL = 20;

    /** Vanilla's distance walked per block, for steps. */
    private static final float STEP_SCALE = 0.6F;
    private static final float STEP_VOLUME = 0.15F;

    private static final float CRAMMING_DAMAGE = 6.0F;

    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final TurnPool pool;
    private final GroundTable ground = GroundTable.ofRegisteredBlocks();
    private final MobProjection projection;
    private final MobMaintenance maintenance;
    private final AnimalChores chores;
    private final HostileMobs hostiles;
    private final MobSimulation simulation;
    private final PublishedMobs published;

    /** By entity id. */
    private final Int2ObjectOpenHashMap<AdoptedMob> adopted = new Int2ObjectOpenHashMap<>();

    /** By entity id, for how many ticks a mob has been suitable; below 0 while it rests. */
    private final Int2IntOpenHashMap settling = new Int2IntOpenHashMap();

    private final Neighbourhoods<Entity> neighbourhoods;
    private final NearbyPlayers<ServerPlayer> players;

    /** The mob with turns whose {@code baseTick} runs, as {@link MobMaintenance} isn't enough for it, or null. */
    private @Nullable Mob ticking;

    /** The level's, from the first tick of a suitable mob on. */
    private WorldBorder border;

    /** The level's limit in this tick, or 0 for none. */
    private int maxCramming;

    /** The game time of the last tick in which a mob asked. */
    private long tickTime = Long.MIN_VALUE;

    private boolean warnedOfFullPool;
    private boolean closed;

    /** Before the level ticks. */
    public MobTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.level = level;
        this.columns = columns;
        this.projection = new MobProjection(level, new CurrentTerrain(server.publications(), columns::view));
        this.maintenance = new MobMaintenance(this.projection);
        this.chores = new AnimalChores(level);
        this.hostiles = new HostileMobs(level);
        this.pool = server.turns();
        MobCells cells = new MobCells(server.publications().slots(), columns.dimension());
        this.simulation = new MobSimulation(server.publications(), this.pool.workerCount(), server.clock(),
                server::requireRunning, columns::view, this.ground, MobProjection.RESPONSES, cells);
        this.published = new PublishedMobs(server.publications(), server.hostPublisher(), columns.dimension(),
                cells);
        this.neighbourhoods = new Neighbourhoods<>(box -> level.getEntities(null, box), this.adopted::containsKey);
        this.players = new NearbyPlayers<>(level::players, ServerPlayer::position);
    }

    /**
     * In place of {@code ServerLevel.tickNonPassenger} for an entity, before its {@code commonTick}. Returns whether
     * the tick is done; if not, vanilla has to do all of it.
     */
    public boolean tick(Entity entity) {
        Mob mob = OrdinaryMobs.ofPortedType(entity);
        if (mob == null || this.closed) {
            // A player, or something that can take one along or send one elsewhere, such as a pearl.
            this.players.recheck();
            return false;
        }

        this.beginTick();
        this.published.retryRetirements();
        AdoptedMob known = this.adopted.get(mob.getId());
        if (known == null) {
            if (mob instanceof Skeleton skeleton) {
                this.hostiles.skeletons().lowerBow(skeleton);
            }
            known = this.adoptIfSettled(mob);
            if (known == null) {
                this.players.recheck();
                return false;
            }
        } else if (!this.keeps(known)) {
            this.players.recheck();
            return false;
        }

        this.follow(known);
        return true;
    }

    /** Finds out anew what all mobs of a tick share. Does nothing for all but the first mob of a tick. */
    private void beginTick() {
        long time = this.level.getGameTime();
        if (time == this.tickTime) {
            return;
        }
        this.tickTime = time;
        this.neighbourhoods.clear();
        this.players.clear();
        this.hostiles.clear();
        this.projection.clear();
        this.border = this.level.getWorldBorder();
        this.maxCramming = this.level.getGameRules().get(GameRules.MAX_ENTITY_CRAMMING);
    }

    /**
     * Ends the turns of an entity that the level no longer ticks by itself: it is unloaded, removed, out of
     * entity-ticking range, a rider or waiting in a portal. The vanilla entity stays where it is, so this may be called
     * from the level's entity callbacks. For a rider it is called in each tick.
     */
    public void remove(Entity entity) {
        if (this.closed) {
            return;
        }
        this.settling.remove(entity.getId());
        AdoptedMob known = this.adopted.get(entity.getId());
        if (known != null && known.mob == entity) {
            // Inside a section callback it is unsafe to call setPos, even to give the last published pose.
            this.adopted.remove(entity.getId());
            known.handle.retire();
            this.endHunt(known);
            this.published.retire(known.turn);
            EntityMotion.of(entity).end();
        } else if (entity instanceof Skeleton skeleton && !this.isGone(skeleton)) {
            // It can have begun to ride where nothing ticks.
            this.hostiles.skeletons().lowerBow(skeleton);
        }
    }

    /**
     * Ends all turns and gives the vanilla mobs the poses that were published last, for the save. Those that somebody
     * else has moved, mounted or removed since their last tick keep what they have. After the pool has closed, or while
     * it runs if the level goes alone. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        for (AdoptedMob known : List.copyOf(this.adopted.values())) {
            // What is published goes with the server, whose publisher may be of no use any more.
            known.handle.retire();
            this.giveLastPose(known);
            EntityMotion.of(known.mob).end();
        }
        this.adopted.clear();
        this.settling.clear();
        this.neighbourhoods.clear();
        this.players.clear();
        this.hostiles.clear();
        this.projection.clear();
    }

    /**
     * For vanilla's melee goal: how many ticks after its current one a mob may hit again, because its turns can have
     * hit somebody just before. 0 if it may now, and for mobs whose turns never hit: a skeleton's shoot.
     */
    public int ticksUntilAttack(Mob mob) {
        return OrdinaryMobs.ofPortedType(mob) == null || mob instanceof Skeleton ? 0
                : HostileMobs.ticksUntilAttack(mob);
    }

    /** How many mobs have turns of their own. Server thread. */
    public int adoptedCount() {
        return this.adopted.size();
    }

    /** Whether this is the {@code baseTick} of a mob with turns, and not vanilla's tick of an entity. */
    public boolean isTicking(Entity entity) {
        return entity == this.ticking;
    }

    /** For tests: whether the server thread can do without vanilla's searches where the mob is now. */
    boolean isProven(AdoptedMob known) {
        return this.projection.isProven(known);
    }

    /** For tests: what stands in for vanilla's {@code baseTick}. */
    MobMaintenance maintenance() {
        return this.maintenance;
    }

    /** For tests: what the turns of a mob look like, or null if vanilla ticks it. */
    @Nullable AdoptedMob adopted(Entity entity) {
        return this.adopted.get(entity.getId());
    }

    /** For tests, from any thread: every turn of this level that begins from now on passes this gate. */
    public void setGate(TurnGate gate) {
        this.simulation.setGate(gate);
    }

    /** Gives a mob its own turns after enough ticks in a suitable state, or returns null. */
    private @Nullable AdoptedMob adoptIfSettled(Mob mob) {
        int settled = this.settling.get(mob.getId()) + 1;
        if (settled <= 0) {
            this.settling.put(mob.getId(), settled);
            return null;
        }
        if (!OrdinaryMobs.isSuitable(this.border, mob) || !OrdinaryMobs.canBegin(this.level, mob, this.ground)) {
            this.settling.remove(mob.getId());
            return null;
        }
        if (settled < SETTLING_TICKS) {
            this.settling.put(mob.getId(), settled);
            this.columns.prepare(mob.getBoundingBox().inflate(PREPARED_DISTANCE));
            return null;
        }

        Onlookers onlookers = Onlookers.of(this.players, mob);
        if (!this.isUndisturbed(mob, onlookers)) {
            this.settling.remove(mob.getId());
            return null;
        }
        if (mob instanceof Monster monster && !this.hostiles.canBegin(monster, this.outsidersAround(mob))) {
            // Looking around for that again in every other tick would cost more than vanilla's goals do.
            this.settling.put(mob.getId(), -REST_TICKS);
            return null;
        }
        return this.adopt(mob, onlookers);
    }

    private @Nullable AdoptedMob adopt(Mob mob, Onlookers onlookers) {
        UUID uuid = mob.getUUID();
        // The slot that is due is the first one's: vanilla doesn't tick the mob in this tick any more.
        long lastTurn = this.simulation.clock().slot() - 1;
        long random = HashCommon.mix(uuid.getMostSignificantBits() ^ uuid.getLeastSignificantBits()) + lastTurn;
        MobBody body = this.chores.equip(mob,
                MobBody.adopted(MobTraits.of(mob), MobPose.of(mob), random, lastTurn));
        if (mob instanceof Skeleton skeleton) {
            body = this.hostiles.skeletons().equip(skeleton, body);
        }
        HostInput input = new HostInput(Vec3.ZERO, isIdle(mob), onlookers.eyes(), mob.getX(), mob.getZ());
        EntityMotion motion = EntityMotion.of(mob);
        MobTurn turn = this.published.create(this.simulation, uuid, body, input, motion, mob.getId());
        if (turn == null) {
            return null;
        }

        int home = (HashCommon.mix(mob.getId()) >>> 1) % this.pool.workerCount();
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            this.published.retire(turn);
            motion.end();
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("There are too many mobs for Vanadium to simulate: Minecraft ticks the others itself");
            }
            return null;
        }

        // Nothing of what vanilla had begun may go on when it gets the mob back.
        mob.getNavigation().stop();
        mob.getMoveControl().setWait();
        mob.setJumping(false);
        mob.setXxa(0.0F);
        mob.setSpeed(0.0F);

        this.settling.remove(mob.getId());
        AdoptedMob known = new AdoptedMob(mob, turn, handle, input);
        this.adopted.put(mob.getId(), known);
        if (mob instanceof Monster) {
            this.hostiles.begin(known);
        }
        handle.signal();
        return known;
    }

    /** Tells the turns what is new, or gives the mob back to vanilla and returns false. */
    private boolean keeps(AdoptedMob known) {
        Mob mob = known.mob;
        MobBody body = known.body();
        if (body == null || body.handedBack()) {
            this.release(known);
            this.settling.put(mob.getId(), -REST_TICKS);
            return false;
        }
        if (this.missedTicks(known) || !OrdinaryMobs.isSuitable(this.border, mob) || this.chores.wereChanged(known)
                || mob instanceof Skeleton skeleton && Skeletons.usesOther(known, skeleton)) {
            this.release(known);
            return false;
        }
        if (mob instanceof Creeper creeper && this.hostiles.creepers().wantsFuse(creeper)) {
            this.release(known);
            return false;
        }

        Vec3 watched = known.input.watched();
        Prey prey = known.input.prey();
        // As often as vanilla's goals look around.
        if ((mob.tickCount + mob.getId()) % Mob.UPDATE_GOAL_SELECTOR_EVERY_N_TICKS == 0) {
            Onlookers onlookers = Onlookers.of(this.players, mob);
            if (!this.isUndisturbed(mob, onlookers)) {
                this.release(known);
                return false;
            }
            Vec3 eyes = onlookers.eyes();
            if (eyes == null || watched == null
                    || eyes.distanceToSqr(watched) > WATCH_TOLERANCE * WATCH_TOLERANCE) {
                watched = eyes;
            }

            if (mob instanceof Monster monster) {
                prey = this.hostiles.look(known, monster);
                if (this.hostiles.needsVanilla(monster, this.outsidersAround(mob), prey != null)) {
                    this.release(known);
                    this.settling.put(mob.getId(), -REST_TICKS);
                    return false;
                }
            }
        }

        known.collectPushes();
        double centerX = known.input.centerX();
        double centerZ = known.input.centerZ();
        if (Math.max(Math.abs(mob.getX() - centerX), Math.abs(mob.getZ() - centerZ)) > HostInput.RANGE / 2.0) {
            centerX = mob.getX();
            centerZ = mob.getZ();
        }
        HostInput input = new HostInput(known.impulse, isIdle(mob), watched, centerX, centerZ, prey);
        if (!input.equals(known.input) && this.published.tell(known.turn, input)) {
            known.input = input;
        }
        return true;
    }

    /** Give vanilla and all viewers the same starting position before vanilla sends relative moves. */
    private void release(AdoptedMob known) {
        // A final position can take the entity out of ticking range, which calls remove again.
        this.adopted.remove(known.mob.getId());
        known.handle.retire();
        this.giveLastPose(known);
        this.endHunt(known);
        this.published.retire(known.turn);
        EntityMotion.of(known.mob).end();
    }

    /** Takes back what the turns have made the vanilla mob do for their hunt. Doesn't move it. */
    private void endHunt(AdoptedMob known) {
        if (this.isGone(known.mob)) {
            return;
        }
        if (known.mob instanceof Monster) {
            // Vanilla's goal sets this again when it goes on with the hunt, and only takes back what it has set.
            known.mob.setAggressive(false);
        }
        if (known.mob instanceof Skeleton skeleton) {
            this.hostiles.skeletons().release(known, skeleton, this.simulation.clock().slot());
        }
    }

    private void giveLastPose(AdoptedMob known) {
        Mob mob = known.mob;
        if (this.isGone(mob) || mob.isPassenger() || mob.isVehicle() || known.wasMoved() || this.missedTicks(known)) {
            return;
        }
        known.collectPushes();
        MobBody body = known.body();
        if (body != null) {
            this.give(known, body);
        }
    }

    /** A tick of the vanilla mob, whose behaviour and motion are already published. */
    private void follow(AdoptedMob known) {
        Mob mob = known.mob;
        known.lastTick = this.level.getGameTime();
        Vec3 from = mob.position();
        mob.commonTick();
        if (mob instanceof Creeper creeper) {
            // Before the pose, whose landing can burn some of the fuse.
            this.hostiles.creepers().coolFuse(creeper);
        }

        if (!known.wasMoved() || this.acceptMove(known)) {
            MobBody body = known.body();
            if (body != null) {
                this.project(known, body);
                // Before everything else that the tick does, which can move, hurt or remove the mob.
                if (mob instanceof Monster monster) {
                    this.hostiles.attack(known, monster, body);
                }
            }
        }
        Vec3 to = mob.position();
        if (this.isGone(mob)) {
            return;
        }

        // After the pose: whatever these do to the mob is found in the next tick.
        if (this.maintenance.isRoutine(known)) {
            this.maintenance.tick(mob);
        } else {
            this.ticking = mob;
            try {
                mob.baseTick();
            } finally {
                this.ticking = null;
            }
        }
        if (this.isGone(mob)) {
            return;
        }
        if (mob.tickCount % COMBAT_CHECK_INTERVAL == 0) {
            mob.getCombatTracker().recheckStatus();
        }
        mob.setNoActionTime(mob.getNoActionTime() + 1);
        if (mob instanceof Monster monster) {
            this.hostiles.updateNoActionTime(monster);
        }
        this.projection.applyEffectsFromBlocks(known, from, to);
        if (!this.isGone(mob)) {
            this.pushNeighbours(mob);
        }
    }

    /** Lets the turns go on from where somebody put the vanilla mob. False if that has to wait for the next tick. */
    private boolean acceptMove(AdoptedMob known) {
        // The velocity has all pushes in it, so the turns have to know of them all.
        if (!known.input.impulse().equals(known.impulse)
                || !this.published.move(known.turn, MobPose.of(known.mob), known.impulse)) {
            return false;
        }
        known.noteGiven();
        return true;
    }

    /** Gives the vanilla mob the published pose, and the world what comes of it. */
    private void project(AdoptedMob known, MobBody body) {
        Mob mob = known.mob;
        Vec3 displacement = body.pose().position().subtract(mob.position());
        this.give(known, body);

        // Of several landings since the last tick, only the last one counts.
        if (body.landings() != known.landings) {
            known.landings = body.landings();
            // Entity.checkFallDamage uses the legacy 0.2-block offset to select the landing effect.
            @SuppressWarnings("deprecation")
            BlockPos below = mob.getOnPosLegacy();
            BlockState state = this.level.getBlockState(below);
            state.getBlock().fallOn(this.level, state, below, mob, body.landedFrom());
            this.level.gameEvent(GameEvent.HIT_GROUND, mob.position(), GameEvent.Context.of(mob, state));
        }

        mob.moveDist += (float) displacement.horizontalDistance() * STEP_SCALE;
        mob.flyDist += (float) displacement.length() * STEP_SCALE;
        if (mob.moveDist > known.nextStep && mob.onGround()) {
            BlockState state = this.level.getBlockState(mob.getOnPos());
            if (!state.isAir()) {
                known.nextStep = (int) mob.moveDist + 1;
                playStep(mob, state);
                this.level.gameEvent(GameEvent.STEP, mob.position(), GameEvent.Context.of(mob, state));
            }
        }
        this.chores.settle(known, body);
    }

    /** Only the pose. What the vanilla mob was pushed meanwhile stays in its velocity. */
    private void give(AdoptedMob known, MobBody body) {
        Mob mob = known.mob;
        MobPose pose = body.pose();
        Vec3 displacement = pose.position().subtract(mob.position());
        mob.setPos(pose.position());
        // With the pushes that no turn has used yet.
        mob.setDeltaMovement(pose.velocity().add(known.impulse.subtract(body.impulse())));
        mob.setYRot(pose.yRot());
        mob.setXRot(pose.xRot());
        mob.setYHeadRot(pose.headYRot());
        mob.setYBodyRot(pose.yRot());
        mob.verticalCollision = pose.onGround();
        mob.verticalCollisionBelow = pose.onGround();
        known.evidence = body.evidence();
        this.projection.setOnGround(known, pose.onGround(), pose.blocked(), displacement);
        mob.fallDistance = pose.fallDistance();
        known.turn.motion().noteLivePose(body.lastTurn());
        known.noteGiven();
    }

    /** @param ground what the mob steps on. Only a creeper has no sound of its own and sounds like that */
    private static void playStep(Mob mob, BlockState ground) {
        if (mob instanceof Creeper) {
            SoundType sound = ground.getSoundType();
            mob.playSound(sound.getStepSound(), sound.getVolume() * STEP_VOLUME, sound.getPitch());
        } else {
            mob.playSound(stepSound(mob), STEP_VOLUME, 1.0F);
        }
    }

    /** Only grown mobs have turns. */
    private static SoundEvent stepSound(Mob mob) {
        if (mob instanceof Pig) {
            return Objects.requireNonNull(mob.get(DataComponents.PIG_SOUND_VARIANT)).value().adultSounds()
                    .stepSound().value();
        }
        if (mob instanceof Sheep) {
            return SoundEvents.SHEEP_STEP;
        }
        if (mob instanceof Zombie) {
            return SoundEvents.ZOMBIE_STEP;
        }
        if (mob instanceof Skeleton) {
            return SoundEvents.SKELETON_STEP;
        }
        if (mob instanceof Chicken) {
            return Objects.requireNonNull(mob.get(DataComponents.CHICKEN_SOUND_VARIANT)).value().adultSounds()
                    .stepSound().value();
        }
        return Objects.requireNonNull(mob.get(DataComponents.COW_SOUND_VARIANT)).value().stepSound().value();
    }

    private boolean isUndisturbed(Mob mob, Onlookers onlookers) {
        return OrdinaryMobs.isUndisturbed(mob, onlookers, this.outsidersAround(mob));
    }

    private List<Entity> outsidersAround(Mob mob) {
        return this.neighbourhoods.around(mob.getBoundingBox()).outsiders();
    }

    /**
     * Vanilla's {@code LivingEntity.pushEntities}, which mods' entities and players take part in. Mobs with turns count
     * for cramming, but push each other in their turns ({@link MobContacts}).
     */
    private void pushNeighbours(Mob mob) {
        AABB box = mob.getBoundingBox();
        Neighbourhoods.Neighbourhood<Entity> neighbourhood = this.neighbourhoods.around(box);
        // Vanilla counts first and then hurts one in four. The chance is the same, and three of four need no search.
        if (this.maxCramming > 0 && neighbourhood.mostTouching(box) > this.maxCramming - 1
                && mob.getRandom().nextInt(4) == 0) {
            this.hurtIfCrammed(mob);
        }

        List<Entity> outsiders = neighbourhood.outsiders();
        for (int i = 0; i < outsiders.size(); i++) {
            Entity outsider = outsiders.get(i);
            // The list is from earlier in this tick.
            if (outsider == mob || !outsider.getBoundingBox().intersects(box) || this.isGone(outsider)
                    || this.adopted.containsKey(outsider.getId())) {
                continue;
            }
            if (EntitySelector.pushableBy(mob).test(outsider)) {
                outsider.push(mob);
            }
        }
    }

    private void hurtIfCrammed(Mob mob) {
        int count = 0;
        for (Entity neighbour : this.level.getPushableEntities(mob, mob.getBoundingBox())) {
            if (!neighbour.isPassenger()) {
                count++;
            }
        }
        if (count > this.maxCramming - 1) {
            mob.hurtServer(this.level, mob.damageSources().cramming(), CRAMMING_DAMAGE);
        }
    }

    /**
     * Whether the level went on without this mob, as it does where a chunk is loaded but ticks no entities. Its turns
     * may have gone on, which nobody should see. A server thread that is late misses nothing: the time stands still.
     */
    private boolean missedTicks(AdoptedMob known) {
        return this.level.getGameTime() - known.lastTick > 1;
    }

    private boolean isGone(Entity entity) {
        return entity.isRemoved() || entity.level() != this.level;
    }

    private static boolean isIdle(Mob mob) {
        return mob.getNoActionTime() >= IDLE_TICKS;
    }
}
