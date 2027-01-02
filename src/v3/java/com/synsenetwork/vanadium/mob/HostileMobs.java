package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.turtle.Turtle;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.scores.Team;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * What the server thread does for hostile mobs with turns: it finds their prey, which is always a player, and hits it
 * when their turns have got there. It also finds out what only vanilla's goals can do, for which the mob goes back to
 * vanilla: burn in daylight, pick something up, hunt anybody but players, and look for villages and turtle eggs. What
 * differs for creepers, which hit nobody, is in {@link Creepers}, and what does for skeletons and their bows in
 * {@link Skeletons}.
 *
 * <p>The target of the vanilla mob is the prey, so vanilla goes on with the same hunt when it gets the mob back.
 *
 * <p>One per level. Server thread.
 */
final class HostileMobs {
    /** From one hit to the next, as in vanilla's {@code MeleeAttackGoal}. */
    private static final int ATTACK_INTERVAL_TICKS = 20;

    /** So long a mob remembers prey that it doesn't see, as in vanilla's {@code TargetGoal}. */
    private static final int MEMORY_TICKS = 60;

    /** One in so many calls looks for somebody, as in vanilla's {@code NearestAttackableTargetGoal}. */
    private static final int SEARCH_INTERVAL = 5;

    /** How far prey moves before the turns are told, in blocks. */
    private static final double SIGHT_TOLERANCE = 0.25;

    /** Above this light vanilla's monsters burn by day, and despawn earlier. */
    private static final float BRIGHT = 0.5F;
    private static final int BRIGHT_NO_ACTION_TICKS = 2;

    /** Vanilla's distances for villages, in sections, and for turtle eggs, in blocks around the mob. */
    private static final int VILLAGE_DISTANCE = 6;
    private static final int EGG_DISTANCE = 24;
    private static final int EGG_DEPTH = 4;
    private static final int EGG_HEIGHT = 2;
    private static final Predicate<BlockState> TURTLE_EGG = state -> state.is(Blocks.TURTLE_EGG);

    /** In blocks, sideways. */
    private static final double PICKUP_REACH = 1.0;

    private final ServerLevel level;

    /** Both with the range of the mob that asked last. */
    private final TargetingConditions enemies = TargetingConditions.forCombat();
    private final TargetingConditions youngTurtles =
            TargetingConditions.forCombat().selector(Turtle.BABY_ON_LAND_SELECTOR);

    private final Creepers creepers;
    private final Skeletons skeletons;

    HostileMobs(ServerLevel level) {
        this.level = level;
        this.creepers = new Creepers(level);
        this.skeletons = new Skeletons(level);
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.creepers.clear();
        this.skeletons.clear();
    }

    /** For what only creepers need. */
    Creepers creepers() {
        return this.creepers;
    }

    /** The same for skeletons. */
    Skeletons skeletons() {
        return this.skeletons;
    }

    /** Whether the mob is in a state that its turns know. Asked in every tick. */
    static boolean isSuitable(Monster mob) {
        LivingEntity target = mob.getTarget();
        if (mob.hasHome() || target != null && !(target instanceof Player)) {
            return false;
        }
        return switch (mob) {
            case Zombie zombie -> !zombie.isBaby() && !zombie.isUnderWaterConverting() && !zombie.canBreakDoors();
            case Creeper creeper -> ((CreeperFuseAccess) creeper).vanadium$isFuseOut();
            case Skeleton skeleton -> !skeleton.isShaking();
            default -> throw new IllegalArgumentException(mob + " is of no hostile type that can have turns");
        };
    }

    /** Whether vanilla's goals have nothing for a mob that is about to get its own turns. */
    boolean canBegin(Monster mob, List<Entity> outsiders) {
        if (this.isClaimed(mob, outsiders)) {
            return false;
        }
        if (mob instanceof Creeper creeper) {
            return !this.creepers.isAtPrey(creeper) && !this.creepers.isFrightened(creeper);
        }
        return mob.getTarget() != null || !this.hasOtherPlans(mob);
    }

    /**
     * Whether vanilla has to go on with a mob that has turns. As often as vanilla's goals look around.
     *
     * @param hunting whether the mob has prey, which goes before all other plans of a zombie or a skeleton
     */
    boolean needsVanilla(Monster mob, List<Entity> outsiders, boolean hunting) {
        if (this.isClaimed(mob, outsiders)) {
            return true;
        }
        if (mob instanceof Creeper creeper) {
            return this.creepers.isFrightened(creeper);
        }
        return !hunting && mob.getRandom().nextInt(SEARCH_INTERVAL) == 0 && this.hasOtherPlans(mob);
    }

