package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.HarvestFarmland;
import net.minecraft.world.entity.ai.behavior.TryLaySpawnOnFluidNearLand;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.MoveToBlockGoal;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.animal.fox.Fox;
import net.minecraft.world.entity.animal.frog.Frog;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.rabbit.Rabbit;
import net.minecraft.world.entity.animal.turtle.Turtle;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Silverfish;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.integration.Races.AREA;
import static com.synsenetwork.vanadium.integration.Races.ORIGIN;
import static com.synsenetwork.vanadium.integration.Races.RACERS;
import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Entities that change one block in the same instant: what the block holds goes to one of them. Regions that change
 * blocks of one section: none of the changes is missed ({@link Races}).
 */
final class BlockRaceChecks {
    /** {@code adjustedTickDelay(30)} for a goal that doesn't tick every tick. */
    private static final int BEE_GROWS_ONCE_IN = 15;

    /** Blocks that each region changes. */
    private static final int CHANGES = 64;
    private static final Field CHANGED_BLOCKS = Reflection.field(ChunkHolder.class, "changedBlocksPerSection");
    private static final Field GOAL_POS = Reflection.field(MoveToBlockGoal.class, "blockPos");
    private static final Field LAY_EGG_COUNTER = Reflection.field(Turtle.class, "layEggCounter");
    private static final Field BURIED = Reflection.field(BrushableBlockEntity.class, "item");
    private static final Field BRUSH_COUNT = Reflection.field(BrushableBlockEntity.class, "brushCount");
    private static final Field FARMLAND_POS = Reflection.field(HarvestFarmland.class, "aboveFarmlandPos");

    private static final Method TICK_HARVEST =
            Reflection.method(HarvestFarmland.class, "tick", ServerLevel.class, Villager.class, long.class);

    private static final Method CREATE_WITHER_ROSE =
            Reflection.method(LivingEntity.class, "createWitherRose", LivingEntity.class);

    private static final Constructor<FallingBlockEntity> FALLING_BLOCK = Reflection.constructor(
            FallingBlockEntity.class, Level.class, double.class, double.class, double.class, BlockState.class);

    private final ServerLevel level;
    private final Races races;

    BlockRaceChecks(ServerLevel level) {
        this.level = level;
        this.races = new Races(level);
    }

    void run() {
        this.races.run(() -> {
            this.races.race("destroyBlock", this::destroyBlock);
            this.races.race("endermanTake", this::endermanTake);
            this.races.race("endermanPlace", this::endermanPlace);
            this.races.race("endermanKilledTaking", this::endermanKilledTaking);
            this.races.race("endermanKilledPlacing", this::endermanKilledPlacing);
            this.races.race("foxBerries", this::foxBerries);
            this.races.race("fallingBlocks", this::fallingBlocks);
            this.races.race("villagerPlants", this::villagerPlants);
            this.races.race("silverfishMerge", this::silverfishMerge);
            this.races.race("witherRose", this::witherRose);
            this.races.race("leashKnot", this::leashKnot);
            this.races.race("rabbitCarrots", this::rabbitCarrots);
            this.races.race("beeCrops", this::beeCrops);
            this.races.race("turtleEggs", this::turtleEggs);
            this.races.race("frogSpawn", this::frogSpawn);
            this.races.race("snowTrail", this::snowTrail);
            this.races.race("brushing", this::brushing);
            this.races.race("changedBlocks", this::changedBlocks);
        });
        System.out.println("BLOCK_RACE_CHECKS_PASSED");
    }

    private boolean destroyBlock() {
        this.races.place(ORIGIN, Blocks.DIRT);
        this.races.together(this.races.racers(EntityTypes.PIG), pig -> this.level.destroyBlock(ORIGIN, true, pig));
        return this.races.dropped() == 1 && this.level.getBlockState(ORIGIN).isAir();
    }

