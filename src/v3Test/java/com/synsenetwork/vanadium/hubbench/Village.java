package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The quiet part of {@link Survival}: a fenced yard where villagers have beds and job sites around a field, and a
 * kitchen behind it whose furnaces are fed and emptied by hoppers. Server thread.
 */
final class Village {
    /** The yard's sides, in blocks, with the fence. */
    private static final int YARD = 19;

    /** Rows of blocks for the kitchen, north of the yard. */
    private static final int KITCHEN_DEPTH = 4;

    /** The field's side and its first block. One water source in its middle reaches all of it. */
    private static final int FIELD = 9;
    private static final int FIELD_START = 2;

    /** The z of the job sites and of the beds' feet, and the distance between villagers along x. */
    private static final int JOB_ROW = KITCHEN_DEPTH + 13;
    private static final int BED_ROW = KITCHEN_DEPTH + 15;
    private static final int HOUSE_DISTANCE = 4;

    private static final int FURNACES = 8;

    /** From one look at the crops and the villagers to the next. */
    private static final int LOOK_TICKS = 20;

    /** What was there instead of a crop. */
    private static final int GONE = -1;

    /** A place for a crop. */
    private static final class Plot {
        private final BlockPos pos;
        private final Block crop;
        private int age;

        private Plot(BlockPos pos, Block crop, int age) {
            this.pos = pos;
            this.crop = crop;
            this.age = age;
        }

        private BlockState state() {
            return this.crop.defaultBlockState().setValue(CropBlock.AGE, this.age);
        }
    }

    private final ServerLevel level;
    private final Site site;
    private final List<Plot> plots = new ArrayList<>();
    private final List<Villager> villagers = new ArrayList<>();

    /** Where each villager was at the last look. */
    private final List<Vec3> places = new ArrayList<>();
    private int ticksToLook = LOOK_TICKS;

    /** Since {@link #begin}. */
    private long growth;
    private long harvest;
    private double blocksWalked;
    private int cookedBefore;

    /** @param corner the north-west one, above the ground */
    Village(ServerLevel level, BlockPos corner) {
        this.level = level;
        this.site = new Site(level, corner, YARD, KITCHEN_DEPTH + YARD);
    }

    Site site() {
        return this.site;
    }

    void build() {
        for (int i = 0; i < YARD; i++) {
            for (int side : new int[]{0, YARD - 1}) {
                this.site.placeConnected(i, 0, KITCHEN_DEPTH + side, Blocks.OAK_FENCE.defaultBlockState());
                this.site.placeConnected(side, 0, KITCHEN_DEPTH + i, Blocks.OAK_FENCE.defaultBlockState());
            }
        }
        for (int i = 0; i < FURNACES; i++) {
            this.buildFurnace(1 + 2 * i);
        }
        this.buildField();
        this.buildHouses();
    }

    /** Input chest, hopper, furnace, hopper and output chest from top to bottom, with the fuel behind the furnace. */
    private void buildFurnace(int x) {
        BlockState chest = Blocks.CHEST.defaultBlockState();
        BlockState hopper = Blocks.HOPPER.defaultBlockState();
        this.site.place(x, 0, 1, chest);
        this.site.place(x, 1, 1, hopper.setValue(HopperBlock.FACING, Direction.DOWN));
        this.site.place(x, 2, 1,
                Blocks.FURNACE.defaultBlockState().setValue(AbstractFurnaceBlock.FACING, Direction.SOUTH));
        this.site.place(x, 3, 1, hopper.setValue(HopperBlock.FACING, Direction.DOWN));
        this.site.place(x, 4, 1, chest);
        this.site.place(x, 2, 0, hopper.setValue(HopperBlock.FACING, Direction.SOUTH));
        this.site.place(x, 3, 0, chest);

        this.site.fillContainer(x, 4, 1, Items.BEEF);
        this.site.fillContainer(x, 3, 0, Items.COAL);
    }

    /** In rows of two crops, which grow faster than a field of one. */
    private void buildField() {
        int middle = FIELD / 2;
        for (int dx = 0; dx < FIELD; dx++) {
            for (int dz = 0; dz < FIELD; dz++) {
                int x = FIELD_START + dx;
                int z = KITCHEN_DEPTH + FIELD_START + dz;
                if (dx == middle && dz == middle) {
                    this.site.place(x, -1, z, Blocks.WATER.defaultBlockState());
                    continue;
                }

                Block crop = dz % 2 == 0 ? Blocks.WHEAT : Blocks.CARROTS;
                Plot plot = new Plot(this.site.at(x, 0, z), crop, (dx * 3 + dz * 2) % CropBlock.MAX_AGE);
                this.plots.add(plot);
                this.plant(plot);
            }
        }
    }

