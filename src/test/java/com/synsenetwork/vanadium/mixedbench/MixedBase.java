package com.synsenetwork.vanadium.mixedbench;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * One player base on generated terrain: a 32×32 stone platform (above the terrain and trees) with a hopper-fed furnace
 * array, two circulating hopper rings, a repeater clock driving lamps and pistons, a hydrated wheat farm, an animal pen
 * and villagers with beds and workstations. Everything is built through ordinary block updates before any measurement,
 * at the same place for the same seed and base index.
 */
final class MixedBase {
    /** Client updates and known shapes only: a road or platform block replacing a plant must not pop its neighbours. */
    static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    /** Blocks between bases, in rows of four: far enough that their player areas only meet through explorers. */
    private static final int SPACING = 384;

    /** Half the platform's side. */
    private static final int PLATFORM = 16;

    private final ServerLevel level;
    private final int index;

    /** Platform centre; its y is the platform's walking surface. */
    private final BlockPos centre;
    private final List<BlockPos> outputChests = new ArrayList<>();

    /** The first of the slow clock's lamps, placed with it. */
    private BlockPos clockLamp;
    private boolean isLampLit;
    private long redstoneToggles;

    MixedBase(ServerLevel level, int index) {
        this.level = level;
        this.index = index;
        int centreX = index % 4 * SPACING - 576;
        int centreZ = index / 4 * SPACING - 192;
        int top = level.getSeaLevel();
        // Server-thread chunk loads (generation by C2ME); the bases exist before any measurement.
        for (int x = centreX - PLATFORM; x < centreX + PLATFORM; x++) {
            for (int z = centreZ - PLATFORM; z < centreZ + PLATFORM; z++) {
                top = Math.max(top, this.surface(x, z));
            }
        }
        this.centre = new BlockPos(centreX, top + 1, centreZ);
        this.build();
    }

