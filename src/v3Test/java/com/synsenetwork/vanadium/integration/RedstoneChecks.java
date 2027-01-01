package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.redstone.RedstoneProgress;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.ticks.SavedTick;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Dust whose power turns have solved, across the border of two chunks at negative coordinates: a line from a lever to a
 * repeater, with a lamp and an observer on its way, and a square beside it, whose wires form loops. Both follow their
 * sources, also in a frozen game, and the counts of the level show that turns did it. Steps run at the end of a tick,
 * so an update that one makes is always still waiting when the step ends.
 *
 * <p>Another line is alone in a chunk whose neighbours are missing. It waits for them while the server goes on, and
 * the chunk is unloaded and loaded again with its power, once also with an update that an earlier save had left.
 */
final class RedstoneChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    private static final ChunkPos WEST = new ChunkPos(-14, -12);
    private static final ChunkPos EAST = new ChunkPos(WEST.x() + 1, WEST.z());

    /** In blocks along x, from the first block of {@link #EAST}. */
    private static final int LINE_START = -10;
    private static final int LINE_LENGTH = 14;
    private static final int LAMP_AT = 3;
    private static final int OBSERVER_AT = 6;

    /** The wire right behind the border, without which the line ends there. */
    private static final int CUT_AT = -LINE_START;

    private static final int SQUARE_START = -2;
    private static final int SQUARE_SIDE = 5;

    /** In blocks along z, from the first block of the chunks. */
    private static final int LINE_ROW = 4;
    private static final int SQUARE_ROW = 8;

    /** Away from every other chunk of the fixture, so that nothing around it is loaded. */
    private static final ChunkPos REMOTE = new ChunkPos(-300, 120);

    /** Loads only the chunk itself. Nothing in it ticks. */
    private static final TicketType REMOTE_TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** In blocks within the chunk. Far enough from its edges that building doesn't load another one. */
    private static final int REMOTE_START = 3;
    private static final int REMOTE_LENGTH = 9;
    private static final int REMOTE_ROW = 8;

    private static final int FULL_POWER = 15;
    private static final int STALE_POWER = 9;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Requested terrain stays for fifteen seconds after it was last needed. */
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(90);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final BlockPos corner;

    /** From the lever to the repeater. */
    private final List<BlockPos> line = new ArrayList<>();
    private final BlockPos lever;
    private final BlockPos repeater;
    private final BlockPos lamp;
    private final BlockPos observer;

    /** The wires of the square, with the power that they get from {@link #squareSource}. */
    private final Map<BlockPos, Integer> square = new HashMap<>();
    private final BlockPos squareSource;

    private final List<BlockPos> remoteLine = new ArrayList<>();
    private final BlockPos remoteSource;

    /** Whether the remote chunk was saved and let go since it was last asked for. */
    private boolean remoteUnloaded;

    /** The remote chunk as it is in the save. */
    private CompletableFuture<Optional<CompoundTag>> remoteSave = CompletableFuture.completedFuture(Optional.empty());

    /** What has to go in the end, in the order of placing. */
    private final List<BlockPos> placed = new ArrayList<>();

    /** From before the current part. */
    private RedstoneProgress before;
    private long frozenAt;
    private boolean observerFired;

    RedstoneChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.corner = EAST.getBlockAt(0, this.level.getMinY() + GROUND_LAYERS + 1, 0);
        for (int i = 0; i < LINE_LENGTH; i++) {
            this.line.add(this.corner.offset(LINE_START + i, 0, LINE_ROW));
        }
        this.lever = this.line.getFirst().west();
        this.repeater = this.line.getLast().east();
        this.lamp = this.line.get(LAMP_AT).below();
        this.observer = this.line.get(OBSERVER_AT).north();

        int middle = SQUARE_SIDE / 2;
        for (int x = 0; x < SQUARE_SIDE; x++) {
            for (int z = 0; z < SQUARE_SIDE; z++) {
                this.square.put(this.corner.offset(SQUARE_START + x, 0, SQUARE_ROW + z),
                        FULL_POWER - x - Math.abs(z - middle));
            }
        }
        this.squareSource = this.corner.offset(SQUARE_START - 1, 0, SQUARE_ROW + middle);
        for (int i = 0; i < REMOTE_LENGTH; i++) {
            this.remoteLine.add(REMOTE.getBlockAt(REMOTE_START + i, this.corner.getY(), REMOTE_ROW));
        }
        this.remoteSource = this.remoteLine.getFirst().west();
        this.before = this.progress();
    }

    void schedule(TickedChecks checks) {
        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) ->
                this.remoteUnloaded |= chunk.getLevel() == this.level && chunk.getPos().equals(REMOTE));
        checks.then("redstone: load two chunks", () -> this.setForced(true));
        checks.await("redstone: the chunks tick", LIMIT, () ->
                this.level.isPositionTickingWithEntitiesLoaded(WEST.pack())
                        && this.level.isPositionTickingWithEntitiesLoaded(EAST.pack()));
        checks.then("redstone: build a line and a square", this::build);

        checks.then("redstone: switch both on, which waits for turns", () -> {
            this.before = this.progress();
            this.switchSources();
            check(this.power(this.line.getFirst()) == 0, "dust changed without a turn");
            // What has not had its turn yet must come back after a crash.
            this.checkSaved(this.line.getFirst(), true);
        });
        checks.await("redstone: the line, the square and the blocks around them are on", LIMIT, () -> {
            this.observerFired |= this.level.getBlockState(this.observer).getValue(ObserverBlock.POWERED);
            return this.isLineOn(LINE_LENGTH) && this.isSquare(true) && this.isLit() && this.observerFired
                    && this.level.getBlockState(this.repeater).getValue(RepeaterBlock.POWERED);
        });
        checks.then("redstone: turns did it", () -> {
            this.checkSolvedByTurns();
            this.checkSaved(this.line.getFirst(), false);
        });

        this.scheduleFrozen(checks);
        this.scheduleCut(checks);
        this.scheduleMissingTerrain(checks);
        this.scheduleReload(checks);
        this.scheduleSaved(checks);
        checks.then("redstone: clear the chunks and let them go", () -> {
            for (BlockPos pos : this.placed.reversed()) {
                this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            this.setForced(false);
        });
    }

    /** As in vanilla, dust doesn't care about a frozen game, but a repeater does. The square must not stay on. */
    private void scheduleFrozen(TickedChecks checks) {
        checks.then("redstone: switch both off in a frozen game", () -> {
            this.server.tickRateManager().setFrozen(true);
            this.before = this.progress();
            this.frozenAt = this.level.getGameTime();
            this.switchSources();
        });
        checks.await("redstone: all dust is off", LIMIT, () -> {
            check(this.level.getGameTime() == this.frozenAt, "the game time went on while the game was frozen");
            check(this.level.getBlockState(this.repeater).getValue(RepeaterBlock.POWERED),
                    "the repeater ticked while the game was frozen");
            return this.isLineOn(0) && this.isSquare(false);
        });
        checks.then("redstone: turns did that, too", () -> {
            this.checkSolvedByTurns();
            this.server.tickRateManager().setFrozen(false);
        });
        checks.await("redstone: the repeater and the lamp are off", LIMIT, () ->
                !this.isLit() && !this.level.getBlockState(this.repeater).getValue(RepeaterBlock.POWERED));
    }

    private void scheduleCut(TickedChecks checks) {
        checks.then("redstone: switch the line on again", this::pullLever);
        checks.await("redstone: the line is on again", LIMIT, () -> this.isLineOn(LINE_LENGTH));
        checks.then("redstone: remove a wire at the border", () ->
                this.level.setBlockAndUpdate(this.line.get(CUT_AT), Blocks.AIR.defaultBlockState()));
        checks.await("redstone: only the near part of the line is on", LIMIT, () -> this.isLineOn(CUT_AT));
        checks.then("redstone: close the line", () ->
                this.level.setBlockAndUpdate(this.line.get(CUT_AT), Blocks.REDSTONE_WIRE.defaultBlockState()));
        checks.await("redstone: the whole line is on", LIMIT, () -> this.isLineOn(LINE_LENGTH));
        checks.then("redstone: switch the line off", this::pullLever);
        checks.await("redstone: the line is off", LIMIT, () -> this.isLineOn(0));
    }

    /** Its neighbours are missing, so the dust has to wait for them, and the server must not. */
    private void scheduleMissingTerrain(TickedChecks checks) {
        checks.then("redstone: ask for a chunk alone", this::loadRemote);
        checks.await("redstone: it is there", LIMIT, () -> this.isLoaded(REMOTE));
        checks.then("redstone: power a line in it", () -> {
            check(!this.isRemoteSurrounded(), "the chunks around it are there already");
            this.before = this.progress();
            for (BlockPos pos : this.remoteLine) {
                this.level.setBlockAndUpdate(pos.below(), Blocks.STONE.defaultBlockState());
                this.level.setBlockAndUpdate(pos, Blocks.REDSTONE_WIRE.defaultBlockState());
            }
            this.level.setBlockAndUpdate(this.remoteSource, Blocks.REDSTONE_BLOCK.defaultBlockState());
            check(!this.isRemoteSurrounded(), "the server thread loaded the chunks around it");
            check(this.power(this.remoteLine.getFirst()) == 0, "dust changed without a turn");
        });
        checks.await("redstone: the line waits for them and then is on", LIMIT, () -> this.isRemoteLine(FULL_POWER));
        checks.then("redstone: that was no work of Minecraft's", () -> {
            RedstoneProgress now = this.progress();
            check(now.waited() > this.before.waited(), () -> "no wire waited for terrain: " + now);
            check(now.installedFromTurns() > this.before.installedFromTurns()
                    && now.handedBack() == this.before.handedBack(), () -> "no turn solved the line: " + now);
            check(this.isRemoteSurrounded(), "the line changed before the chunks around it were there");
        });
    }

    /** The source goes in the same moment as the chunk's ticket. */
    private void scheduleReload(TickedChecks checks) {
        checks.then("redstone: cut the line off and let its chunk go", () -> {
            this.level.setBlockAndUpdate(this.remoteSource, Blocks.AIR.defaultBlockState());
            check(this.power(this.remoteLine.getFirst()) == FULL_POWER, "dust changed without a turn");
            this.releaseRemote();
        });
        this.awaitCleanSave(checks);
        checks.then("redstone: load it again", this::loadRemote);
        checks.await("redstone: it is back", LIMIT, () -> this.isLoaded(REMOTE));
        checks.then("redstone: the line was saved without power", () ->
                check(this.isRemoteLine(0), "power that was out of date was saved"));
    }

    /** As after a crash right behind a save: the wire's power is wrong, and its tick says so. */
    private void scheduleSaved(TickedChecks checks) {
        BlockPos wire = this.remoteLine.getFirst();
        checks.then("redstone: save an update that isn't done", () -> {
            this.level.setBlock(wire, this.level.getBlockState(wire).setValue(RedstoneWireBlock.POWER, STALE_POWER),
                    Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
            this.level.scheduleTick(wire, Blocks.REDSTONE_WIRE, 1);
            check(this.power(wire) == STALE_POWER, "the wire has no wrong power");
            this.checkSaved(wire, true);
            this.releaseRemote();
        });
        checks.await("redstone: its chunk is unloaded", UNLOAD_LIMIT, () -> this.remoteUnloaded);
        checks.then("redstone: load that", this::loadRemote);
        checks.await("redstone: the update goes on", LIMIT, () -> this.isLoaded(REMOTE) && this.isRemoteLine(0));
        checks.then("redstone: clear the chunk and let it go", () -> {
            this.checkSaved(wire, false);
            for (BlockPos pos : this.remoteLine) {
                this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                this.level.setBlockAndUpdate(pos.below(), Blocks.AIR.defaultBlockState());
            }
            this.releaseRemote();
        });
        this.awaitCleanSave(checks);
    }

    /** What Minecraft finds without Vanadium must have no tick of dust. */
    private void awaitCleanSave(TickedChecks checks) {
        checks.await("redstone: the chunk is unloaded", UNLOAD_LIMIT, () -> this.remoteUnloaded);
        checks.then("redstone: read its save", () ->
                this.remoteSave = this.level.getChunkSource().chunkMap.read(REMOTE));
        checks.await("redstone: its save is read", LIMIT, () -> this.remoteSave.isDone());
        checks.then("redstone: no update is left in it", () -> {
            CompoundTag save = this.remoteSave.join().orElseThrow();
            ListTag ticks = save.getListOrEmpty("block_ticks");
            check(save.contains("block_ticks"), "the save has no list of ticks");
            for (int i = 0; i < ticks.size(); i++) {
                check(!ticks.getCompoundOrEmpty(i).getStringOr("i", "").equals("minecraft:redstone_wire"),
                        () -> "the save has a tick of dust: " + ticks);
            }
        });
    }

    private void loadRemote() {
        this.remoteUnloaded = false;
        this.level.getChunkSource().addTicketWithRadius(REMOTE_TICKET, REMOTE, 0);
    }

    private void releaseRemote() {
        this.level.getChunkSource().removeTicketWithRadius(REMOTE_TICKET, REMOTE, 0);
    }

    private boolean isLoaded(ChunkPos chunk) {
        return this.level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null;
    }

    private boolean isRemoteSurrounded() {
        return this.isLoaded(new ChunkPos(REMOTE.x() - 1, REMOTE.z()))
                && this.isLoaded(new ChunkPos(REMOTE.x() + 1, REMOTE.z()))
                && this.isLoaded(new ChunkPos(REMOTE.x(), REMOTE.z() - 1))
                && this.isLoaded(new ChunkPos(REMOTE.x(), REMOTE.z() + 1));
    }

    /** Whether the wires have the power of a line whose first one has this. */
    private boolean isRemoteLine(int firstPower) {
        for (int i = 0; i < REMOTE_LENGTH; i++) {
            if (this.power(this.remoteLine.get(i)) != Math.max(0, firstPower - i)) {
                return false;
            }
        }
        return true;
    }

    private void build() {
        for (BlockPos pos : this.line) {
            this.placeGround(pos);
        }
        this.placeGround(this.lever);
        this.placeGround(this.repeater);
        this.place(this.lamp, Blocks.REDSTONE_LAMP.defaultBlockState());
        for (BlockPos pos : this.square.keySet()) {
            this.placeGround(pos);
        }

        this.place(this.lever, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR));
        this.place(this.repeater,
                Blocks.REPEATER.defaultBlockState().setValue(RepeaterBlock.FACING, Direction.WEST));
        for (BlockPos pos : this.line) {
            this.place(pos, Blocks.REDSTONE_WIRE.defaultBlockState());
        }
        for (BlockPos pos : this.square.keySet()) {
            this.place(pos, Blocks.REDSTONE_WIRE.defaultBlockState());
        }
        this.place(this.observer, Blocks.OBSERVER.defaultBlockState().setValue(ObserverBlock.FACING, Direction.SOUTH));
        this.place(this.squareSource, Blocks.STONE.defaultBlockState());
    }

    private void placeGround(BlockPos above) {
        this.place(above.below(), Blocks.STONE.defaultBlockState());
    }

    private void place(BlockPos pos, BlockState state) {
        check(this.level.setBlockAndUpdate(pos, state), () -> "nothing was placed at " + pos);
        this.placed.add(pos);
    }

    /** Not setChunkForced, which waits for the chunk. */
    private void setForced(boolean forced) {
        this.level.getChunkSource().updateChunkForced(WEST, forced);
        this.level.getChunkSource().updateChunkForced(EAST, forced);
    }

    private void switchSources() {
        this.pullLever();
        boolean isOn = this.level.getBlockState(this.squareSource).is(Blocks.REDSTONE_BLOCK);
        this.level.setBlockAndUpdate(this.squareSource,
                (isOn ? Blocks.STONE : Blocks.REDSTONE_BLOCK).defaultBlockState());
    }

    private void pullLever() {
        ((LeverBlock) Blocks.LEVER).pull(this.level.getBlockState(this.lever), this.level, this.lever, null);
    }

    private RedstoneProgress progress() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").redstone().progress();
    }

    private void checkSolvedByTurns() {
        RedstoneProgress now = this.progress();
        check(now.installedFromTurns() - this.before.installedFromTurns() >= 2,
                () -> "the line and the square did not each get a turn's solution: " + now);
        check(now.solvedByHost() == this.before.solvedByHost() && now.handedBack() == this.before.handedBack(),
                () -> "the server thread did some of it: " + now);
    }

    /** Whether Minecraft would write a tick for the wire. */
    private void checkSaved(BlockPos wire, boolean expected) {
        ChunkPos chunk = ChunkPos.containing(wire);
        boolean saved = false;
        for (SavedTick<Block> tick : this.level.getChunk(chunk.x(), chunk.z())
                .getTicksForSerialization(this.level.getGameTime()).blocks()) {
            saved |= tick.type() == Blocks.REDSTONE_WIRE && tick.pos().equals(wire);
        }
        check(saved == expected, "a wire " + (expected ? "that waits is not saved" : "that is done is saved")
                + " as a scheduled tick");
    }

    private int power(BlockPos wire) {
        return this.level.getBlockState(wire).getValueOrElse(RedstoneWireBlock.POWER, 0);
    }

    /** Whether so many wires from the lever on have their power, and the others none. */
    private boolean isLineOn(int length) {
        for (int i = 0; i < LINE_LENGTH; i++) {
            if (this.power(this.line.get(i)) != (i < length ? FULL_POWER - i : 0)) {
                return false;
            }
        }
        return true;
    }

    private boolean isSquare(boolean on) {
        for (Map.Entry<BlockPos, Integer> wire : this.square.entrySet()) {
            if (this.power(wire.getKey()) != (on ? wire.getValue() : 0)) {
                return false;
            }
        }
        return true;
    }

    private boolean isLit() {
        return this.level.getBlockState(this.lamp).getValue(RedstoneLampBlock.LIT);
    }
}
