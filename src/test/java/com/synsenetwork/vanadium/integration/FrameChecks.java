package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * One frame ticks every level, one step after the other: what a step does in any of the three dimensions comes before
 * the next step in all of them. In each a scheduled block tick, a block event, a crowd of pigs and a burning furnace
 * get their turn.
 */
final class FrameChecks {
    private static final ChunkPos CHUNK = new ChunkPos(200, 200);
    private static final int FLOOR = 80;
    private static final BlockPos FURNACE = CHUNK.getBlockAt(2, FLOOR, 2);
    private static final BlockPos SAND = CHUNK.getBlockAt(8, FLOOR + 6, 8);
    private static final int FUEL = 4;
    private static final int PIGS = 6;

    /** What this check sees of a frame, in vanilla's order. */
    private enum Step { START, SCHEDULED_TICK, BLOCK_EVENT, ENTITY, BLOCK_ENTITY, END }

    /** A step that one of the levels took, and in which server tick. */
    private record Seen(int tick, Step step) {
    }

    /** One of the levels, and what ticks there. */
    private record Fixture(ServerLevel level, List<Pig> pigs, Ticker ticker) {
    }

    /** Tells when it ticks. */
    private final class Probe extends Pig {
        Probe(ServerLevel level) {
            super(EntityTypes.PIG, level);
        }

        @Override
        public void tick() {
            FrameChecks.this.note(Step.ENTITY);
            super.tick();
        }
    }

    /** Tells when it gets a block event. */
    private final class Furnace extends FurnaceBlockEntity {
        Furnace(ServerLevel level) {
            super(FURNACE, level.getBlockState(FURNACE));
        }

        @Override
        public boolean triggerEvent(int id, int parameter) {
            FrameChecks.this.note(Step.BLOCK_EVENT);
            return true;
        }
    }

    /** Tells when it ticks. */
    private final class Ticker implements TickingBlockEntity {
        private boolean removed;

        @Override
        public void tick() {
            FrameChecks.this.note(Step.BLOCK_ENTITY);
        }

        @Override
        public boolean isRemoved() {
            return this.removed;
        }

        @Override
        public BlockPos getPos() {
            return FURNACE;
        }

        @Override
        public String getType() {
            return "vanadium:frame_check";
        }
    }

    private final MinecraftServer server;
    private final Interactions interactions = LiveServer.vanadium().interactions();
    private final List<Fixture> fixtures = new ArrayList<>();

    /** In the order they happened. */
    private final List<Seen> order = Collections.synchronizedList(new ArrayList<>());
    private boolean isRecording;

    /** When the recording began. */
    private long unprotected;

    FrameChecks(MinecraftServer server) {
        this.server = server;
    }

    void schedule(TickedChecks checks) {
        ServerTickEvents.START_LEVEL_TICK.register(_ -> this.note(Step.START));
        ServerTickEvents.END_LEVEL_TICK.register(_ -> this.note(Step.END));
        // The sand's tick makes it fall.
        ServerEntityEvents.ENTITY_LOAD.register((entity, _) -> {
            if (entity instanceof FallingBlockEntity) {
                this.note(Step.SCHEDULED_TICK);
            }
        });

        checks.then("force a chunk in every dimension", () -> {
            for (ResourceKey<Level> key : List.of(Level.OVERWORLD, Level.NETHER, Level.END)) {
                ServerLevel level = Objects.requireNonNull(this.server.getLevel(key), () -> "missing level " + key);
                level.setChunkForced(CHUNK.x(), CHUNK.z(), true);
                level.getChunk(CHUNK.x(), CHUNK.z());
                this.fixtures.add(new Fixture(level, new ArrayList<>(), new Ticker()));
            }
        });

        checks.awaitAsync("the chunks to tick entities", 100, () ->
                this.fixtures.stream().allMatch(fixture -> fixture.level.isPositionEntityTicking(FURNACE)));

        checks.then("place pigs, a furnace, falling sand and a ticker in each", () -> {
            this.unprotected = this.interactions.unprotectedWrites();
            for (Fixture fixture : this.fixtures) {
                this.fill(fixture);
            }
            this.isRecording = true;
        });

        checks.await("every pig to tick ten times", 25, () -> this.fixtures.stream().allMatch(fixture ->
                fixture.pigs.stream().allMatch(pig -> pig.tickCount >= 10)));

        checks.then("check what ticked, and in which order", () -> {
            this.isRecording = false;
            try {
                this.checkOrder();
            } finally {
                this.clear();
            }
        });
    }