    /** First free height above the column's highest motion-blocking block, including leaves and fluids. */
    int surface(int x, int z) {
        return this.level.getChunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z))
                .getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1;
    }

    private void build() {
        // Platform floor above the highest terrain, tree or water in the footprint: nothing natural is cut.
        for (int dx = -PLATFORM; dx < PLATFORM; dx++) {
            for (int dz = -PLATFORM; dz < PLATFORM; dz++) {
                this.level.setBlock(this.at(dx, -1, dz), Blocks.STONE.defaultBlockState(), QUIET);
            }
        }
        this.buildFurnaces();
        this.buildHopperRing(this.at(10, 0, -14), 5);
        this.buildHopperRing(this.at(10, 0, -6), 3);
        this.buildClock(this.at(-4, 0, -6));
        this.buildFarm();
        this.buildPen();
        this.buildVillage();
    }

    private BlockPos at(int dx, int dy, int dz) {
        return this.centre.offset(dx, dy, dz);
    }

    private void place(BlockPos pos, BlockState state) {
        check(this.level.setBlock(pos, state, Block.UPDATE_ALL) || this.level.getBlockState(pos) == state,
                () -> "could not place " + state + " at " + pos);
    }

    /**
     * Twelve furnaces: input chest → hopper → furnace top, fuel chest → hopper → furnace side, furnace → hopper →
     * output chest.
     */
    private void buildFurnaces() {
        BlockState chest = Blocks.CHEST.defaultBlockState();
        BlockState hopper = Blocks.HOPPER.defaultBlockState();
        for (int i = 0; i < 12; i++) {
            int x = -14 + 2 * i;
            this.place(this.at(x, 0, -12), chest);
            this.place(this.at(x, 1, -12), hopper.setValue(HopperBlock.FACING, Direction.DOWN));
            this.place(this.at(x, 2, -12),
                    Blocks.FURNACE.defaultBlockState().setValue(AbstractFurnaceBlock.FACING, Direction.SOUTH));
            this.place(this.at(x, 3, -12), hopper.setValue(HopperBlock.FACING, Direction.DOWN));
            this.place(this.at(x, 4, -12), chest);
            this.place(this.at(x, 2, -13), hopper.setValue(HopperBlock.FACING, Direction.SOUTH));
            this.place(this.at(x, 3, -13), chest);

            this.fill(this.at(x, 4, -12), Items.RAW_IRON, Items.COBBLESTONE, Items.SAND);
            this.fill(this.at(x, 3, -13), Items.COAL);
            this.outputChests.add(this.at(x, 0, -12));
        }
    }

    /** Fills a chest with full stacks, as many of each item. */
    private void fill(BlockPos pos, Item... items) {
        Container chest = (Container) this.level.getBlockEntity(pos);
        int slots = chest.getContainerSize();
        for (int slot = 0; slot < slots; slot++) {
            Item item = items[slot * items.length / slots];
            chest.setItem(slot, new ItemStack(item, item.getDefaultMaxStackSize()));
        }
    }

    /**
     * Hoppers around the perimeter of a side×side square, each feeding the next, so items circulate forever.
     *
     * @param corner the north-west one
     */
    private void buildHopperRing(BlockPos corner, int side) {
        BlockPos pos = corner;
        for (Direction facing : List.of(Direction.EAST, Direction.SOUTH, Direction.WEST, Direction.NORTH)) {
            for (int i = 0; i < side - 1; i++) {
                this.place(pos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, facing));
                ((Container) this.level.getBlockEntity(pos)).setItem(0, new ItemStack(Items.COBBLESTONE, 16));
                pos = pos.relative(facing);
            }
        }
    }

    /**
     * A 3×3 repeater ring (four delay-4 repeaters, dust corners) carries one pulse: on 8 ticks, off 24. A dust line
     * from its south-east corner lights ten lamps under it and fires ten upward pistons beside them.
     *
     * @param corner the ring's north-west one
     */
    private void buildClock(BlockPos corner) {
        BlockState wire = Blocks.REDSTONE_WIRE.defaultBlockState();
        List<BlockPos> dust = new ArrayList<>(
                List.of(corner, corner.offset(2, 0, 0), corner.offset(2, 0, 2), corner.offset(0, 0, 2)));
        for (BlockPos pos : dust) {
            this.place(pos, wire);
        }

        // A repeater takes input from its FACING side and outputs on the opposite side; the pulse runs clockwise.
        BlockPos firstRepeater = corner.offset(1, 0, 0);
        this.placeRepeater(firstRepeater, Direction.WEST);
        this.placeRepeater(corner.offset(2, 0, 1), Direction.NORTH);
        this.placeRepeater(corner.offset(1, 0, 2), Direction.EAST);
        this.placeRepeater(corner.offset(0, 0, 1), Direction.SOUTH);

        for (int i = 0; i < 10; i++) {
            BlockPos pos = corner.offset(3 + i, 0, 2);
            this.place(pos.below(), Blocks.REDSTONE_LAMP.defaultBlockState());
            this.place(pos.below().south(),
                    Blocks.PISTON.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.UP));
            this.place(pos, wire);
            dust.add(pos);
        }
        this.clockLamp = corner.offset(3, -1, 2);
        // Placement does not choose dust connections; recompute them now that every neighbour exists.
        this.connect(dust);

        // Inject the pulse: the first repeater turns off after its delay and the next one turns on.
        this.place(firstRepeater,
                this.level.getBlockState(firstRepeater).setValue(BlockStateProperties.POWERED, true));
        this.level.scheduleTick(firstRepeater, Blocks.REPEATER, 8);
    }

    private void placeRepeater(BlockPos pos, Direction facing) {
        this.place(pos, Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, facing)
                .setValue(RepeaterBlock.DELAY, 4));
    }

    /** Gives blocks the shape that their neighbours ask for. */
    private void connect(List<BlockPos> blocks) {
        for (BlockPos pos : blocks) {
            this.place(pos, Block.updateFromNeighbourShapes(this.level.getBlockState(pos), this.level, pos));
        }
    }

    /** 9×9 hydrated farmland around one water source, sown with wheat at mixed ages. */
    private void buildFarm() {
        for (int dx = -14; dx <= -6; dx++) {
            for (int dz = -6; dz <= 2; dz++) {
                BlockPos pos = this.at(dx, -1, dz);
                // The platform may float above the terrain: keep the water source from falling through.
                this.level.setBlock(pos.below(), Blocks.STONE.defaultBlockState(), QUIET);
                if (dx == -10 && dz == -2) {
                    this.place(pos, Blocks.WATER.defaultBlockState());
                    continue;
                }

                this.place(pos, Blocks.FARMLAND.defaultBlockState()
                        .setValue(FarmlandBlock.MOISTURE, FarmlandBlock.MAX_MOISTURE));
                this.place(pos.above(), Blocks.WHEAT.defaultBlockState()
                        .setValue(CropBlock.AGE, Math.floorMod(dx * 7 + dz * 3, 8)));
            }
        }
    }

    /** A fenced pen with cows, sheep, pigs and chickens (chickens lay eggs as item entities). */
    private void buildPen() {
        List<BlockPos> fence = new ArrayList<>();
        for (int dx = 2; dx <= 13; dx++) {
            for (int dz = 4; dz <= 13; dz++) {
                if (dx == 2 || dx == 13 || dz == 4 || dz == 13) {
                    fence.add(this.at(dx, 0, dz));
                }
            }
        }
        for (BlockPos pos : fence) {
            this.place(pos, Blocks.OAK_FENCE.defaultBlockState());
        }
        this.connect(fence);

        List<EntityType<?>> animals =
                List.of(EntityTypes.COW, EntityTypes.SHEEP, EntityTypes.PIG, EntityTypes.CHICKEN);
        for (int row = 0; row < animals.size(); row++) {
            for (int i = 0; i < 4; i++) {
                this.spawn(animals.get(row), this.at(4 + 2 * i, 0, 6 + 2 * row));
            }
        }
    }

    /**
     * Four villagers with beds and job sites (farmer, fisherman, butcher, librarian) beside the farm, and a bell.
     */
    private void buildVillage() {
        List<Block> sites = List.of(Blocks.COMPOSTER, Blocks.BARREL, Blocks.SMOKER, Blocks.LECTERN);
        BlockState bed = Blocks.BED.red().defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH);
        for (int i = 0; i < sites.size(); i++) {
            int x = -14 + 3 * i;
            this.place(this.at(x, 0, 8), bed.setValue(BlockStateProperties.BED_PART, BedPart.FOOT));
            this.place(this.at(x, 0, 9), bed.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
            this.place(this.at(x, 0, 5), sites.get(i).defaultBlockState());
            this.spawn(EntityTypes.VILLAGER, this.at(x + 1, 0, 6));
        }
        this.place(this.at(-8, 0, 12), Blocks.BELL.defaultBlockState());
    }

    private void spawn(EntityType<?> type, BlockPos pos) {
        check(type.spawn(this.level, pos, EntitySpawnReason.SPAWN_ITEM_USE) != null,
                "could not spawn " + type + " at " + pos);
    }

    int index() {
        return this.index;
    }

    BlockPos centre() {
        return this.centre;
    }

    /** Samples the clock lamp; called once per tick on the server thread, only while its chunk is loaded. */
    void sample() {
        int chunkX = SectionPos.blockToSectionCoord(this.clockLamp.getX());
        int chunkZ = SectionPos.blockToSectionCoord(this.clockLamp.getZ());
        if (this.level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) {
            return;
        }

        boolean isLit = this.level.getBlockState(this.clockLamp).getValue(RedstoneLampBlock.LIT);
        if (isLit != this.isLampLit) {
            this.isLampLit = isLit;
            this.redstoneToggles++;
        }
    }

    /** Times the slow clock's first lamp changed state; proves the redstone kept running. */
    long redstoneToggles() {
        return this.redstoneToggles;
    }

    /** Items currently in the furnace output chests (cumulative smelting; the inputs last for hours). */
    int smelted() {
        int items = 0;
        for (BlockPos pos : this.outputChests) {
            if (this.level.getBlockEntity(pos) instanceof Container chest) {
                for (ItemStack stack : chest) {
                    items += stack.getCount();
                }
            }
        }
        return items;
    }
}
