package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.SaveListener;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.scores.ScoreboardSaveData;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * While a region file is held, {@code /save-all flush} returns control and sand falls. A second save is refused.
 * Replies, including RCON's, wait until the world reaches Minecraft's files even with {@code /save-off}. A failed
 * write fails the save and the next save retries it. Stopping the server finishes the running save.
 */
final class SaveFlushChecks {
    private static final String COMMAND = SaveListener.FLUSH;

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Far from what the other checks build, and in another region than the held chunk. */
    private static final ChunkPos PLACE = new ChunkPos(-150, 150);

    /** Nobody loads it. */
    private static final ChunkPos HELD = new ChunkPos(600, 600);

    private static final int FALL = 8;
    private static final String OBJECTIVE = "vanadium_flush";
    private static final String LATE_OBJECTIVE = "vanadium_late";
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    private final DedicatedServer server;
    private final ServerLevel level;
    private final BlockPos marker;
    private final BlockPos lectern;
    private final BlockPos landing;
    private final Path scoreboardFile;

    private CountDownLatch released = new CountDownLatch(0);
    private SaveListener listener = new SaveListener();
    private @Nullable Entity stand;
    private long startMillis;

    /** Before RCON's save, and then what its client got. */
    private @Nullable CompletableFuture<String> reportBefore;
    private @Nullable CompletableFuture<String> response;
    private boolean finished;

