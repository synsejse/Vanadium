package com.synsenetwork.vanadium.hubbench;

import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The walled square around the origin: pigs and cows on its grass, a tuft of short grass for each player, and hoppers
 * and redstone clocks on a level above them, where no dropped item gets in. Server thread, except for {@link #mobs}.
 */
final class Hub {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Blocks of ground for each of them. The square is as large as either needs. */
    private static final int AREA_PER_MOB = 2;
    private static final int AREA_PER_PLAYER = 9;

    /** Half the side, in blocks. What is above the mobs needs as much. */
    private static final int MIN_RADIUS = 12;
    private static final int WALL_HEIGHT = 2;

    /** Between the wall and the middle of a player's circle, in blocks. */
    private static final int PLAYER_MARGIN = 3;

    /** From the ground to the hoppers, in blocks. */
    private static final int MACHINE_HEIGHT = 6;

    /** Two hoppers that pass items to each other for ever, in rows north of the origin. */
    private static final int PAIR_ROWS = 4;
    private static final int PAIRS_PER_ROW = 4;
    private static final int PAIR_DISTANCE = 5;
    private static final int ITEMS_PER_PAIR = 8;

    /** Two observers that look at each other, with a line of dust behind either, in rows south of the origin. */
    private static final int CLOCKS = 5;
    private static final int DUST_LENGTH = 8;
    private static final int ROW_DISTANCE = 2;

    private static final int MAX_SPAWNS_PER_TICK = 500;

    /** From one look for dead animals to the next. */
    private static final int REFILL_TICKS = 20;

    /** Around a player, in blocks. They move on before they hit, and reach 3 blocks. */
    private static final double TARGET_DISTANCE = 1.5;

    /** After so many ticks without a player in 32 blocks, an animal doesn't stroll. */
    private static final int IDLE_TICKS = 100;

    private static final long SEED = 4711;

    /** In ticks, 0 or less if the hopper may move items. Private in Minecraft. */
    private static final Field COOLDOWN = Reflection.field(HopperBlockEntity.class, "cooldownTime");

    private final ServerLevel level;
    private final int mobCount;
    private final int radius;
    private final int groundY;
    private final List<Vec3> homes = new ArrayList<>();
    private final List<BlockPos> chunks = new ArrayList<>();
    private final SplittableRandom random = new SplittableRandom(SEED);

    /** Those in the level, by UUID. Any thread may read it. */
    private final Map<UUID, HubMob> mobs = new ConcurrentHashMap<>();
    private final List<Animal> population = new ArrayList<>();
    private int ticksToRefill = REFILL_TICKS;

    /** The western hopper of each pair. */
    private final List<BlockPos> pairs = new ArrayList<>();

    /** Both of each pair, and their cooldowns at the end of the last tick. */
    private final List<HopperBlockEntity> hoppers = new ArrayList<>();
    private final int[] cooldowns = new int[2 * PAIR_ROWS * PAIRS_PER_ROW];

    /** One observer of each clock, and whether it was on in the last tick. */
    private final List<BlockPos> clocks = new ArrayList<>();
    private final boolean[] wasOn = new boolean[CLOCKS];

    /** Since the start. */
    private long brokenGrass;
    private long clockChanges;
    private long cooldownRestarts;

    Hub(ServerLevel level, int mobCount, int players) {
        this.level = level;
        this.mobCount = mobCount;
        this.groundY = level.getMinY() + GROUND_LAYERS;
        int area = Math.max(AREA_PER_MOB * mobCount, AREA_PER_PLAYER * players);
        this.radius = Math.max(MIN_RADIUS, (int) Math.ceil(Math.sqrt(area) / 2));

        int columns = (int) Math.ceil(Math.sqrt(players));
        double distance = 2.0 * (this.radius - PLAYER_MARGIN) / columns;
        for (int i = 0; i < players; i++) {
            this.homes.add(new Vec3(PLAYER_MARGIN - this.radius + (i % columns + 0.5) * distance, this.groundY,
                    PLAYER_MARGIN - this.radius + (i / columns + 0.5) * distance));
        }

        int edge = this.radius + 1;
        for (int x = SectionPos.blockToSectionCoord(-edge); x <= SectionPos.blockToSectionCoord(edge); x++) {
            for (int z = SectionPos.blockToSectionCoord(-edge); z <= SectionPos.blockToSectionCoord(edge); z++) {
                this.chunks.add(new ChunkPos(x, z).getMiddleBlockPosition(this.groundY));
            }
        }
    }

    int radius() {
        return this.radius;
    }

    /** Where the animals stand. */
    int groundY() {
        return this.groundY;
    }

    /** Where the players walk, one each. */
    List<Vec3> homes() {
        return this.homes;
    }

    Map<UUID, HubMob> mobs() {
        return this.mobs;
    }

    /** Those in the level, and for up to a second those that have died. */
    List<Animal> population() {
        return this.population;
    }

    /** Asks for the chunks and keeps them ticking, wherever the players are. Doesn't wait for them. */
    void load() {
        for (BlockPos chunk : this.chunks) {
            this.level.getChunkSource().updateChunkForced(ChunkPos.containing(chunk), true);
        }
    }

    boolean isLoaded() {
        return this.chunks.stream().allMatch(this.level::isPositionEntityTicking);
    }

    void build() {
        check(this.level.getBlockState(new BlockPos(0, this.groundY - 1, 0)).is(Blocks.GRASS_BLOCK),
                "the world is not the fixture's flat one");
        int edge = this.radius + 1;
        for (int y = this.groundY; y < this.groundY + WALL_HEIGHT; y++) {
            for (int i = -edge; i <= edge; i++) {
                this.place(new BlockPos(i, y, -edge), Blocks.STONE.defaultBlockState());
                this.place(new BlockPos(i, y, edge), Blocks.STONE.defaultBlockState());
                this.place(new BlockPos(-edge, y, i), Blocks.STONE.defaultBlockState());
                this.place(new BlockPos(edge, y, i), Blocks.STONE.defaultBlockState());
            }
        }
        for (Vec3 home : this.homes) {
            this.place(BlockPos.containing(home), Blocks.SHORT_GRASS.defaultBlockState());
        }

        int machineY = this.groundY + MACHINE_HEIGHT;
        for (int row = 1; row <= PAIR_ROWS; row++) {
            for (int i = 0; i < PAIRS_PER_ROW; i++) {
                this.placePair(new BlockPos((i - PAIRS_PER_ROW / 2) * PAIR_DISTANCE, machineY, -ROW_DISTANCE * row));
            }
        }
        for (int row = 1; row <= CLOCKS; row++) {
            this.placeClock(new BlockPos(0, machineY, ROW_DISTANCE * row));
        }
    }

    private void placePair(BlockPos west) {
        BlockState hopper = Blocks.HOPPER.defaultBlockState();
        this.place(west, hopper.setValue(HopperBlock.FACING, Direction.EAST));
        this.place(west.east(), hopper.setValue(HopperBlock.FACING, Direction.WEST));
        this.container(west).setItem(0, new ItemStack(Items.CLAY_BALL, ITEMS_PER_PAIR));
        this.pairs.add(west);
        this.hoppers.add((HopperBlockEntity) this.container(west));
        this.hoppers.add((HopperBlockEntity) this.container(west.east()));
    }

    /** The second observer changes what the first one sees, and from then on each answers the other. */
    private void placeClock(BlockPos west) {
        for (int i = 1; i <= DUST_LENGTH; i++) {
            for (BlockPos dust : List.of(west.west(i), west.east(1 + i))) {
                this.place(dust.below(), Blocks.STONE.defaultBlockState());
                this.place(dust, Blocks.REDSTONE_WIRE.defaultBlockState());
            }
        }

        BlockState observer = Blocks.OBSERVER.defaultBlockState();
        this.place(west, observer.setValue(ObserverBlock.FACING, Direction.EAST));
        this.place(west.east(), observer.setValue(ObserverBlock.FACING, Direction.WEST));
        this.clocks.add(west);
    }

    private void place(BlockPos pos, BlockState state) {
        this.level.setBlockAndUpdate(pos, Block.updateFromNeighbourShapes(state, this.level, pos));
    }

    private Container container(BlockPos pos) {
        if (this.level.getBlockEntity(pos) instanceof Container container) {
            return container;
        }
        throw new AssertionError("no container at " + pos);
    }

    /** Puts some of the missing animals in. Returns whether all are there. */
    boolean fill() {
        int spawns = Math.min(MAX_SPAWNS_PER_TICK, this.mobCount - this.population.size());
        for (int i = 0; i < spawns; i++) {
            EntityType<? extends Animal> type = this.random.nextBoolean() ? EntityTypes.PIG : EntityTypes.COW;
            Animal animal = type.create(this.level, EntitySpawnReason.COMMAND);
            check(animal != null, () -> "could not create " + type);
            animal.snapTo(this.coordinate(), this.groundY, this.coordinate(), (float) this.random.nextDouble(360), 0);
            // First, so that no turn is missed.
            this.mobs.put(animal.getUUID(), new HubMob(animal.getId()));
            check(this.level.addFreshEntity(animal), "an animal was not added");
            this.population.add(animal);
        }
        return this.population.size() == this.mobCount;
    }

    /** Away from the wall by more than half a cow. */
    private double coordinate() {
        return this.random.nextDouble(1 - this.radius, this.radius - 1);
    }

    /** Grass grows back at once, and dead animals are replaced within a second. */
    void endTick() {
        for (Vec3 home : this.homes) {
            BlockPos grass = BlockPos.containing(home);
            if (this.level.getBlockState(grass).isAir()) {
                this.brokenGrass++;
                this.place(grass, Blocks.SHORT_GRASS.defaultBlockState());
            }
        }

        for (int i = 0; i < CLOCKS; i++) {
            boolean on = this.level.getBlockState(this.clocks.get(i)).getValue(ObserverBlock.POWERED);
            if (on != this.wasOn[i]) {
                this.wasOn[i] = on;
                this.clockChanges++;
            }
        }

        // The items don't show it: two hoppers that pass one to each other in a tick have as many as before.
        for (int i = 0; i < this.cooldowns.length; i++) {
            int cooldown = Reflection.<Integer>get(COOLDOWN, this.hoppers.get(i));
            if (cooldown > this.cooldowns[i]) {
                this.cooldownRestarts++;
            }
            this.cooldowns[i] = cooldown;
        }

        this.ticksToRefill--;
        if (this.ticksToRefill == 0) {
            this.ticksToRefill = REFILL_TICKS;
            this.population.removeIf(animal -> {
                boolean gone = animal.isRemoved() || !animal.isAlive();
                if (gone) {
                    this.mobs.remove(animal.getUUID());
                }
                return gone;
            });
        }
        this.fill();
    }

    /** The network ID of an animal that the player can hit, or 0. */
    int targetNear(ServerPlayer player) {
        List<Animal> near = this.level.getEntitiesOfClass(Animal.class,
                player.getBoundingBox().inflate(TARGET_DISTANCE), Animal::isAlive);
        return near.isEmpty() ? 0 : near.getFirst().getId();
    }

    /** How many times a player has broken their grass. */
    long brokenGrass() {
        return this.brokenGrass;
    }

    /** How many times an observer of a clock has changed, as seen at the end of each tick. */
    long clockChanges() {
        return this.clockChanges;
    }

    int hopperCount() {
        return this.hoppers.size();
    }

    /**
     * How many times the cooldown of a hopper was longer at the end of a tick than at the end of the one before. Shows
     * that items moved here, not how many: one transfer can restart both hoppers of a pair, and on v3 one that the
     * host installs late can have no cooldown left.
     */
    long cooldownRestarts() {
        return this.cooldownRestarts;
    }

    /** How many animals have been without a player near for so long that they only stand. */
    long idleAnimals() {
        return this.population.stream().filter(animal -> animal.getNoActionTime() >= IDLE_TICKS).count();
    }

    /** What the hoppers passed on for the whole run is still there, once. */
    void checkHoppers() {
        for (BlockPos west : this.pairs) {
            int items = this.container(west).countItem(Items.CLAY_BALL)
                    + this.container(west.east()).countItem(Items.CLAY_BALL);
            check(items == ITEMS_PER_PAIR,
                    () -> "two hoppers at " + west + " have " + items + " items of " + ITEMS_PER_PAIR);
        }
    }
}
