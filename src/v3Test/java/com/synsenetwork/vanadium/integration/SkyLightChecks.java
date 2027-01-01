package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.light.LightEngineAccess;
import com.synsenetwork.vanadium.light.LightProgress;
import com.synsenetwork.vanadium.light.LightTurns;
import com.synsenetwork.vanadium.light.VanillaLightWork;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A room of stone across a chunk's edge gets dark in turns, and holes in its roof and its wall let the sky in and out
 * again, on both sides of the edge and in what is saved.
 *
 * <p>As in {@link LightChecks}, it is far from everyone, and the light is compared to that of a new engine of
 * Minecraft's, here that of blocks and of the sky.
 */
final class SkyLightChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** The roof above the lowest air, in the floor's section, so that no section becomes empty or ceases to be. */
    private static final int ROOF_HEIGHT = 5;

    /** From the middle of the room to its walls. */
    private static final int WALL_DISTANCE = 3;

    /** How many blocks the room is made of: its five layers of walls and the roof. */
    private static final int ROOM_BLOCKS = 5 * 24 + 49;

    /** Above the floor: in a section of its own that is empty. */
    private static final int LONE_HEIGHT = 40;

    private static final ChunkPos FAR = new ChunkPos(-200, 300);

    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** Of full chunks around the middle one. One more than the light of a block in that needs, for its neighbours. */
    private static final int TICKET_RADIUS = 3;

    /** Without effects on the blocks around it or on what was there. */
    private static final int PLACE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState LANTERN = Blocks.LANTERN.defaultBlockState();

    private static final Duration LOADING_LIMIT = Duration.ofSeconds(60);
    private static final Duration LIGHT_LIMIT = Duration.ofSeconds(30);

    private final ServerLevel level;
    private final LightTurns turns;
    private final VanillaLightWork vanillaWork;

    /** In the middle of the room, in the lowest air. At the western edge of the middle chunk. */
    private final BlockPos middle;

    /** In the roof above the middle. */
    private final BlockPos roofHole;

    /** In the western wall, which is in the chunk beside the middle one. */
    private final BlockPos wallHole;
    private final BlockPos lone;

    /** The full chunks around {@link #FAR} that haven't been unloaded since they were last asked for. */
    private final Set<LevelChunk> farChunks = new HashSet<>();

    /** Before the latest changes. */
    private LightProgress before;

    SkyLightChecks(MinecraftServer server) {
        this.level = server.overworld();
        LightEngineAccess engine = (LightEngineAccess) this.level.getChunkSource().getLightEngine();
        this.turns = Objects.requireNonNull(engine.vanadium$lightTurns(), "the Overworld has no turns for its light");
        this.vanillaWork = engine.vanadium$work();
        this.before = this.turns.progress();
        this.middle = new BlockPos(FAR.getMinBlockX(), this.level.getMinY() + GROUND_LAYERS,
                FAR.getMinBlockZ() + 8);
        this.roofHole = this.middle.above(ROOF_HEIGHT);
        this.wallHole = this.middle.west(WALL_DISTANCE);
        this.lone = this.middle.above(LONE_HEIGHT);

        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) -> this.farChunks.remove(chunk));
    }

    void schedule(TickedChecks checks) {
        this.scheduleLoad(checks, "sky light: load chunks far from everyone");
        this.scheduleTurns(checks);
        this.scheduleEmptySection(checks);
        this.scheduleSaves(checks);
    }

    /** Each part ends with the right light and, by the counters, only with what workers have solved. */
    private void scheduleTurns(TickedChecks checks) {
        this.scheduleChange(checks, "sky light: build a room across a chunk's edge", this::buildRoom);
        checks.then("sky light: turns have left the room dark", () -> {
            this.checkSolvedByTurns(ROOM_BLOCKS);
            this.checkSky(0, 0);
        });

        this.scheduleChange(checks, "sky light: open the roof", () -> this.place(this.roofHole, STONE, AIR));
        checks.then("sky light: turns have lit the room on both sides of the edge", () -> {
            this.checkSolvedByTurns(1);
            this.checkSky(15, 14);
        });

        this.scheduleChange(checks, "sky light: close the roof", () -> this.place(this.roofHole, AIR, STONE));
        checks.then("sky light: turns have left none of it", () -> {
            this.checkSolvedByTurns(1);
            this.checkSky(0, 0);
        });

        this.scheduleChange(checks, "sky light: a hole in the wall", () -> this.place(this.wallHole, STONE, AIR));
        checks.then("sky light: turns have let the light in from the side and over the edge", () -> {
            this.checkSolvedByTurns(1);
            this.checkSky(11, 12);
        });

        // Both kinds of light change at once: the lantern's gets out where that of the sky got in.
        this.scheduleChange(checks, "sky light: a lantern in place of a wall", () -> {
            this.place(this.wallHole, AIR, STONE);
            this.place(this.wallHole.above(), STONE, LANTERN);
        });
        checks.then("sky light: turns have changed both kinds of light", () -> {
            this.checkSolvedByTurns(2);
            check(this.level.getBrightness(LightLayer.BLOCK, this.wallHole.above().west())
                    == LANTERN.getLightEmission() - 1, "the lantern doesn't shine out of the room");
        });
        this.scheduleChange(checks, "sky light: the wall again", () ->
                this.place(this.wallHole.above(), LANTERN, STONE));

        // The first change can be solved already when the second comes, or else they are solved as one.
        checks.then("sky light: open the roof once more", () -> {
            this.before = this.turns.progress();
            this.place(this.roofHole, STONE, AIR);
        });
        this.scheduleSettled(checks, "sky light: close it at once", () -> this.place(this.roofHole, AIR, STONE));
        checks.then("sky light: turns have left the room dark again", () -> {
            this.checkSolvedByTurns(1);
            this.checkSky(0, 0);
        });
    }

    /**
     * The first block of an empty section and the last one change where Minecraft stores light. Usually its engine is
     * still busy with that when the turns look, and gets the block back.
     */
    private void scheduleEmptySection(TickedChecks checks) {
        this.scheduleChange(checks, "sky light: a block in an empty section", () ->
                this.place(this.lone, AIR, STONE));
        this.scheduleChange(checks, "sky light: take it away", () -> this.place(this.lone, STONE, AIR));
    }

    /** Both ways a stale save would show: a dark room under a hole, and light under a closed roof. */
    private void scheduleSaves(TickedChecks checks) {
        this.scheduleReload(checks, "sky light: open the roof and unload the chunks at once", () ->
                this.place(this.roofHole, STONE, AIR));
        checks.then("sky light: the light was saved on both sides", () -> this.checkReloaded(AIR, 15, 14));

        this.scheduleReload(checks, "sky light: close the roof and unload the chunks at once", () ->
                this.place(this.roofHole, AIR, STONE));
        checks.then("sky light: the dark was saved on both sides", () -> this.checkReloaded(STONE, 0, 0));

        this.scheduleChange(checks, "sky light: open the roof to save it later", () ->
                this.place(this.roofHole, STONE, AIR));
        this.scheduleReload(checks, "sky light: unload what turns have solved", () -> {
        });
        checks.then("sky light: what turns have solved was saved", () -> this.checkReloaded(AIR, 15, 14));

        checks.then("sky light: remove the tickets", () ->
                this.level.getChunkSource().removeTicketWithRadius(TICKET, FAR, TICKET_RADIUS));
        checks.await("sky light: the chunks are unloaded", LOADING_LIMIT, this.farChunks::isEmpty);
    }

    private void scheduleLoad(TickedChecks checks, String label) {
        checks.then(label, () -> this.level.getChunkSource().addTicketWithRadius(TICKET, FAR, TICKET_RADIUS));
        checks.await(label + ", until they are lit", LOADING_LIMIT, this::areLit);
        checks.then(label + ", and remember them", () -> ChunkPos.rangeClosed(FAR, TICKET_RADIUS).forEach(pos ->
                this.farChunks.add(this.chunk(pos))));
    }

    /** Changes blocks at the end of one tick, and waits until the level shows the light that they should have. */
    private void scheduleChange(TickedChecks checks, String label, Runnable change) {
        this.scheduleSettled(checks, label, () -> {
            this.before = this.turns.progress();
            change.run();
        });
    }

    private void scheduleSettled(TickedChecks checks, String label, Runnable change) {
        checks.then(label, change);
        checks.await(label + ", until its light is right", LIGHT_LIMIT, () ->
                this.turns.isIdle() && this.isLightRight());
    }

    /** @param change in the tick that also takes the chunks' tickets */
    private void scheduleReload(TickedChecks checks, String label, Runnable change) {
        checks.then(label, () -> {
            change.run();
            this.level.getChunkSource().removeTicketWithRadius(TICKET, FAR, TICKET_RADIUS);
        });
        checks.await(label + ", until all chunks are gone", LOADING_LIMIT, this.farChunks::isEmpty);
        this.scheduleLoad(checks, label + " and load it");
    }

    private void buildRoom() {
        for (int x = -WALL_DISTANCE; x <= WALL_DISTANCE; x++) {
            for (int z = -WALL_DISTANCE; z <= WALL_DISTANCE; z++) {
                boolean isWall = Math.abs(x) == WALL_DISTANCE || Math.abs(z) == WALL_DISTANCE;
                for (int y = isWall ? 0 : ROOF_HEIGHT; y <= ROOF_HEIGHT; y++) {
                    this.place(this.middle.offset(x, y, z), AIR, STONE);
                }
            }
        }
    }

    private void place(BlockPos pos, BlockState expected, BlockState state) {
        check(this.level.getBlockState(pos) == expected, () -> "there is no " + expected + " at " + pos);
        check(this.level.setBlock(pos, state, PLACE_FLAGS), () -> "nothing was placed at " + pos);
    }

    /** @param changes at least this many since {@link #before} */
    private void checkSolvedByTurns(int changes) {
        LightProgress now = this.turns.progress();
        check(now.givenBack() == this.before.givenBack(), () -> "Minecraft had to light a wall: " + now);
        check(now.installed() >= this.before.installed() + changes && now.solvedSky() > this.before.solvedSky(),
                () -> "turns should have lit " + changes + " blocks more than in " + this.before + ", not " + now);
    }

    /**
     * @param inMiddle   the light on the floor in the middle of the room
     * @param beyondEdge the light beside that, in the other chunk
     */
    private void checkSky(int inMiddle, int beyondEdge) {
        int middle = this.level.getBrightness(LightLayer.SKY, this.middle);
        int beyond = this.level.getBrightness(LightLayer.SKY, this.middle.west());
        check(middle == inMiddle && beyond == beyondEdge, () -> "the sky lights the room with " + middle + " and "
                + beyond + " beyond the edge instead of " + inMiddle + " and " + beyondEdge);
    }

    private void checkReloaded(BlockState inRoof, int inMiddle, int beyondEdge) {
        check(this.level.getBlockState(this.roofHole) == inRoof, "the change of the roof was not saved");
        this.checkSky(inMiddle, beyondEdge);
        check(this.isLightRight(), "the chunks came back with wrong light");
    }

    private LevelChunk chunk(ChunkPos pos) {
        return Objects.requireNonNull(this.level.getChunkSource().getChunkNow(pos.x(), pos.z()),
                "a chunk is gone in spite of its ticket");
    }

    /** Whether all chunks that have a ticket are full, have had their light and leave Minecraft's engine nothing. */
    private boolean areLit() {
        boolean areFull = ChunkPos.rangeClosed(FAR, TICKET_RADIUS).allMatch(pos -> {
            LevelChunk chunk = this.level.getChunkSource().getChunkNow(pos.x(), pos.z());
            return chunk != null && chunk.isLightCorrect();
        });
        return areFull && this.vanillaWork.isSettled(
                ChunkPos.rangeClosed(FAR, TICKET_RADIUS).mapToLong(ChunkPos::pack).toArray());
    }

    /** Compares the light of the middle chunk and its neighbours to what a new engine makes of the blocks. */
    private boolean isLightRight() {
        LevelLightEngine expected = this.lightFromNothing();
        LevelLightEngine actual = this.level.getChunkSource().getLightEngine();
        return ChunkPos.rangeClosed(FAR, 1).allMatch(chunk -> {
            for (int y = actual.getMinLightSection(); y < actual.getMaxLightSection(); y++) {
                SectionPos section = SectionPos.of(chunk, y);
                for (LightLayer layer : LightLayer.values()) {
                    if (!isSame(expected.getLayerListener(layer), actual.getLayerListener(layer), section)) {
                        return false;
                    }
                }
            }
            return true;
        });
    }

    private LevelLightEngine lightFromNothing() {
        ServerChunkCache source = this.level.getChunkSource();
        LevelLightEngine engine = new LevelLightEngine(new LightChunkGetter() {
            @Override
            public @Nullable LightChunk getChunkForLighting(int x, int z) {
                return source.getChunkForLighting(x, z);
            }

            @Override
            public BlockGetter getLevel() {
                return SkyLightChecks.this.level;
            }
        }, true, true);

        List<ChunkPos> chunks = ChunkPos.rangeClosed(FAR, 2).toList();
        for (ChunkPos pos : chunks) {
            LevelChunk chunk = this.chunk(pos);
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length; i++) {
                if (!sections[i].hasOnlyAir()) {
                    engine.updateSectionStatus(SectionPos.of(pos, chunk.getSectionYFromSectionIndex(i)), false);
                }
            }
        }
        chunks.forEach(engine::propagateLightSources);
        engine.runLightUpdates();
        return engine;
    }

    /** Where neither stores light there is no block near, and both make the same of what is above. */
    private static boolean isSame(LayerLightEventListener one, LayerLightEventListener other, SectionPos section) {
        if (one.getDataLayerData(section) == null && other.getDataLayerData(section) == null) {
            return true;
        }

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int y = section.minBlockY(); y <= section.maxBlockY(); y++) {
            for (int z = section.minBlockZ(); z <= section.maxBlockZ(); z++) {
                for (int x = section.minBlockX(); x <= section.maxBlockX(); x++) {
                    pos.set(x, y, z);
                    if (one.getLightValue(pos) != other.getLightValue(pos)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
