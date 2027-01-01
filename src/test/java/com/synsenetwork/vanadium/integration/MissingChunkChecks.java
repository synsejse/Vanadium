package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.LoadedChunkCache;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.stage.BlockEntityStage;
import com.synsenetwork.vanadium.stage.ChunkStage;
import com.synsenetwork.vanadium.stage.ScheduledTickStage;
import com.synsenetwork.vanadium.tick.TaskPace;
import com.synsenetwork.vanadium.tick.TickAttempt;
import com.synsenetwork.vanadium.tick.WorkerPool;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.TripWireHookBlock;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What needs a chunk that is not loaded ends there and starts over once it has come, on a worker as on the server
 * thread: nobody waits for it ({@link TickAttempt}).
 */
final class MissingChunkChecks {
    private static final Field BLOCK_EVENTS = Reflection.field(ServerLevel.class, "blockEvents");

    private static final Method ENQUEUE_SPAWNING = Reflection.method(ChunkStage.class, "enqueueSpawning",
            LevelChunk.class, List.class, NaturalSpawner.SpawnState.class);

    private static final Method LOAD_MISSING_STARTS = Reflection.method(ChunkStage.class, "loadMissingStarts");

    private static final Field CONNECTION_TICKS =
            Reflection.field(ServerGamePacketListenerImpl.class, "tickCount");

    private static final long LOADING_SECONDS = 30;

    /** Three chunks in a row. The lines of blocks run from the middle one, which is loaded first, into the others. */
    private static final ChunkPos BEHIND = new ChunkPos(2699, 2700);
    private static final ChunkPos NEAR = new ChunkPos(2700, 2700);
    private static final ChunkPos FAR = new ChunkPos(2701, 2700);

    /** The last block of the redstone line in the near chunk. */
    private static final BlockPos EDGE = new BlockPos(NEAR.getMaxBlockX(), 200, NEAR.getMinBlockZ() + 8);
    private static final List<BlockPos> LINE = row(EDGE.west(3), 6);
    private static final BlockPos LAMP = EDGE.east(3);

    private static final BlockPos NEAR_HOOK = EDGE.offset(-2, 0, 3);
    private static final List<BlockPos> TRIPWIRE = row(NEAR_HOOK.east(), 4);
    private static final BlockPos FAR_HOOK = EDGE.offset(3, 0, 3);

    private static final BlockPos FIRST_COMMAND = new BlockPos(NEAR.getMinBlockX(), 200, NEAR.getMinBlockZ() + 8);
    private static final BlockPos NEXT_COMMAND = FIRST_COMMAND.west();

    /** No block may update its neighbours: that would keep the chunks loaded for a while. */
    private static final int WITHOUT_UPDATES =
            Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ON_PLACE;

    /** Looks at a block far away in the ticks of whoever holds it. */
    private static final class Look {
        private final BlockPos far;
        private int begun;
        private int finished;

        Look(ChunkPos far) {
            this.far = far.getWorldPosition();
        }

        void in(Level level) {
            this.begun++;
            level.getBlockState(this.far);
            this.finished++;
        }
    }

    /** Ticks in the entity wave. */
    private static final class Watcher extends ArmorStand {
        private final Look look;

        Watcher(ServerLevel level, Vec3 at, Look look) {
            super(level, at.x, at.y, at.z);
            this.look = look;
        }

        @Override
        public void tick() {
            this.look.in(this.level());
        }
    }

    /** Ticks on the server thread, before the wave. */
    private static final class SerialWatcher extends EndCrystal {
        private final Look look;

        SerialWatcher(ServerLevel level, Vec3 at, Look look) {
            super(level, at.x, at.y, at.z);
            this.look = look;
        }

        @Override
        public void tick() {
            this.look.in(this.level());
        }
    }

    /** Looks after their own tick. */
    private static final class WatchingPlayer extends ServerPlayer {
        /** Null until they shall look. */
        private @Nullable Look look;