    SaveFlushChecks(MinecraftServer server) {
        this.server = (DedicatedServer) server;
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.marker = PLACE.getBlockAt(2, groundY, 2);
        this.lectern = PLACE.getBlockAt(4, groundY, 2);
        this.landing = PLACE.getBlockAt(12, groundY, 12);
        this.scoreboardFile = ScoreboardSaveData.TYPE.id().withSuffix(".dat")
                .resolveAgainst(server.getWorldPath(LevelResource.DATA));

        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.checkStopped());
    }

    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("flush: load a chunk", () -> this.level.getChunkSource().updateChunkForced(PLACE, true));
        checks.await("flush: the chunk ticks", LIMIT,
                () -> this.level.isPositionTickingWithEntitiesLoaded(PLACE.pack()));
        this.scheduleHeld(checks);
        this.scheduleRcon(checks);
        this.scheduleFailures(checks);
        checks.then("flush: let the chunk go", () -> {
            this.server.setAutoSave(true);
            this.level.getChunkSource().updateChunkForced(PLACE, false);
            this.finished = true;
        });
    }

    private void scheduleHeld(TickedChecks checks) {
        checks.then("flush: change the world with /save-off", () -> {
            // So nothing but the forced save writes the level.
            this.server.setAutoSave(false);
            this.change();
        });
        checks.then("flush: save while a region file is held", () -> {
            this.hold();
            this.startMillis = Util.getEpochMillis();
            this.listener = this.run(COMMAND);
            check(this.listener.end() == null, "the save ended before the held file");
        });
        checks.then("flush: other saves are refused", () -> {
            this.checkRefused(COMMAND);
            this.checkRefused("save-all");
        });
        checks.then("flush: drop sand", () -> this.place(this.landing.above(FALL), Blocks.SAND));
        checks.await("flush: the sand lands meanwhile", LIMIT, () -> {
            check(this.listener.end() == null, "the save ended before the held file");
            return this.level.getBlockState(this.landing).is(Blocks.SAND);
        });
        checks.then("flush: let the file go", () -> this.released.countDown());
        checks.await("flush: the save reports its end", LIMIT, () -> this.listener.hasSucceeded());
        checks.then("flush: everything is in Minecraft's files", this::checkFiles);
    }

    private void scheduleRcon(TickedChecks checks) {
        checks.then("flush: save over RCON while a region file is held", () -> {
            this.hold();
            this.reportBefore = this.report();
            CompletableFuture<String> answer = new CompletableFuture<>();
            this.response = answer;
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    answer.complete(this.server.runCommand(COMMAND));
                } catch (Throwable t) {
                    answer.completeExceptionally(t);
                }
            });
        });
        checks.await("flush: RCON's save has begun", LIMIT, () -> this.report() != this.reportBefore);
        checks.then("flush: RCON waits for the end", () -> {
            check(!Objects.requireNonNull(this.response).isDone(), "RCON got an answer before the held file");
            this.released.countDown();
        });
        checks.await("flush: RCON hears of the end", LIMIT, () -> Objects.requireNonNull(this.response).isDone());
        checks.then("flush: RCON's answer is vanilla's", () -> {
            String answer = Objects.requireNonNull(this.response).join();
            check(answer.equals(SaveListener.SAVING + SaveListener.SAVED), () -> "RCON got " + answer);
        });
    }

    private void scheduleFailures(TickedChecks checks) {
        checks.then("flush: save while the scoreboard can't be written", () -> {
            this.blockScoreboard();
            this.addObjective(LATE_OBJECTIVE);
            this.listener = this.run(COMMAND);
        });
        checks.await("flush: the save fails", LIMIT, () -> this.listener.hasFailed("the data of the server"));
        // Nothing has changed the scoreboard since, so the save has to know that its file is missing.
        checks.then("flush: save again", () -> {
            this.unblockScoreboard();
            this.listener = this.run(COMMAND);
        });
        checks.await("flush: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        checks.then("flush: the scoreboard is on the disk", () -> {
            this.checkObjective(LATE_OBJECTIVE);

            // The removal check looks for our name in every saved string, including objective names.
            ServerScoreboard scoreboard = this.server.getScoreboard();
            scoreboard.removeObjective(Objects.requireNonNull(scoreboard.getObjective(OBJECTIVE)));
            scoreboard.removeObjective(Objects.requireNonNull(scoreboard.getObjective(LATE_OBJECTIVE)));
        });

        checks.then("flush: save a chunk that can't be encoded", () -> {
            this.level.getChunkSource().chunkMap.write(HELD, () -> {
                throw new IllegalStateException("the checks fail this chunk");
            });
            this.listener = this.run(COMMAND);
        });
        checks.await("flush: the save fails for the chunks", LIMIT,
                () -> this.listener.hasFailed("the chunks of minecraft:overworld"));
        checks.then("flush: save without that chunk", () -> this.listener = this.run(COMMAND));
        checks.await("flush: the last save succeeds", LIMIT, () -> this.listener.hasSucceeded());
    }

    /** The region file of {@link #HELD} can't be finished until the release, and nothing is put into it. */
    private void hold() {
        CountDownLatch release = new CountDownLatch(1);
        this.released = release;
        this.level.getChunkSource().chunkMap.write(HELD, () -> {
            try {
                check(release.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held file was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held file was interrupted", e);
            }
            return null;
        });
    }

    private @Nullable CompletableFuture<String> report() {
        return WorldSavesAccess.of(this.server).newestReport();
    }

    private SaveListener run(String command) {
        return SaveListener.run(this.server, command);
    }

    private void checkRefused(String command) {
        List<String> messages = this.run(command).messages();
        check(messages.size() == 1 && messages.getFirst().contains("still running"),
                () -> "/" + command + " said " + messages + " during a flushed save");
        check(this.listener.end() == null, "the save ended before the held file");
    }

    /** Something for each kind of file but those of players, which {@link SaveChecks} has. */
    private void change() {
        this.place(this.marker, Blocks.GOLD_BLOCK);
        this.place(this.lectern, Blocks.LECTERN);
        Entity created = Objects.requireNonNull(EntityTypes.ARMOR_STAND.create(this.level, EntitySpawnReason.COMMAND));
        BlockPos pos = PLACE.getBlockAt(8, this.marker.getY(), 8);
        created.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
        check(this.level.addFreshEntity(created), "the armor stand was not added");
        this.stand = created;
        this.addObjective(OBJECTIVE);
    }

    private void place(BlockPos pos, Block block) {
        check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), () -> "nothing was placed at " + pos);
    }

    private void addObjective(String name) {
        this.server.getScoreboard().addObjective(name, ObjectiveCriteria.DUMMY, Component.literal(name),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
    }

    private void checkFiles() {
        try {
            CompoundTag chunk = this.readCopy("region");
            check(chunk.toString().contains("minecraft:gold_block"), "the chunk was saved without its change");
            CompoundTag points = this.readCopy("poi");
            check(points.toString().contains("minecraft:librarian"), "the lectern is not in the points of interest");
            check(this.hasStand(this.readCopy("entities")), "the armor stand is not in the entities");

            CompoundTag data = NbtIo.readCompressed(this.server.getWorldPath(LevelResource.LEVEL_DATA_FILE),
                    NbtAccounter.unlimitedHeap()).getCompoundOrEmpty("Data");
            check(data.getLongOr("LastPlayed", 0) >= this.startMillis, "level.dat is older than the save");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.checkObjective(OBJECTIVE);
    }

    private boolean hasStand(CompoundTag chunk) {
        ListTag entities = chunk.getListOrEmpty("Entities");
        for (int i = 0; i < entities.size(); i++) {
            if (entities.getCompoundOrEmpty(i).read("UUID", UUIDUtil.CODEC)
                    .filter(Objects.requireNonNull(this.stand).getUUID()::equals).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private void checkObjective(String name) {
        try {
            check(NbtIo.readCompressed(this.scoreboardFile, NbtAccounter.unlimitedHeap()).toString().contains(name),
                    () -> "the objective " + name + " is not in " + this.scoreboardFile);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A copy, because Minecraft's reader also pads a file when it closes it, and the server has this one open. */
    private CompoundTag readCopy(String kind) throws IOException {
        Path folder = DimensionType.getStorageFolder(this.level.dimension(),
                this.server.getWorldPath(LevelResource.ROOT)).resolve(kind);
        String name = "r." + PLACE.getRegionX() + "." + PLACE.getRegionZ() + ".mca";
        Path copies = Files.createTempDirectory("vanadium-flush");
        try {
            Files.copy(folder.resolve(name), copies.resolve(name));
            RegionStorageInfo info = new RegionStorageInfo("flush", this.level.dimension(), kind);
            try (RegionFileStorage storage = new RegionFileStorage(info, copies, false)) {
                return Objects.requireNonNull(storage.read(PLACE), () -> PLACE + " is not in " + folder);
            }
        } finally {
            Files.deleteIfExists(copies.resolve(name));
            Files.delete(copies);
        }
    }

    /** A folder that isn't empty takes the file's place. */
    private void blockScoreboard() {
        try {
            Files.deleteIfExists(this.scoreboardFile);
            Files.createDirectories(this.scoreboardFile.resolve("obstacle"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void unblockScoreboard() {
        try {
            if (Files.isDirectory(this.scoreboardFile)) {
                Files.delete(this.scoreboardFile.resolve("obstacle"));
                Files.delete(this.scoreboardFile);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What the checks hold may not keep the server from stopping after a failure. */
    private void beginStop() {
        this.released.countDown();
        this.unblockScoreboard();
        if (this.finished) {
            this.listener = this.run(COMMAND);
        }
    }

    private void checkStopped() {
        if (this.finished) {
            check(this.listener.hasSucceeded(), "the stopped server has not ended the running save");
        }
    }
}
