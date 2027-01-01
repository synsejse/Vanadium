package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The large edits of {@link Survival}: again and again a {@code /fill} from the console turns a box into glass of
 * another colour, and then a primed TNT blows a hole into it. Only one of either is ever under way. The box stands on
 * obsidian, and glass drops nothing, so neither craters nor items pile up. Server thread.
 */
final class Quarry {
    /** In blocks. More than 1,024 in all, which v3 doesn't fill in one piece. */
    private static final int SIDE = 16;
    private static final int HEIGHT = 5;

    private static final List<Block> COLOURS = List.of(Blocks.STAINED_GLASS.red(), Blocks.STAINED_GLASS.blue());

    /** From one fill to the next, which comes later if the explosion does. */
    private static final long CYCLE_NANOS = TimeUnit.SECONDS.toNanos(6);

    private enum Phase {
        RESTING, FILLING, BURNING
    }

    private final DedicatedServer server;
    private final ServerLevel level;
    private final Site site;

    private Phase phase = Phase.RESTING;
    private long fillStart;
    private int fills;

    /** There while {@link Phase#BURNING}. */
    private @Nullable PrimedTnt tnt;

    /** Whether what is under way began during the measured time, to which the rest belongs. */
    private boolean measuring;
    private boolean isFillMeasured;
    private boolean isBlastMeasured;
    private int fillsOffered;
    private int fillsCompleted;
    private int blastsOffered;
    private int blastsCompleted;
    private long blocksBlasted;
    private final Distribution fillTimes = new Distribution();

    /** @param corner the north-west one, above the ground */
    Quarry(DedicatedServer server, ServerLevel level, BlockPos corner) {
        this.server = server;
        this.level = level;
        this.site = new Site(level, corner, SIDE, SIDE);
    }

    Site site() {
        return this.site;
    }

    void build() {
        for (int x = 0; x < SIDE; x++) {
            for (int z = 0; z < SIDE; z++) {
                this.site.place(x, 0, z, Blocks.OBSIDIAN.defaultBlockState());
            }
        }
    }

    void begin() {
        this.measuring = true;
    }

    void endTick(long now) {
        switch (this.phase) {
            case RESTING -> {
                if (this.fills == 0 || now - this.fillStart >= CYCLE_NANOS) {
                    this.fill(now);
                }
            }
            case FILLING -> {
                if (this.count(this.colour()) == SIDE * SIDE * HEIGHT) {
                    this.endFill(now);
                }
            }
            case BURNING -> {
                // The block below it goes with any explosion.
                if (Objects.requireNonNull(this.tnt).isRemoved()
                        && this.site.state(SIDE / 2, HEIGHT, SIDE / 2).isAir()) {
                    this.endBlast();
                }
            }
        }
    }

    private Block colour() {
        return COLOURS.get(this.fills % COLOURS.size());
    }

    private void fill(long now) {
        this.fills++;
        BlockPos from = this.site.at(0, 1, 0);
        BlockPos to = this.site.at(SIDE - 1, HEIGHT, SIDE - 1);
        String command = "fill " + coordinates(from) + " " + coordinates(to) + " "
                + BuiltInRegistries.BLOCK.getKey(this.colour());
        this.server.handleConsoleInput(command, this.server.createCommandSourceStack());
        this.fillStart = now;
        this.isFillMeasured = this.measuring;
        this.fillsOffered += this.measuring ? 1 : 0;
        this.phase = Phase.FILLING;
    }

    private static String coordinates(BlockPos pos) {
        return pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }

    /** Blocks of the box. */
    private int count(Block block) {
        int count = 0;
        for (BlockPos pos : BlockPos.betweenClosed(this.site.at(0, 1, 0), this.site.at(SIDE - 1, HEIGHT, SIDE - 1))) {
            count += this.level.getBlockState(pos).is(block) ? 1 : 0;
        }
        return count;
    }

    private void endFill(long now) {
        if (this.isFillMeasured) {
            this.fillsCompleted++;
            this.fillTimes.add(now - this.fillStart);
        }

        BlockPos top = this.site.at(SIDE / 2, HEIGHT + 1, SIDE / 2);
        PrimedTnt primed = new PrimedTnt(this.level, top.getX() + 0.5, top.getY(), top.getZ() + 0.5, null);
        check(this.level.addFreshEntity(primed), "the TNT was not added");
        this.tnt = primed;
        this.isBlastMeasured = this.measuring;
        this.blastsOffered += this.measuring ? 1 : 0;
        this.phase = Phase.BURNING;
    }

    private void endBlast() {
        this.tnt = null;
        if (this.isBlastMeasured) {
            this.blastsCompleted++;
            this.blocksBlasted += this.count(Blocks.AIR);
        }
        this.phase = Phase.RESTING;
    }

    /** What was offered last may still be under way. */
    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("blocksPerFill", SIDE * SIDE * HEIGHT);
        json.addProperty("fillsOffered", this.fillsOffered);
        json.addProperty("fillsCompleted", this.fillsCompleted);
        json.add("fillTime", this.fillTimes.millis());
        json.addProperty("explosionsOffered", this.blastsOffered);
        json.addProperty("explosionsCompleted", this.blastsCompleted);
        json.addProperty("blocksBlasted", this.blocksBlasted);
        return json;
    }

    void checkWorked() {
        check(this.fillsCompleted > 0, "no fill was completed");
        check(this.blastsCompleted > 0, "no TNT exploded");
    }
}