        WatchingPlayer(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        @Override
        public void doTick() {
            super.doTick();
            if (this.look != null) {
                this.look.in(this.level());
            }
        }
    }

    private final ServerLevel level;
    private final LoadedChunkCache chunks;
    private TestPlayer client;

    /** One for each of the three that watch. */
    private final List<Look> looks = new ArrayList<>();
    private Watcher watcher;
    private SerialWatcher serial;

    /** The ticks of the player's connection when the three began to look. */
    private int connectionTicks;

    /** Ticks since then. */
    private int waited;

    MissingChunkChecks(ServerLevel level) {
        this.level = level;
        check(level.getChunkSource() instanceof LoadedChunkCache, "the loaded-chunk cache was not installed");
        this.chunks = (LoadedChunkCache) level.getChunkSource();
    }

    void run() {
        try (WorkerPool pool = new WorkerPool(1)) {
            this.checkLookups(pool);
            this.checkStructures(pool);
            this.checkSpawning(pool);
        }
        this.checkScheduledTick();
        this.checkBlockEvent();
        this.checkBlockEntities();
        this.checkCommand();
    }

    /** One chunk that nobody loads, and one that is on its way but which only the server thread can finish. */
    private void checkLookups(WorkerPool pool) {
        ChunkPos scheduled = this.untracked(3001, -3001);
        ChunkPos unknown = this.untracked(3100, -3001);
        this.chunks.addTicketAndLoadWithRadius(TicketType.PLAYER_LOADING, scheduled, 0);
        check(this.chunks.hasChunk(scheduled.x(), scheduled.z()), "chunk " + scheduled + " is not on its way");
        TickAttempt.inFrame(() -> check(!this.chunks.hasChunk(scheduled.x(), scheduled.z()),
                "a level's tick would wait for chunk " + scheduled));

        AtomicInteger ended = new AtomicInteger();
        for (ChunkPos pos : List.of(scheduled, unknown)) {
            inWave(pool, () -> {
                check(!this.chunks.hasChunk(pos.x(), pos.z()), "chunk " + pos + " counts as loaded");
                check(this.chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null,
                        "chunk " + pos + " was found");
                if (!attempt(() -> this.chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, true))) {
                    ended.incrementAndGet();
                }
                Throwable failure = this.failureOfLoading(pos);
                check(failure instanceof IllegalStateException,
                        "what is no attempt got " + failure + " for chunk " + pos);
            });
            this.awaitChunk(pos, ChunkStatus.FULL);
            inWave(pool, () -> check(attempt(() -> check(this.chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, true)
                    == this.chunks.getChunkNow(pos.x(), pos.z()), "the attempt got another chunk " + pos)),
                    "chunk " + pos + " is still missing"));
            check(!this.level.shouldTickBlocksAt(pos.pack()),
                    "machines run in chunk " + pos + ", which was only looked at");
        }
        check(ended.get() == 4, ended + " of 4 attempts ended");
        this.chunks.removeTicketWithRadius(TicketType.PLAYER_LOADING, scheduled, 0);
    }

    /** What asking for the chunk throws outside an attempt, null if the chunk is there. */
    private @Nullable Throwable failureOfLoading(ChunkPos pos) {
        try {
            this.chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, true);
            return null;
        } catch (Throwable e) {
            return e;
        }
    }

    /** The predicate of an advancement asks for a structure whose start is not loaded. */
    private void checkStructures(WorkerPool pool) {
        ChunkPos start = this.untracked(40_100, 40_100);
        inWave(pool, () -> check(attempt(() -> this.level.structureManager().fillStartsForStructure(this.mineshaft(),
                LongSet.of(start.pack()), found -> {
                    throw new AssertionError("found " + found);
                })), "a search for a structure ended"));
        this.awaitChunk(start, ChunkStatus.STRUCTURE_STARTS);
    }

    /**
     * What spawns in a chunk depends on the structures that reach into it: nothing does until their starts are there.
     */
    private void checkSpawning(WorkerPool pool) {
        ChunkPos start = this.untracked(40_000, 40_000);
        LevelChunk chunk = new LevelChunk(this.level, new ChunkPos(-100_000, 7));
        chunk.addReferenceForStructure(this.mineshaft(), start.pack());
        VanadiumServer vanadium = LiveServer.vanadium();
        // A stage of its own: the level's has its own chunks to spawn in.
        ChunkStage stage = new ChunkStage(this.chunks, this.level, vanadium.frame(), vanadium.scheduler());
        AtomicInteger attempts = new AtomicInteger();
        Runnable task = Reflection.call(ENQUEUE_SPAWNING, stage, chunk, List.of(MobCategory.MONSTER),
                this.countingAttempts(attempts));

        inWave(pool, task);
        check(attempts.get() == 0, attempts + " attempts to spawn with a structure start missing");

        Reflection.call(LOAD_MISSING_STARTS, stage);
        this.awaitChunk(start, ChunkStatus.STRUCTURE_STARTS);
        inWave(pool, task);
        check(attempts.get() == 2, attempts + " of 2 attempts to spawn once the structure start was there");
    }

    /** Lets nothing spawn, and counts the attempts: each asks first whether there is room for more mobs. */
    private NaturalSpawner.SpawnState countingAttempts(AtomicInteger attempts) {
        LocalMobCapCalculator caps = new LocalMobCapCalculator(this.chunks.chunkMap) {
            @Override
            public boolean canSpawn(MobCategory category, ChunkPos pos) {
                attempts.incrementAndGet();
                return false;
            }
        };
        return NaturalSpawner.createState(0, this.level, (_, _) -> {
        }, caps);
    }

    private Structure mineshaft() {
        return this.level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
                .getValueOrThrow(BuiltinStructures.MINESHAFT);
    }

    /** The tick of a block that ends early is due again in the next game tick. */
    private void checkScheduledTick() {
        ChunkPos missing = this.untracked(3200, -3001);
        BlockPos pos = new BlockPos(0, 100, 0);
        LevelTicks<String> ticks = new LevelTicks<>(_ -> true);
        ticks.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>("test", pos, 0, 0));
        ScheduledTickStage stage = new ScheduledTickStage(LiveServer.vanadium().scheduler());
        AtomicInteger begun = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();
        BiConsumer<BlockPos, String> ticker = (_, _) -> {
            begun.incrementAndGet();
            this.level.getBlockState(missing.getWorldPosition());
            finished.incrementAndGet();
        };

        stage.runDue(List.of(new ScheduledTickStage.Source<>(this.level, ticks, 0, ticker)), new TaskPace(1),
                Long.MAX_VALUE);
        check(begun.get() == 1 && finished.get() == 0 && ticks.hasScheduledTick(pos, "test"),
                begun + " ticks began, " + finished + " finished, " + ticks.count() + " are left");
        this.awaitChunk(missing, ChunkStatus.FULL);
        stage.runDue(List.of(new ScheduledTickStage.Source<>(this.level, ticks, 1, ticker)), new TaskPace(1),
                Long.MAX_VALUE);
        check(begun.get() == 2 && finished.get() == 1 && ticks.count() == 0,
                begun + " ticks began, " + finished + " finished, " + ticks.count() + " are left");
    }

    /** The event of a block whose chunk has been unloaded since, and is on its way again, stays in the queue. */
    private void checkBlockEvent() {
        ChunkPos pos = this.untracked(3250, -3001);
        BlockEventData event = new BlockEventData(pos.getWorldPosition(), Blocks.CHEST, 1, 0);
        Set<BlockEventData> events = Reflection.get(BLOCK_EVENTS, this.level);
        this.level.blockEvent(event.pos(), event.block(), event.paramA(), event.paramB());
        this.chunks.addTicketAndLoadWithRadius(TicketType.FORCED, pos, 1);
        try {
            check(this.level.shouldTickBlocksAt(pos.pack()), "chunk " + pos + " will not tick");
            TickAttempt.inFrame(this.level::runBlockEvents);
            check(!Fixtures.isLoaded(this.level, pos), "the server waited for chunk " + pos);
            check(events.contains(event), "the event is gone although its chunk is not loaded");
            this.awaitChunk(pos, ChunkStatus.FULL);
            TickAttempt.inFrame(this.level::runBlockEvents);
            check(!events.contains(event), "the event still waits");
        } finally {
            this.chunks.removeTicketWithRadius(TicketType.FORCED, pos, 1);
        }
    }

    /** They stand still until all the chunks around theirs are there. Then none of their reads next door can miss. */
    private void checkBlockEntities() {
        ChunkPos center = this.untracked(4500, -3001);
        TestTicker ticker = new TestTicker(center.getWorldPosition(), () -> {
        });
        VanadiumServer vanadium = LiveServer.vanadium();
        // Stages of their own: the level's keeps its answer until its next turn.
        new BlockEntityStage(this.level, new ArrayList<>(), vanadium.frame()).tick(ticker);
        check(ticker.ticks() == 0, "a block entity ticked in a chunk that is not loaded");

        this.chunks.addTicketWithRadius(TicketType.FORCED, center, 1);
        try {
            this.await("chunk " + center + " to tick", () -> this.chunks.isPositionTicking(center.pack()));
            for (ChunkPos pos : ChunkPos.rangeClosed(center, 1).toList()) {
                check(Fixtures.isLoaded(this.level, pos),
                        "chunk " + pos + " is not loaded although " + center + " ticks");
            }
            new BlockEntityStage(this.level, new ArrayList<>(), vanadium.frame()).tick(ticker);
            check(ticker.ticks() == 1, "the block entity still does not tick");
        } finally {
            this.chunks.removeTicketWithRadius(TicketType.FORCED, center, 1);
        }
    }

    /** A command would do its work twice if it started over. */
    private void checkCommand() {
        ChunkPos pos = this.untracked(3300, -3001);
        String at = pos.getMinBlockX() + " " + pos.getMinBlockZ();
        MinecraftServer server = this.level.getServer();
        check(attempt(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                "forceload add " + at)), "a command ended the tick that ran it");
        check(Fixtures.isLoaded(this.level, pos), "the command did not wait for its chunk");
        LiveServer.runCommand(server, "forceload remove " + at);
    }

    void schedule(TickedChecks checks) {
        this.scheduleLines(checks);
        this.scheduleTicks(checks);
    }

    /**
     * Lines of blocks that run into a chunk which is not loaded. Of a redstone line and of a tripwire the near end
     * follows at once, and the far end when its chunk has come. A chain of command blocks waits for the chunk: its
     * first commands must not run twice.
     */
    private void scheduleLines(TickedChecks checks) {
        checks.then("missing chunks: redstone, a tripwire and commands run into the next chunk", () -> {
            for (BlockPos wire : LINE) {
                this.level.setBlock(wire.below(), Blocks.STONE.defaultBlockState(), WITHOUT_UPDATES);
                this.level.setBlock(wire, Blocks.REDSTONE_WIRE.defaultBlockState(), WITHOUT_UPDATES);
            }
            this.level.setBlock(LAMP, Blocks.REDSTONE_LAMP.defaultBlockState(), WITHOUT_UPDATES);
            for (BlockPos wire : TRIPWIRE) {
                this.level.setBlock(wire, Blocks.TRIPWIRE.defaultBlockState(), WITHOUT_UPDATES);
            }
            BlockState hook = Blocks.TRIPWIRE_HOOK.defaultBlockState();
            this.level.setBlock(NEAR_HOOK, hook.setValue(TripWireHookBlock.FACING, Direction.EAST), WITHOUT_UPDATES);
            this.level.setBlock(FAR_HOOK, hook.setValue(TripWireHookBlock.FACING, Direction.WEST), WITHOUT_UPDATES);
            this.placeCommand(FIRST_COMMAND, Blocks.COMMAND_BLOCK);
            this.placeCommand(NEXT_COMMAND, Blocks.CHAIN_COMMAND_BLOCK);
        });

        // The far one would stay in memory for as long as the near one does.
        checks.awaitAsync("missing chunks: all are unloaded", 200, () ->
                Stream.of(NEAR, FAR, BEHIND).noneMatch(chunk -> Fixtures.isLoaded(this.level, chunk)));
        checks.then("missing chunks: the near one is wanted", () ->
                this.chunks.addTicketWithRadius(TicketType.FORCED, NEAR, 0));
        checks.awaitAsync("missing chunks: it is there", 200, () -> Fixtures.isLoaded(this.level, NEAR));
        checks.then("missing chunks: the line is switched on, and somebody steps on the wire", this::switchOn);
        checks.awaitAsync("missing chunks: the lamp at the far end lights up, and both hooks have noticed", 200, () ->
                Fixtures.isLoaded(this.level, FAR) && this.level.getBlockState(LAMP).getValue(RedstoneLampBlock.LIT)
                        && this.level.getBlockState(NEAR_HOOK).getValue(TripWireHookBlock.POWERED)
                        && this.level.getBlockState(FAR_HOOK).getValue(TripWireHookBlock.POWERED));
        checks.then("missing chunks: the commands run", this::runCommands);
    }

    private void placeCommand(BlockPos pos, Block block) {
        this.level.setBlock(pos, block.defaultBlockState().setValue(CommandBlock.FACING, Direction.WEST),
                WITHOUT_UPDATES);
        CommandBlockEntity entity = (CommandBlockEntity) this.level.getBlockEntity(pos);
        entity.getCommandBlock().setCommand("seed");
        entity.setAutomatic(block == Blocks.CHAIN_COMMAND_BLOCK);
        entity.markConditionMet();
    }

    private void switchOn() {
        check(!Fixtures.isLoaded(this.level, FAR), "the far chunk is loaded, too");
        this.level.setBlockAndUpdate(LINE.getFirst().west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        BlockPos wire = TRIPWIRE.getFirst();
        boolean isWhole = attempt(() -> this.level.getBlockState(wire).entityInside(this.level, wire,
                new ArmorStand(this.level, 0, 0, 0), InsideBlockEffectApplier.NOOP, true));
        check(!Fixtures.isLoaded(this.level, FAR), "the server waited for the far end");

        List<Integer> powers = LINE.stream().limit(3)
                .map(pos -> this.level.getBlockState(pos).getValue(RedstoneWireBlock.POWER)).toList();
        check(powers.equals(List.of(15, 14, 13)), "the near end is dark");
        check(isWhole && this.level.getBlockState(wire).getValue(TripWireBlock.POWERED), "the wire was not pressed");
        check(this.level.getBlockTicks().hasScheduledTick(wire, Blocks.TRIPWIRE), "the wire stays pressed for good");
    }

    private void runCommands() {
        check(!Fixtures.isLoaded(this.level, BEHIND), "the chunk behind is loaded, too");
        LevelTicks<Block> ticks = new LevelTicks<>(_ -> true);
        ticks.addContainer(NEAR, new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>(Blocks.COMMAND_BLOCK, FIRST_COMMAND, 0, 0));
        new ScheduledTickStage(LiveServer.vanadium().scheduler()).runDue(
                List.of(new ScheduledTickStage.Source<>(this.level, ticks, 0, this.level::tickBlock)), new TaskPace(1),
                Long.MAX_VALUE);
        List<Integer> ran = List.of(this.successCount(FIRST_COMMAND), this.successCount(NEXT_COMMAND));
        check(ran.equals(List.of(1, 1)) && ticks.count() == 0,
                "the commands ran " + ran + " times, and " + ticks.count() + " ticks are left");
        this.chunks.removeTicketWithRadius(TicketType.FORCED, NEAR, 0);
    }

    private int successCount(BlockPos command) {
        return ((CommandBlockEntity) this.level.getBlockEntity(command)).getCommandBlock().getSuccessCount();
    }

    private void scheduleTicks(TickedChecks checks) {
        BlockPos spot = this.level.getRespawnData().pos().atY(210);
        Vec3 at = Vec3.atBottomCenterOf(spot);
        ChunkPos chunk = ChunkPos.containing(spot);

        checks.then("missing chunks: a player joins", () -> {
            this.level.setChunkForced(chunk.x(), chunk.z(), true);
            Fixtures.fillFloor(this.level, spot.below(), 1, Blocks.STONE);
            this.client = TestPlayer.joinAnswering(this.level, "Watcher", at, WatchingPlayer::new);
        });

        checks.awaitAsync("missing chunks: their client has loaded", 150, () ->
                this.client.player().connection.hasClientLoaded() && this.level.isPositionEntityTicking(spot));

        checks.then("missing chunks: three watch blocks far away", () -> {
            for (int x : new int[]{3400, 3410, 3420}) {
                this.looks.add(new Look(this.untracked(x, -3001)));
            }
            this.watcher = new Watcher(this.level, at, this.looks.get(0));
            this.serial = new SerialWatcher(this.level, at, this.looks.get(1));
            check(this.level.addFreshEntity(this.watcher) && this.level.addFreshEntity(this.serial),
                    "the watchers were not added");
            ((WatchingPlayer) this.client.player()).look = this.looks.get(2);
            this.connectionTicks = this.ticksOfConnection();
        });

        checks.awaitAsync("missing chunks: they see them", 200, this::haveSeen);

        checks.then("missing chunks: clean up", () -> {
            this.watcher.discard();
            this.serial.discard();
            this.client.close();
            Fixtures.fillFloor(this.level, spot.below(), 1, Blocks.AIR);
            this.level.setChunkForced(chunk.x(), chunk.z(), false);
        });
    }

    private int ticksOfConnection() {
        return Reflection.get(CONNECTION_TICKS, this.client.player().connection);
    }

    /** Whether all three have seen their block. Until then they look for it once per tick. */
    private boolean haveSeen() {
        this.waited++;
        for (Look look : this.looks) {
            check(look.begun == this.waited, "after " + this.waited + " ticks one has looked " + look.begun + " times");
            check(this.waited > 1 || look.finished == 0, "a tick waited for a chunk");
        }
        check(this.ticksOfConnection() == this.connectionTicks + this.waited,
                "the player's connection skipped a tick");
        return this.looks.stream().allMatch(look -> look.finished > 0);
    }

    private ChunkPos untracked(int x, int z) {
        ChunkPos pos = new ChunkPos(x, z);
        check(!Fixtures.isLoaded(this.level, pos) && this.chunks.getVisibleChunkIfPresent(pos.pack()) == null,
                "chunk " + pos + " is already tracked");
        return pos;
    }

    /** Whether the work came to its end, as a tick that may start over. */
    private static boolean attempt(Runnable work) {
        return TickAttempt.tick(Runnable::run, work);
    }

    /** Runs the body on a worker and on the server thread at once. */
    private static void inWave(WorkerPool pool, Runnable body) {
        CyclicBarrier both = new CyclicBarrier(2);
        Runnable task = () -> {
            Threads.await(both);
            body.run();
        };
        pool.runWave(List.of(task, task));
    }

    private void awaitChunk(ChunkPos pos, ChunkStatus status) {
        this.await("chunk " + pos + " (" + status + ")",
                () -> this.chunks.getChunk(pos.x(), pos.z(), status, false) != null);
    }

    private void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOADING_SECONDS);
        this.level.getServer().managedBlock(() -> System.nanoTime() > deadline || condition.getAsBoolean());
        check(condition.getAsBoolean(), "timed out waiting for " + what);
    }

    /** So many blocks from this one on to the east. */
    private static List<BlockPos> row(BlockPos west, int length) {
        return Stream.iterate(west, BlockPos::east).limit(length).toList();
    }
}