    /** Whether something happens to the mob here that doesn't wait for the end of a hunt. */
    private boolean isClaimed(Monster mob, List<Entity> outsiders) {
        return this.burns(mob) || this.seesLoot(mob, outsiders)
                || mob instanceof Skeleton skeleton && this.skeletons.isClaimed(skeleton);
    }

    /** {@code Mob.isSunBurnTick} without its chance. Rain only delays the fire, so vanilla has the mob then, too. */
    private boolean burns(Monster mob) {
        return mob.is(EntityTypeTags.BURN_IN_DAYLIGHT)
                && this.level.environmentAttributes().getValue(EnvironmentAttributes.MONSTERS_BURN, mob.position())
                && isInBrightLight(mob)
                && this.level.canSeeSky(BlockPos.containing(mob.getX(), mob.getEyeY(), mob.getZ()));
    }

    /** Vanilla's monsters go by this value, too. */
    @SuppressWarnings("deprecation")
    private static boolean isInBrightLight(Monster mob) {
        return mob.getLightLevelDependentMagicValue() > BRIGHT;
    }

    private boolean seesLoot(Monster mob, List<Entity> outsiders) {
        if (!mob.canPickUpLoot() || !this.level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            return false;
        }

        AABB reach = mob.getBoundingBox().inflate(PICKUP_REACH, 0.0, PICKUP_REACH);
        for (int i = 0; i < outsiders.size(); i++) {
            if (outsiders.get(i) instanceof ItemEntity item && !item.isRemoved()
                    && item.getBoundingBox().intersects(reach) && mob.wantsToPickUp(this.level, item.getItem())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether vanilla's goals would do more with a zombie or a skeleton that hunts no player than stroll and look
     * around. Skeletons don't care for villages and eggs.
     */
    private boolean hasOtherPlans(Monster mob) {
        boolean isZombie = mob instanceof Zombie;
        BlockPos pos = mob.blockPosition();
        // MoveThroughVillageGoal
        if (isZombie && !this.level.isBrightOutside() && this.level.isCloseToVillage(pos, VILLAGE_DISTANCE)) {
            return true;
        }

        double range = mob.getAttributeValue(Attributes.FOLLOW_RANGE);
        AABB area = mob.getBoundingBox().inflate(range);
        this.enemies.range(range);
        return isZombie && this.finds(mob, AbstractVillager.class, this.enemies, area)
                || this.finds(mob, IronGolem.class, this.enemies, area)
                || this.finds(mob, Turtle.class, this.youngTurtles.range(range), area)
                || isZombie && this.isNearTurtleEggs(pos);
    }

    private boolean finds(Monster mob, Class<? extends LivingEntity> type, TargetingConditions conditions, AABB area) {
        return this.level.getNearestEntity(type, conditions, mob, mob.getX(), mob.getEyeY(), mob.getZ(), area) != null;
    }

    /**
     * Whether a loaded section that vanilla's goal would go through block by block may have an egg. By its palette,
     * so it can say so for one whose last egg is gone.
     */
    private boolean isNearTurtleEggs(BlockPos pos) {
        if (!this.level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            return false;
        }

        int firstY = Math.max(SectionPos.blockToSectionCoord(pos.getY() - EGG_DEPTH), this.level.getMinSectionY());
        int lastY = Math.min(SectionPos.blockToSectionCoord(pos.getY() + EGG_HEIGHT), this.level.getMaxSectionY());
        int lastX = SectionPos.blockToSectionCoord(pos.getX() + EGG_DISTANCE);
        int lastZ = SectionPos.blockToSectionCoord(pos.getZ() + EGG_DISTANCE);
        for (int x = SectionPos.blockToSectionCoord(pos.getX() - EGG_DISTANCE); x <= lastX; x++) {
            for (int z = SectionPos.blockToSectionCoord(pos.getZ() - EGG_DISTANCE); z <= lastZ; z++) {
                LevelChunk chunk = this.level.getChunkSource().getChunkNow(x, z);
                for (int y = firstY; chunk != null && y <= lastY; y++) {
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(y));
                    if (!section.hasOnlyAir() && section.maybeHas(TURTLE_EGG)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** When a mob that gets its own turns may hit next, if vanilla's goal has hit somebody just before. */
    void begin(AdoptedMob known) {
        // The mob hasn't counted this tick yet.
        known.nextAttack = this.level.getGameTime() + Math.max(0, ticksUntilAttack(known.mob) - 1);
    }

    /** How many ticks after its current one a mob may hit again, whether its turns or vanilla's goal hit last. */
    static int ticksUntilAttack(Mob mob) {
        return mob.getLastHurtMob() == null ? 0
                : Math.max(0, mob.getLastHurtMobTimestamp() + ATTACK_INTERVAL_TICKS - mob.tickCount);
    }

    /**
     * Whom the mob hunts from now on and where its turns have to look, or null for nobody. It stays with its prey, also
     * with one that somebody else has given it, until it has lost it. As often as vanilla's goals look around.
     */
    @Nullable Prey look(AdoptedMob known, Monster mob) {
        // Vanilla does this in each tick of its own. Otherwise whoever was hidden once would stay so.
        mob.getSensing().tick();
        long time = this.level.getGameTime();
        Prey last = known.input.prey();
        LivingEntity target = mob.getTarget();
        if (target != null && this.canKeep(mob, target)) {
            boolean isNew = last == null || last.entity() != target.getId();
            if (isNew || mob.hasLineOfSight(target)) {
                known.preySeen = time;
                Prey seen = Prey.of(target);
                return last != null && seen.isNear(last, SIGHT_TOLERANCE) ? last : seen;
            }
            if (time - known.preySeen <= MEMORY_TICKS) {
                return mob instanceof Skeleton ? last.hidden() : last;
            }
        }

        mob.setTarget(null);
        if (mob.getRandom().nextInt(SEARCH_INTERVAL) != 0) {
            return null;
        }
        Player found = this.level.getNearestPlayer(
                this.enemies.range(mob.getAttributeValue(Attributes.FOLLOW_RANGE)), mob, mob.getX(), mob.getEyeY(),
                mob.getZ());
        if (found == null) {
            return null;
        }
        mob.setTarget(found);
        known.preySeen = time;
        return Prey.of(found);
    }

    /** As vanilla's {@code TargetGoal}, for a target that {@code Mob.getTarget} still finds valid. */
    private boolean canKeep(Monster mob, LivingEntity target) {
        Team team = mob.getTeam();
        double range = mob.getAttributeValue(Attributes.FOLLOW_RANGE);
        return target.level() == this.level && (team == null || target.getTeam() != team)
                && mob.distanceToSqr(target) <= range * range;
    }

    /**
     * Hits the prey if the body's last turn has asked for it and the live mob can do it. Each turn asks for one hit, so
     * a mob whose turns are held up doesn't go on hitting. What the turn saw doesn't count here: only the live prey
     * does, where it is now.
     *
     * <p>A creeper hits nobody, and a skeleton shoots. Like most mobs in vanilla they are aggressive all along, where a
     * zombie is only while it raises its arms.
     */
    void attack(AdoptedMob known, Monster mob, MobBody body) {
        long time = this.level.getGameTime();
        LivingEntity target = mob.getTarget();
        MobHunt hunt = body.intent().hunt();
        boolean isAggressive = target != null && hunt.isHunting()
                && (!(mob instanceof Zombie) || known.nextAttack - time < ATTACK_INTERVAL_TICKS / 2);
        if (mob.isAggressive() != isAggressive) {
            mob.setAggressive(isAggressive);
        }

        if (mob instanceof Creeper) {
            return;
        }
        if (mob instanceof Skeleton skeleton) {
            boolean isPrey = target != null && hunt.prey() == target.getId() && this.canKeep(mob, target);
            this.skeletons.followBow(known, skeleton, hunt, isPrey ? target : null);
            return;
        }
        if (target == null || !hunt.reaches() || hunt.prey() != target.getId() || time < known.nextAttack
                || body.lastTurn() == known.attackTurn || !this.canKeep(mob, target)
                || !mob.isWithinMeleeAttackRange(target) || !mob.hasLineOfSight(target)) {
            return;
        }
        // Before the hit, whose callbacks may do anything.
        known.attackTurn = body.lastTurn();
        known.nextAttack = time + ATTACK_INTERVAL_TICKS;
        mob.swingForAttack(InteractionHand.MAIN_HAND);
        mob.doHurtTarget(this.level, target);
    }

    /** {@code Monster.updateNoActionTime}. */
    void updateNoActionTime(Monster mob) {
        if (isInBrightLight(mob)) {
            mob.setNoActionTime(mob.getNoActionTime() + BRIGHT_NO_ACTION_TICKS);
        }
    }
}