    /** Any thread. */
    private void note(Step step) {
        if (this.isRecording) {
            this.order.add(new Seen(this.server.getTickCount(), step));
        }
    }

    private void fill(Fixture fixture) {
        ServerLevel level = fixture.level;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                BlockPos column = CHUNK.getBlockAt(x, FLOOR, z);
                level.setBlock(column.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                for (int y = 0; y <= 8; y++) {
                    level.setBlock(column.above(y), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            }
        }

        level.setBlock(FURNACE, Blocks.FURNACE.defaultBlockState(), Block.UPDATE_ALL);
        Furnace furnace = new Furnace(level);
        level.setBlockEntity(furnace);
        furnace.setItem(0, new ItemStack(Items.RAW_IRON, 4));
        furnace.setItem(1, new ItemStack(Items.COAL, FUEL));
        level.blockEvent(FURNACE, Blocks.FURNACE, 0, 0);
        // Placing it schedules the block tick that makes it fall.
        level.setBlock(SAND, Blocks.SAND.defaultBlockState(), Block.UPDATE_ALL);

        for (int i = 0; i < PIGS; i++) {
            Probe pig = new Probe(level);
            pig.setPos(FURNACE.getX() + 2.5 + i % 3, FLOOR, FURNACE.getZ() + 2.5 + i / 3);
            check(level.addFreshEntity(pig), "could not spawn a pig in " + level.dimension().identifier());
            fixture.pigs.add(pig);
        }
        level.addBlockEntityTicker(fixture.ticker);
    }

    private void checkOrder() {
        check(this.interactions.unprotectedWrites() == this.unprotected, "an interaction ran unprotected");
        for (Fixture fixture : this.fixtures) {
            Identifier name = fixture.level.dimension().identifier();
            FurnaceBlockEntity furnace =
                    Objects.requireNonNull((FurnaceBlockEntity) fixture.level.getBlockEntity(FURNACE));
            check(furnace.getItem(1).getCount() < FUEL, name + ": the furnace burned nothing");
            check(fixture.level.getBlockState(SAND).isAir(), name + ": the sand did not fall");
        }

        Collection<List<Step>> ticks = this.stepsByTick();
        for (List<Step> steps : ticks) {
            check(steps.equals(steps.stream().sorted().toList()), "a level went ahead of the others: " + steps);
        }
        for (Step step : Step.values()) {
            check(ticks.stream().anyMatch(steps -> steps.contains(step)), "no " + step + " was seen");
        }
        long full = ticks.stream().filter(steps ->
                Collections.frequency(steps, Step.BLOCK_ENTITY) == this.fixtures.size()).count();
        check(full >= 5, "only " + full + " ticks reached every level");
        System.out.println("FRAME_CHECKS_PASSED levels=" + this.fixtures.size() + " ticks=" + full);
    }

    private Collection<List<Step>> stepsByTick() {
        Map<Integer, List<Step>> ticks = new LinkedHashMap<>();
        synchronized (this.order) {
            for (Seen seen : this.order) {
                ticks.computeIfAbsent(seen.tick, _ -> new ArrayList<>()).add(seen.step);
            }
        }
        return ticks.values();
    }

    private void clear() {
        for (Fixture fixture : this.fixtures) {
            for (Pig pig : fixture.pigs) {
                pig.discard();
            }
            fixture.ticker.removed = true;
            fixture.level.setBlock(FURNACE, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            fixture.level.setChunkForced(CHUNK.x(), CHUNK.z(), false);
        }
        this.order.clear();
    }
}