    private boolean endermanTake(int round) {
        List<Enderman> endermen = this.races.racers(EntityTypes.ENDERMAN);
        BlockPos target = seed(endermen, round, 2, 3);
        this.races.place(target, Blocks.DIRT);
        Map<Mob, Goal> goals = this.races.goals(endermen, "EndermanTakeBlockGoal");
        this.races.together(endermen, enderman -> goals.get(enderman).tick());
        return endermen.stream().filter(enderman -> enderman.getCarriedBlock() != null).count() == 1
                && this.level.getBlockState(target).isAir();
    }

    private boolean endermanPlace(int round) {
        List<Enderman> endermen = this.races.racers(EntityTypes.ENDERMAN);
        BlockPos target = seed(endermen, round, 1, 2);
        this.races.place(target.below(), Blocks.STONE);
        List<Block> carried = List.of(Blocks.DIRT, Blocks.SAND, Blocks.GRAVEL, Blocks.CLAY);
        for (int i = 0; i < RACERS; i++) {
            endermen.get(i).setCarriedBlock(carried.get(i).defaultBlockState());
        }
        Map<Mob, Goal> goals = this.races.goals(endermen, "EndermanLeaveBlockGoal");
        this.races.together(endermen, enderman -> goals.get(enderman).tick());
        return endermen.stream().filter(enderman -> enderman.getCarriedBlock() == null).count() == 1
                && !this.level.getBlockState(target).isAir();
    }

    private boolean endermanKilledTaking(int round) {
        Enderman enderman = this.races.create(EntityTypes.ENDERMAN);
        BlockPos target = seed(List.of(enderman), round, 2, 3);
        this.races.place(target, Blocks.DIRT);
        return this.killed(enderman, "EndermanTakeBlockGoal", target);
    }

    private boolean endermanKilledPlacing(int round) {
        Enderman enderman = this.races.create(EntityTypes.ENDERMAN);
        BlockPos target = seed(List.of(enderman), round, 1, 2);
        this.races.place(target.below(), Blocks.STONE);
        enderman.setCarriedBlock(Blocks.DIRT.defaultBlockState());
        return this.killed(enderman, "EndermanLeaveBlockGoal", target);
    }

    /** Kills the enderman while it waits to take or place dirt at the target, because others change blocks, too. */
    private boolean killed(Enderman enderman, String goalName, BlockPos target) {
        Goal goal = this.races.goal(enderman, goalName);
        List<Pig> pigs = this.races.racers(EntityTypes.PIG, RACERS - 1);
        Pig killer = pigs.getFirst();
        this.races.together(Races.with(pigs, enderman), racer -> {
            if (racer == enderman) {
                goal.tick();
            } else if (racer == killer) {
                enderman.hurtServer(this.level, this.level.damageSources().mobAttack(killer), 1000);
            } else {
                this.level.setBlock(ORIGIN.offset(3, pigs.indexOf(racer), 3), Blocks.STONE.defaultBlockState(),
                        Block.UPDATE_ALL);
            }
        });
        int left = this.level.getBlockState(target).is(Blocks.DIRT) ? 1 : 0;
        return enderman.isDeadOrDying() && this.races.dropped(Items.DIRT) + left == 1;
    }

    private boolean foxBerries() {
        this.races.place(ORIGIN, Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 3));
        List<Fox> foxes = this.races.racers(EntityTypes.FOX);
        for (Fox fox : foxes) {
            fox.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        }
        Map<Mob, Goal> goals = this.races.goals(foxes, "FoxEatBerriesGoal");
        for (Goal goal : goals.values()) {
            Reflection.set(GOAL_POS, goal, ORIGIN);
        }
        Method pick = Reflection.method(goals.get(foxes.getFirst()).getClass(), "onReachedTarget");
        this.races.together(foxes, fox -> Reflection.call(pick, goals.get(fox)));

