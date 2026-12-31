package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.server.players.NameAndId;
import net.minecraft.stats.Stats;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Live checks for {@code asyncPlayerIo}: async save, read-after-write consistency, and {@code PrepareSpawnTask}
 * off-thread preload and close eviction.
 */
final class AsyncPlayerIoChecks {
    private static final BlockPos SPOT = new BlockPos(100, 100, 100);
    private static final int PRELOAD_SECONDS = 10;

    private final ServerLevel level;
    private final MinecraftServer server;
    private final AsyncPlayerIo playerIo = LiveServer.vanadium().asyncPlayerIo();
    private final boolean wasEnabled = Vanadium.config().asyncPlayerIo;
    private NameAndId player;
    private PrepareSpawnTask task;
    private boolean isReady;

    AsyncPlayerIoChecks(ServerLevel level) {
        this.level = level;
        this.server = level.getServer();
    }

    void schedule(TickedChecks checks) {
        checks.then("async player IO: join player and save asynchronously", () -> {
            Vanadium.config().asyncPlayerIo = true;
            check(this.playerIo.isEnabled(), "AsyncPlayerIo should be enabled when asyncPlayerIo = true");
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    this.level.setBlockAndUpdate(SPOT.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
                }
            }
            TestPlayer joined = TestPlayer.joinRecording(this.level, "AsyncIoTester", Vec3.atBottomCenterOf(SPOT));
            joined.player().awardStat(Stats.JUMP, 7);
            this.player = new NameAndId(joined.player().getGameProfile());
            // Disconnect triggers PlayerList.remove -> PlayerList.save (player .dat, stats, advancements).
            joined.close();
            this.checkSaved();
        });

        checks.then("async player IO: start PrepareSpawnTask preload", () -> {
            this.task = new PrepareSpawnTask(this.server, this.player);
            this.task.start(_ -> {
            });
        });

        checks.awaitAsync("async player IO: PrepareSpawnTask reaches Ready", 120, () -> {
            this.isReady = this.task.tick();
            return this.isReady;
        });

        checks.then("async player IO: verify preload cache populated and evicted on close", () -> {
            this.checkPreloaded();
            Vanadium.config().asyncPlayerIo = this.wasEnabled;
            System.out.println("ASYNC_PLAYER_IO_CHECKS_PASSED");
        });
    }

    private void checkSaved() {
        // Immediate read must await the pending async save and return the saved player data.
        Optional<CompoundTag> loaded = this.server.getPlayerList().loadPlayerData(this.player);
        check(loaded.isPresent(), "loadPlayerData after async save returned empty");
        this.playerIo.drain();
        String fileName = this.player.id() + ".json";
        Path stats = this.server.getWorldPath(LevelResource.PLAYER_STATS_DIR).resolve(fileName);
        Path advancements = this.server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve(fileName);
        check(Files.isRegularFile(stats), "async stats file was not written: " + stats);
        check(Files.isRegularFile(advancements), "async advancements file was not written: " + advancements);
        try {
            check(Files.readString(stats).contains("jump"), "saved stats missing expected jump stat");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkPreloaded() {
        UUID id = this.player.id();
        check(this.isReady, "PrepareSpawnTask did not become ready");
        Optional<CompoundTag> preloaded = this.playerIo.preloadedPlayerData(id);
        check(preloaded != null && preloaded.isPresent(),
                "PrepareSpawnTask should have preloaded player .dat off-thread");
        this.task.close();
        check(this.playerIo.preloadedPlayerData(id) == null, "PrepareSpawnTask.close did not evict preloaded data");

        // Another login of the account ends while this one is being prepared: what was read ahead is out of date.
        this.playerIo.preload(this.player).orTimeout(PRELOAD_SECONDS, TimeUnit.SECONDS).join();
        Optional<CompoundTag> stale =
                Objects.requireNonNull(this.playerIo.preloadedPlayerData(id), "nothing was read ahead");
        this.playerIo.savePlayerData(this.server.getWorldPath(LevelResource.PLAYER_DATA_DIR), id, stale.orElseThrow());
        check(this.playerIo.preloadedPlayerData(id) == null, "a save left the player's old data behind");
    }
}
