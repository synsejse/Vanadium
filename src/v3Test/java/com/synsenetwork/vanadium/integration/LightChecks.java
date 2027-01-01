package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.light.LightEngineAccess;
import com.synsenetwork.vanadium.light.LightProgress;
import com.synsenetwork.vanadium.light.LightTurns;
import com.synsenetwork.vanadium.light.VanillaLightWork;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Lanterns at the edge of a chunk get their light from turns and lose it again, in the chunks on both sides. The level
 * shows it, the chunks are saved with it, and a player at the edge of the view is sent it.
 *
 * <p>The light is compared to that of a new engine of Minecraft's, which lights the same blocks from nothing. Most of
 * it happens far from everyone, where nothing else gives Minecraft's engine work, so each change has to be solved by
 * turns and not only to be right.
 */
final class LightChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** From the floor, in its section, so that no section becomes empty or ceases to be. The next is one above. */
    private static final int LAMP_HEIGHT = 11;

    private static final ChunkPos FAR = new ChunkPos(-200, -300);

    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** Of full chunks around the middle one. One more than the light of a block in that needs, for its neighbours. */
    private static final int TICKET_RADIUS = 3;

    /** More than the view distance, in chunks. */
    private static final int MAX_VIEW = 16;

    /** Without effects on the blocks around it or on what was there. */
    private static final int PLACE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState LANTERN = Blocks.LANTERN.defaultBlockState();
    private static final BlockState SOUL_LANTERN = Blocks.SOUL_LANTERN.defaultBlockState();
    private static final int FULL_LIGHT = 15;

    private static final Duration LOADING_LIMIT = Duration.ofSeconds(60);
    private static final Duration LIGHT_LIMIT = Duration.ofSeconds(30);

    private static final String TAP = "vanadium_light_checks";

    /** Sees what is sent to a player, and keeps the latest light of one block. On the connection's event loop. */
    private static final class LightTap extends ChannelOutboundHandlerAdapter {
        private final BlockPos block;
        private final int minLightSection;

        /** Negative before the first. Read by the server thread. */
        private volatile int level = -1;

        private LightTap(BlockPos block, int minLightSection) {
            this.block = block;
            this.minLightSection = minLightSection;
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
            if (message instanceof ClientboundLightUpdatePacket packet
                    && ChunkPos.containing(this.block).equals(new ChunkPos(packet.x(), packet.z()))) {
                this.note(packet.lightData());
            }
            super.write(context, message, promise);
        }

        private void note(ClientboundLightUpdatePacketData light) {
            int index = SectionPos.blockToSectionCoord(this.block.getY()) - this.minLightSection;
            if (light.emptyBlockYMask().get(index)) {
                this.level = 0;
            } else if (light.blockYMask().get(index)) {
                // The packet has the sections of its mask one after the other.
                DataLayer section = new DataLayer(
                        light.blockUpdates().get(light.blockYMask().get(0, index).cardinality()));
                this.level = section.get(this.block.getX() & SectionPos.SECTION_MASK,
                        this.block.getY() & SectionPos.SECTION_MASK, this.block.getZ() & SectionPos.SECTION_MASK);
            }
        }
    }

    private final ServerLevel level;
    private final LightTurns turns;
    private final VanillaLightWork vanillaWork;
    private final int lampY;

    /** At the western edge of the middle chunk, and in the chunk beside it. */
    private final BlockPos lamp;
    private final BlockPos otherLamp;

    /** Shines into the compared chunks, but has chunks near it that aren't loaded. */
    private final BlockPos outerLamp;

    /** The full chunks around {@link #FAR} that haven't been unloaded since they were last asked for. */
    private final Set<LevelChunk> farChunks = new HashSet<>();

    /** Before the latest changes. */
    private LightProgress before;

    /** From {@link #watchPlayer} on. */
    private ChunkPos viewed;
    private BlockPos viewedLamp;
    private LightTap tap;
    private Channel tapped;

    /** @param server with a player in the Overworld by the time that the steps run */
    LightChecks(MinecraftServer server) {
        this.level = server.overworld();
        LightEngineAccess engine = (LightEngineAccess) this.level.getChunkSource().getLightEngine();
        this.turns = Objects.requireNonNull(engine.vanadium$lightTurns(), "the Overworld has no turns for its light");
        this.vanillaWork = engine.vanadium$work();
        this.before = this.turns.progress();
        this.lampY = this.level.getMinY() + GROUND_LAYERS + LAMP_HEIGHT;
        this.lamp = new BlockPos(FAR.getMinBlockX(), this.lampY, FAR.getMinBlockZ() + 8);
        this.otherLamp = this.lamp.west(3);
        this.outerLamp = this.lamp.east(2 * SectionPos.SECTION_SIZE);

        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) -> this.farChunks.remove(chunk));
    }

    void schedule(TickedChecks checks) {
        this.scheduleLoad(checks, "light: load chunks far from everyone");
        this.scheduleTurns(checks);
        this.scheduleGiveBack(checks);
        this.scheduleSaves(checks);
        this.schedulePlayer(checks);
    }

    /** Each part ends with the right light and, by the counters, only with what workers have solved. */
    private void scheduleTurns(TickedChecks checks) {
        this.scheduleChange(checks, "light: a lantern on both sides of a chunk's edge", () -> {
            this.place(this.lamp, AIR, LANTERN);
            this.place(this.otherLamp, AIR, SOUL_LANTERN);
        });
        checks.then("light: turns have lit both lanterns", () -> {
            this.checkSolvedByTurns(2);
            check(this.blockLight(this.lamp) == FULL_LIGHT && this.blockLight(this.lamp.west()) == FULL_LIGHT - 1,
                    "the lantern doesn't shine across the edge");
        });

        this.scheduleChange(checks, "light: take one away", () -> this.place(this.lamp, LANTERN, AIR));
        checks.then("light: turns have left only the other's light", () -> {
            this.checkSolvedByTurns(1);
            check(this.blockLight(this.lamp) == SOUL_LANTERN.getLightEmission() - 3, "light of the lantern is left");
        });

        // The first change can be solved already when the second comes, or else they are solved as one.
        checks.then("light: change one lantern", () -> {
            this.before = this.turns.progress();
            this.place(this.otherLamp, SOUL_LANTERN, LANTERN);
        });
        this.scheduleSettled(checks, "light: change it again at once", () ->
                this.place(this.otherLamp, LANTERN, AIR));
        checks.then("light: turns have left none", () -> {
            this.checkSolvedByTurns(1);
            check(this.blockLight(this.otherLamp) == 0, "light is left where no lantern is");
        });
    }

    /** What turns can't solve gets its light all the same, also where both engines have work at once. */
    private void scheduleGiveBack(TickedChecks checks) {
        BlockState stone = Blocks.STONE.defaultBlockState();
        this.scheduleChange(checks, "light: a lantern near chunks that aren't loaded", () ->
                this.place(this.outerLamp, AIR, LANTERN));
        checks.then("light: Minecraft has lit the lantern", () -> {
            check(this.turns.progress().givenBack() == this.before.givenBack() + 1, "the lantern was not given back");
            check(this.blockLight(this.outerLamp.west()) == FULL_LIGHT - 1, "the lantern has no light");
        });
        this.scheduleChange(checks, "light: take it away again", () -> this.place(this.outerLamp, LANTERN, AIR));

        // Stone is for Minecraft's engine. Usually the lantern is then as well, unless the engine is done very soon.
        this.scheduleChange(checks, "light: a lantern and a stone beside it", () -> {
            this.place(this.lamp, AIR, LANTERN);
            this.place(this.lamp.west(), AIR, stone);
        });
        this.scheduleChange(checks, "light: take both away", () -> {
            this.place(this.lamp.west(), stone, AIR);
            this.place(this.lamp, LANTERN, AIR);
        });
    }

    /** Both ways a stale save would show: light without a lantern, and a lantern without light beyond the edge. */
    private void scheduleSaves(TickedChecks checks) {
        this.scheduleChange(checks, "light: a lantern to save", () -> this.place(this.lamp, AIR, LANTERN));
        this.scheduleReload(checks, "light: take it away and unload the chunks at once", () ->
                this.place(this.lamp, LANTERN, AIR));
        checks.then("light: none of it was saved", () -> this.checkReloaded(AIR, 0));

        this.scheduleChange(checks, "light: a lantern to save with its light", () ->
                this.place(this.lamp, AIR, LANTERN));
        this.scheduleReload(checks, "light: unload it", () -> {
        });
        checks.then("light: it was saved on both sides", () -> this.checkReloaded(LANTERN, FULL_LIGHT - 1));

        this.scheduleChange(checks, "light: take the last lantern away", () -> this.place(this.lamp, LANTERN, AIR));
        checks.then("light: remove the tickets", () ->
                this.level.getChunkSource().removeTicketWithRadius(TICKET, FAR, TICKET_RADIUS));
        checks.await("light: the chunks are unloaded", LOADING_LIMIT, this.farChunks::isEmpty);
    }

    /**
     * Minecraft sends light only to players for whom the chunk is at the edge of their view: the others' clients
     * compute it from the blocks.
     */
    private void schedulePlayer(TickedChecks checks) {
        checks.await("light: find the edge of a player's view", LOADING_LIMIT, this::watchPlayer);
        checks.await("light: the chunks there are lit", LOADING_LIMIT, () -> this.areLit(this.viewed));
        checks.await("light: nothing is left to do", LIGHT_LIMIT, this.turns::isIdle);
        checks.then("light: a lantern near the edge of the view", () -> this.place(this.viewedLamp, AIR, LANTERN));
        checks.await("light: the player is sent its light", LIGHT_LIMIT, () -> this.tap.level == FULL_LIGHT - 1);
        checks.then("light: take it away", () -> this.place(this.viewedLamp, LANTERN, AIR));
        checks.await("light: the player is sent the dark", LIGHT_LIMIT, () -> this.tap.level == 0);
        checks.then("light: leave the player alone", () -> {
            this.tapped.pipeline().remove(TAP);
            this.level.getChunkSource().removeTicketWithRadius(TICKET, this.viewed, TICKET_RADIUS);
        });
    }

    private void scheduleLoad(TickedChecks checks, String label) {
        checks.then(label, () -> this.level.getChunkSource().addTicketWithRadius(TICKET, FAR, TICKET_RADIUS));
        checks.await(label + ", until they are lit", LOADING_LIMIT, () -> this.areLit(FAR));
        checks.then(label + ", and remember them", () -> ChunkPos.rangeClosed(FAR, TICKET_RADIUS).forEach(pos ->
                this.farChunks.add(Objects.requireNonNull(this.level.getChunkSource().getChunkNow(pos.x(), pos.z()),
                        "a chunk is gone in spite of its ticket"))));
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

    /** @param changes at least this many since {@link #before} */
    private void checkSolvedByTurns(int changes) {
        LightProgress now = this.turns.progress();
        check(now.givenBack() == this.before.givenBack(), () -> "Minecraft had to light a lantern: " + now);
        check(now.installed() >= this.before.installed() + changes && now.solved() > this.before.solved(),
                () -> "turns should have lit " + changes + " blocks more than in " + this.before + ", not " + now);
    }

    private void checkReloaded(BlockState expected, int beyondEdge) {
        check(this.level.getBlockState(this.lamp) == expected, "the change of the lantern was not saved");
        check(this.blockLight(this.lamp.west()) == beyondEdge, () -> "beyond the edge the light is "
                + this.blockLight(this.lamp.west()) + " instead of " + beyondEdge);
        check(this.isLightRight(), "the chunks came back with wrong light");
    }

    private void place(BlockPos pos, BlockState expected, BlockState state) {
        check(this.level.getBlockState(pos) == expected, () -> "there is no " + expected + " at " + pos);
        check(this.level.setBlock(pos, state, PLACE_FLAGS), () -> "nothing was placed at " + pos);
    }

    private int blockLight(BlockPos pos) {
        return this.level.getBrightness(LightLayer.BLOCK, pos);
    }

    /**
     * Whether all chunks that have a ticket are full, have had their light and leave Minecraft's engine nothing to do.
     * Those whose neighbours are all full also have to tick: before that no change of theirs is sent.
     */
    private boolean areLit(ChunkPos middle) {
        ServerChunkCache source = this.level.getChunkSource();
        boolean areFull = ChunkPos.rangeClosed(middle, TICKET_RADIUS).allMatch(pos -> {
            LevelChunk chunk = source.getChunkNow(pos.x(), pos.z());
            return chunk != null && chunk.isLightCorrect();
        });
        boolean areTicking = ChunkPos.rangeClosed(middle, TICKET_RADIUS - 1).allMatch(pos -> {
            ChunkHolder holder = source.chunkMap.getUpdatingChunkIfPresent(pos.pack());
            return holder != null && holder.getTickingChunk() != null;
        });
        return areFull && areTicking && this.vanillaWork.isSettled(
                ChunkPos.rangeClosed(middle, TICKET_RADIUS).mapToLong(ChunkPos::pack).toArray());
    }

    /** Compares the block light of the middle chunk and its neighbours to what a new engine makes of the blocks. */
    private boolean isLightRight() {
        LevelLightEngine expected = this.lightFromNothing();
        LevelLightEngine actual = this.level.getChunkSource().getLightEngine();
        return ChunkPos.rangeClosed(FAR, 1).allMatch(chunk -> {
            for (int y = actual.getMinLightSection(); y < actual.getMaxLightSection(); y++) {
                SectionPos section = SectionPos.of(chunk, y);
                if (!isSame(expected.getLayerListener(LightLayer.BLOCK).getDataLayerData(section),
                        actual.getLayerListener(LightLayer.BLOCK).getDataLayerData(section))) {
                    return false;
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
                return LightChecks.this.level;
            }
        }, true, false);

        List<ChunkPos> chunks = ChunkPos.rangeClosed(FAR, 2).toList();
        for (ChunkPos pos : chunks) {
            LevelChunk chunk = Objects.requireNonNull(source.getChunkNow(pos.x(), pos.z()), "a chunk is gone");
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

    /** Where there is none, it is dark. */
    private static boolean isSame(@Nullable DataLayer one, @Nullable DataLayer other) {
        if (one == null && other == null) {
            return true;
        }
        DataLayer first = one == null ? new DataLayer() : one;
        DataLayer second = other == null ? new DataLayer() : other;
        for (int i = 0; i < SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE * SectionPos.SECTION_SIZE; i++) {
            if (first.get(i & 15, i >> 8, i >> 4 & 15) != second.get(i & 15, i >> 8, i >> 4 & 15)) {
                return false;
            }
        }
        return true;
    }

    /** Finds the western edge of a player's view and keeps the chunks there loaded. False if there is none yet. */
    private boolean watchPlayer() {
        for (ServerPlayer player : this.level.players()) {
            ChunkPos at = player.chunkPosition();
            for (int x = at.x(); x > at.x() - MAX_VIEW; x--) {
                ChunkPos edge = new ChunkPos(x, at.z());
                if (this.level.getChunkSource().chunkMap.getPlayers(edge, true).contains(player)) {
                    this.viewed = new ChunkPos(x + 1, at.z());
                    this.viewedLamp = new BlockPos(this.viewed.getMinBlockX(), this.lampY,
                            this.viewed.getMinBlockZ() + 8);
                    this.tap(player);
                    this.level.getChunkSource().addTicketWithRadius(TICKET, this.viewed, TICKET_RADIUS);
                    return true;
                }
            }
        }
        return false;
    }

    private void tap(ServerPlayer player) {
        Connection connection = Reflection.get(
                Reflection.field(ServerCommonPacketListenerImpl.class, "connection"), player.connection);
        this.tapped = ((ConnectionChannelAccessor) connection).vanadium$channel();
        this.tap = new LightTap(this.viewedLamp.west(),
                this.level.getChunkSource().getLightEngine().getMinLightSection());
        this.tapped.pipeline().addLast(TAP, this.tap);
    }
}