        int berries = this.races.dropped();
        for (Fox fox : foxes) {
            berries += fox.getMainHandItem().getCount();
        }
        return (berries == 2 || berries == 3)
                && this.level.getBlockState(ORIGIN).getValue(SweetBerryBushBlock.AGE) == 1;
    }

    private boolean fallingBlocks() {
        this.races.place(ORIGIN.below(), Blocks.STONE);
        List<FallingBlockEntity> falling = new ArrayList<>();
        for (Block block : List.of(Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL, Blocks.DIRT)) {
            falling.add(Reflection.create(FALLING_BLOCK, this.level, ORIGIN.getX() + 0.5, (double) ORIGIN.getY(),
                    ORIGIN.getZ() + 0.5, block.defaultBlockState()));
        }
        this.races.together(falling, FallingBlockEntity::tick);
        return this.races.dropped() == RACERS - 1 && !this.level.getBlockState(ORIGIN).isAir()
                && falling.stream().allMatch(Entity::isRemoved);
    }

    private boolean villagerPlants() {
        this.races.place(ORIGIN.below(), Blocks.FARMLAND);
        List<Villager> villagers = this.races.racers(EntityTypes.VILLAGER);
        List<Item> seeds = List.of(Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO, Items.BEETROOT_SEEDS);
        Map<Villager, HarvestFarmland> behaviors = new HashMap<>();
        for (int i = 0; i < RACERS; i++) {
            villagers.get(i).getInventory().setItem(0, new ItemStack(seeds.get(i), 4));
            HarvestFarmland behavior = new HarvestFarmland();
            Reflection.set(FARMLAND_POS, behavior, ORIGIN);
            behaviors.put(villagers.get(i), behavior);
        }
        this.races.together(villagers, villager ->
                Reflection.call(TICK_HARVEST, behaviors.get(villager), this.level, villager, 1L));

        int left = 0;
        for (Villager villager : villagers) {
            left += villager.getInventory().getItem(0).getCount();
        }
        return left == 4 * RACERS - 1;
    }

    private boolean silverfishMerge() {
        List<Silverfish> silverfish = this.races.racers(EntityTypes.SILVERFISH);
        this.races.place(ORIGIN.north(), Blocks.STONE);
        Map<Mob, Goal> goals = this.races.goals(silverfish, "SilverfishMergeWithStoneGoal");
        for (Goal goal : goals.values()) {
            Reflection.set(Reflection.field(goal.getClass(), "doMerge"), goal, true);
            Reflection.set(Reflection.field(goal.getClass(), "selectedDirection"), goal, Direction.NORTH);
        }
        this.races.together(silverfish, fish -> goals.get(fish).start());
        return silverfish.stream().filter(Entity::isRemoved).count() == 1
                && this.level.getBlockState(ORIGIN.north()).is(Blocks.INFESTED_STONE);
    }

    private boolean witherRose() {
        this.races.place(ORIGIN.below(), Blocks.DIRT);
        WitherBoss wither = this.races.create(EntityTypes.WITHER);
        this.races.together(this.races.racers(EntityTypes.PIG), pig ->
                Reflection.call(CREATE_WITHER_ROSE, pig, wither));
        return this.races.dropped() == RACERS - 1 && this.level.getBlockState(ORIGIN).is(Blocks.WITHER_ROSE);
    }

    private boolean leashKnot() {
        this.races.place(ORIGIN, Blocks.OAK_FENCE);
        this.races.together(this.races.racers(EntityTypes.PIG), _ ->
                LeashFenceKnotEntity.getOrCreateKnot(this.level, ORIGIN));
        return this.level.getEntitiesOfClass(LeashFenceKnotEntity.class, AREA).size() == 1;
    }

    /** Rabbits eat from a carrot plant that somebody breaks: it doesn't come back. */
    private boolean rabbitCarrots() {
        this.races.place(ORIGIN.below(), Blocks.FARMLAND);
        this.races.place(ORIGIN, Blocks.CARROTS.defaultBlockState().setValue(CropBlock.AGE, 7));
        List<Rabbit> rabbits = this.races.racers(EntityTypes.RABBIT, RACERS - 1);
        Map<Mob, Goal> goals = this.races.goals(rabbits, "RaidGardenGoal");
        for (Goal goal : goals.values()) {
            Reflection.set(GOAL_POS, goal, ORIGIN.below());
            Reflection.set(Reflection.field(goal.getClass(), "canRaid"), goal, true);
        }
        Pig farmer = this.races.create(EntityTypes.PIG);
        this.races.together(Races.with(rabbits, farmer), racer -> {
            if (racer == farmer) {
                this.level.destroyBlock(ORIGIN, true, farmer);
            } else {
                goals.get(racer).tick();
            }
        });
        return this.level.getBlockState(ORIGIN).isAir();
    }

    /** Bees let a crop grow that somebody breaks. */
    private boolean beeCrops() {
        BlockPos crop = ORIGIN.below();
        this.races.place(crop.below(), Blocks.FARMLAND);
        this.races.place(crop, Blocks.WHEAT);
        List<Bee> bees = this.races.racers(EntityTypes.BEE, RACERS - 1);
        Map<Mob, Goal> goals = this.races.goals(bees, "BeeGrowCropGoal");
        long lucky = luckySeed(bees.getFirst().getRandom());
        for (Bee bee : bees) {
            bee.getRandom().setSeed(lucky);
        }
        Pig farmer = this.races.create(EntityTypes.PIG);
        this.races.together(Races.with(bees, farmer), racer -> {
            if (racer == farmer) {
                this.level.destroyBlock(crop, true, farmer);
            } else {
                goals.get(racer).tick();
            }
        });
        return this.level.getBlockState(crop).isAir();
    }

    /** One with which a bee lets the crop grow at its first try. */
    private static long luckySeed(RandomSource random) {
        long seed = 0;
        random.setSeed(seed);
        while (random.nextInt(BEE_GROWS_ONCE_IN) != 0) {
            seed++;
            random.setSeed(seed);
        }
        return seed;
    }

    /** Turtles lay eggs where somebody puts a stone. The stone stays, and no turtle lays its eggs on another's. */
    private boolean turtleEggs() {
        this.races.place(ORIGIN.below(), Blocks.SAND);
        List<Turtle> turtles = this.races.racers(EntityTypes.TURTLE, RACERS - 1);
        Map<Mob, Goal> goals = this.races.goals(turtles, "TurtleLayEggGoal");
        for (Turtle turtle : turtles) {
            Reflection.set(GOAL_POS, goals.get(turtle), ORIGIN.below());
            Reflection.set(LAY_EGG_COUNTER, turtle, 1_000);
        }
        Pig pig = this.races.create(EntityTypes.PIG);
        this.races.together(Races.with(turtles, pig), racer -> {
            if (racer == pig) {
                this.putStone(ORIGIN);
            } else {
                goals.get(racer).tick();
            }
        });
        return this.level.getBlockState(ORIGIN).is(Blocks.STONE)
                && turtles.stream().filter(Turtle::isInLove).count() <= 1;
    }

    private boolean frogSpawn() {
        this.races.place(ORIGIN.below(), Blocks.STONE);
        this.races.place(ORIGIN.below().north(), Blocks.WATER);
        List<Frog> frogs = this.races.racers(EntityTypes.FROG, RACERS - 1);
        Map<Mob, BehaviorControl<LivingEntity>> layings = new HashMap<>();
        for (Frog frog : frogs) {
            frog.setOnGround(true);
            frog.getBrain().setMemory(MemoryModuleType.IS_PREGNANT, Unit.INSTANCE);
            frog.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(ORIGIN, 1, 0));
            layings.put(frog, TryLaySpawnOnFluidNearLand.create(Blocks.FROGSPAWN));
        }
        Pig pig = this.races.create(EntityTypes.PIG);
        this.races.together(Races.with(frogs, pig), racer -> {
            if (racer == pig) {
                this.putStone(ORIGIN.north());
            } else {
                layings.get(racer).tryStart(this.level, racer, this.level.getGameTime());
            }
        });
        return this.level.getBlockState(ORIGIN.north()).is(Blocks.STONE) && frogs.stream()
                .filter(frog -> !frog.getBrain().hasMemoryValue(MemoryModuleType.IS_PREGNANT)).count() <= 1;
    }

    private boolean snowTrail() {
        this.races.place(ORIGIN.below(), Blocks.STONE);
        List<SnowGolem> golems = this.races.racers(EntityTypes.SNOW_GOLEM, RACERS - 1);
        Pig pig = this.races.create(EntityTypes.PIG);
        this.races.together(Races.with(golems, pig), racer -> {
            if (racer == pig) {
                this.putStone(ORIGIN);
            } else {
                racer.aiStep();
            }
        });
        return this.level.getBlockState(ORIGIN).is(Blocks.STONE);
    }

    /** The others wait for it as they would for an explosion. */
    private void putStone(BlockPos pos) {
        try (OwnershipScope scope = OwnershipScope.enterShared(Interactions.Write.BLOCK)) {
            check(scope != null, "not in a tick");
            this.races.busy();
            this.level.setBlock(pos, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        }
    }

    /** Several brush the last grains away: what lay in the sand falls out once. */
    private boolean brushing() {
        this.races.place(ORIGIN, Blocks.SUSPICIOUS_SAND);
        BrushableBlockEntity sand = (BrushableBlockEntity) this.level.getBlockEntity(ORIGIN);
        Reflection.set(BURIED, sand, new ItemStack(Items.DIAMOND));
        Reflection.set(BRUSH_COUNT, sand, 9);
        this.races.together(this.races.racers(EntityTypes.PIG), pig ->
                sand.brush(this.level.getGameTime(), this.level, pig, Direction.UP, new ItemStack(Items.BRUSH)));
        return this.races.dropped(Items.DIAMOND) == 1 && this.level.getBlockState(ORIGIN).is(Blocks.SAND);
    }

    /** Several regions change blocks of one section: players will hear of all of them, and one region was the first. */
    private boolean changedBlocks() {
        ChunkHolder holder = Objects.requireNonNull(
                this.level.getChunkSource().getVisibleChunkIfPresent(ChunkPos.pack(ORIGIN)));
        LevelChunk chunk = this.level.getChunkAt(ORIGIN);
        holder.broadcastChanges(chunk);
        SectionPos section = SectionPos.of(ORIGIN);
        AtomicInteger first = new AtomicInteger();
        this.races.inRegions(racer -> {
            for (int i = 0; i < CHANGES; i++) {
                if (holder.blockChanged(section.relativeToBlockPos((short) (i * RACERS + racer)))) {
                    first.incrementAndGet();
                }
            }
        });
        ShortSet[] changed = Reflection.get(CHANGED_BLOCKS, holder);
        int heard = changed[this.level.getSectionIndex(ORIGIN.getY())].size();
        holder.broadcastChanges(chunk);
        return first.get() == 1 && heard == CHANGES * RACERS;
    }

    /**
     * Gives all endermen the same random stream and returns the block that their goal picks with it.
     *
     * @param reach  how far around them the goal looks, in blocks
     * @param height how far above their feet
     */
    private static BlockPos seed(List<Enderman> endermen, int round, double reach, double height) {
        long seed = round * 7919L;
        Enderman first = endermen.getFirst();
        RandomSource random = first.getRandom();
        random.setSeed(seed);
        int x = Mth.floor(first.getX() - reach + random.nextDouble() * reach * 2);
        int y = Mth.floor(first.getY() + random.nextDouble() * height);
        int z = Mth.floor(first.getZ() - reach + random.nextDouble() * reach * 2);
        for (Enderman enderman : endermen) {
            enderman.getRandom().setSeed(seed);
        }
        return new BlockPos(x, y, z);
    }
}