    private void plant(Plot plot) {
        if (!this.level.getBlockState(plot.pos.below()).is(Blocks.FARMLAND)) {
            this.level.setBlockAndUpdate(plot.pos.below(), Blocks.FARMLAND.defaultBlockState()
                    .setValue(FarmlandBlock.MOISTURE, FarmlandBlock.MAX_MOISTURE));
        }
        this.level.setBlockAndUpdate(plot.pos, plot.state());
    }

    private void buildHouses() {
        List<Block> jobSites = List.of(Blocks.COMPOSTER, Blocks.BARREL, Blocks.SMOKER, Blocks.LECTERN);
        BlockState bed = Blocks.BED.red().defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH);
        for (int i = 0; i < jobSites.size(); i++) {
            int x = 2 + HOUSE_DISTANCE * i;
            this.site.place(x, 0, BED_ROW, bed.setValue(BlockStateProperties.BED_PART, BedPart.FOOT));
            this.site.place(x, 0, BED_ROW + 1, bed.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
            this.site.place(x, 0, JOB_ROW, jobSites.get(i).defaultBlockState());

            Villager villager = this.site.createMob(EntityTypes.VILLAGER, x + 2, JOB_ROW);
            check(this.level.addFreshEntity(villager), "a villager was not added");
            this.villagers.add(villager);
            this.places.add(villager.position());
        }
        this.site.place(FIELD_START + FIELD + 3, 0, KITCHEN_DEPTH + FIELD_START, Blocks.BELL.defaultBlockState());
    }

    void begin() {
        this.look();
        this.growth = 0;
        this.harvest = 0;
        this.blocksWalked = 0;
        this.cookedBefore = this.cooked();
    }

    void endTick() {
        this.ticksToLook--;
        if (this.ticksToLook == 0) {
            this.ticksToLook = LOOK_TICKS;
            this.look();
        }
    }

    /** Also plants again what is ripe or gone, so the field never stops growing. */
    private void look() {
        for (Plot plot : this.plots) {
            BlockState state = this.level.getBlockState(plot.pos);
            int age = state.is(plot.crop) ? state.getValue(CropBlock.AGE) : GONE;
            this.growth += Math.max(0, age - plot.age);
            plot.age = age;
            if (age == GONE || age == CropBlock.MAX_AGE) {
                this.harvest++;
                plot.age = 0;
                this.plant(plot);
            }
        }
        for (int i = 0; i < this.villagers.size(); i++) {
            Vec3 place = this.villagers.get(i).position();
            this.blocksWalked += place.subtract(this.places.get(i)).horizontalDistance();
            this.places.set(i, place);
        }
    }

    /** What has arrived in the output chests, which have room for hours. */
    private int cooked() {
        int cooked = 0;
        for (int i = 0; i < FURNACES; i++) {
            cooked += this.site.container(1 + 2 * i, 0, 1).countItem(Items.COOKED_BEEF);
        }
        return cooked;
    }

    JsonObject report() {
        this.look();
        JsonObject json = new JsonObject();
        json.addProperty("villagers", this.villagers.stream().filter(Villager::isAlive).count());
        json.addProperty("villagersWithJob", this.villagers.stream()
                .filter(villager -> !villager.getVillagerData().profession().is(VillagerProfession.NONE)).count());
        json.addProperty("blocksWalkedByVillagers", Math.round(this.blocksWalked * 10) / 10.0);
        json.addProperty("cropStagesGrown", this.growth);
        json.addProperty("cropsReplanted", this.harvest);
        json.addProperty("furnaces", FURNACES);
        json.addProperty("itemsCooked", this.cooked() - this.cookedBefore);
        return json;
    }

    void checkWorked(JsonObject report) {
        check(report.get("blocksWalkedByVillagers").getAsDouble() > 0, "no villager walked");
        check(report.get("cropStagesGrown").getAsLong() > 0, "no crop grew");
        check(report.get("itemsCooked").getAsInt() > 0, "no furnace cooked anything");
    }
}
