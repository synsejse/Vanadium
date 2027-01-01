package com.synsenetwork.vanadium.integration;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.playerfile.PlayerFileGate;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two players are saved, leave and come back at the same time, while none of the writes of one of them gets to the
 * disk. The server goes on ticking, the other one's files are written, and both come back with what they left with. A
 * failed write fails a flushed save and is made up for by the next one. What a player gets while the server stops is
 * in the files afterwards.
 */
final class SaveChecks {
    private static final String STALLED_NAME = "StalledSave";
    private static final String OTHER_NAME = "OtherSave";

    /** Experience levels, and as many jumps. Each is more than the one before. */
    private static final int SAVED = 7;
    private static final int LEFT_WITH = 11;
    private static final int FAILED = 13;
    private static final int STOPPED_WITH = 17;

    /** Returned for a file that isn't there, as in the middle of its replacement. */
    private static final int MISSING = -1;

    private static final Identifier ADVANCEMENT = Identifier.withDefaultNamespace("story/root");
    private static final String CRITERION = "crafting_table";
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** Holds the writes of the stalled player until they are released, or fails them. All others pass. */
    private static final class HeldWrites implements PlayerFileGate {
        private final String player = uuid(STALLED_NAME).toString();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final Set<Thread> writers = ConcurrentHashMap.newKeySet();
        private volatile boolean failing;

        @Override
        public void beforeWrite(Path file) throws IOException {
            this.writers.add(Thread.currentThread());
            if (!file.getFileName().toString().startsWith(this.player)) {
                return;
            }

            this.entered.countDown();
            try {
                if (!this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("the held write was not released");
                }
            } catch (InterruptedException e) {
                throw new IOException("the held write was interrupted", e);
            }
            if (this.failing) {
                throw new IOException("the checks fail this write");
            }
        }

        private boolean isHolding() {
            return this.entered.getCount() == 0 && this.released.getCount() > 0;
        }
    }

    private final MinecraftServer server;
    private final Path dataFolder;
    private final Path statisticsFolder;
    private final Path advancementsFolder;
    private final HeldWrites gate = new HeldWrites();

    private TestClient stalledClient;
    private TestClient otherClient;
    private boolean finished;

    SaveChecks(MinecraftServer server) {
        this.server = server;
        this.dataFolder = server.getWorldPath(LevelResource.PLAYER_DATA_DIR);
        this.statisticsFolder = server.getWorldPath(LevelResource.PLAYER_STATS_DIR);
        this.advancementsFolder = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR);

        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.checkStopped());
    }

    /** Needs room for two players, of whom one stays until the server stops. */
    void schedule(TickedChecks checks) {
        checks.then("saves: connect two players", this::connect);
        this.awaitPlayers(checks, "saves: both are in the game");
        checks.then("saves: save while one player's writes are held", () -> {
            this.files().setGate(this.gate);
            this.give(STALLED_NAME, SAVED);
            this.give(OTHER_NAME, SAVED);
            this.server.getPlayerList().saveAll();
        });
        checks.await("saves: the other player is on the disk", LIMIT, () ->
                this.gate.isHolding() && this.isOnDisk(OTHER_NAME, SAVED));

        checks.then("saves: both leave with more", () -> {
            this.give(STALLED_NAME, LEFT_WITH);
            this.give(OTHER_NAME, LEFT_WITH);
            this.stalledClient.close();
            this.otherClient.close();
        });
        checks.await("saves: both are gone", LIMIT, () ->
                this.server.getPlayerList().getPlayer(uuid(STALLED_NAME)) == null
                        && this.server.getPlayerList().getPlayer(uuid(OTHER_NAME)) == null);
        checks.then("saves: both come back", this::connect);
        this.awaitPlayers(checks, "saves: both are in the game again");
        checks.then("saves: both have what they left with", () -> {
            check(this.gate.isHolding(), "the held write has ended");
            check(!this.isOnDisk(STALLED_NAME, LEFT_WITH), "the held player is on the disk");
            this.checkHas(STALLED_NAME);
            this.checkHas(OTHER_NAME);
        });
        checks.then("saves: let the writes go", this.gate.released::countDown);
        checks.await("saves: both are on the disk", LIMIT, () ->
                this.isOnDisk(STALLED_NAME, LEFT_WITH) && this.isOnDisk(OTHER_NAME, LEFT_WITH));

        checks.then("saves: a failed write fails the flushed save", () -> {
            this.give(STALLED_NAME, FAILED);
            this.gate.failing = true;
            check(!this.server.saveEverything(true, true, true), "the save did not report the failed write");
            check(this.isOnDisk(STALLED_NAME, LEFT_WITH), "the failed write has changed the file");
        });
        checks.then("saves: the next flushed save has it", () -> {
            this.gate.failing = false;
            check(this.server.saveEverything(true, true, true), "the save failed");
            check(this.isOnDisk(STALLED_NAME, FAILED), "the save returned before the file was written");
            check(!this.gate.writers.contains(Thread.currentThread()), "the server thread wrote a player's file");
            this.checkNoTemporaryFiles();
        });
        checks.then("saves: disconnect one player", () -> {
            this.otherClient.close();
            this.finished = true;
        });
    }

    private void connect() {
        this.stalledClient = TestClient.connect(STALLED_NAME, this.server.getPort(), this.server.registryAccess());
        this.otherClient = TestClient.connect(OTHER_NAME, this.server.getPort(), this.server.registryAccess());
    }

    private void awaitPlayers(TickedChecks checks, String label) {
        checks.await(label, LIMIT, () -> {
            this.stalledClient.view().checkConnected();
            this.otherClient.view().checkConnected();
            return this.stalledClient.view().status() == ClientView.Status.READY
                    && this.otherClient.view().status() == ClientView.Status.READY;
        });
    }

    /** Something for each of the three files. */
    private void give(String name, int level) {
        ServerPlayer player = this.player(name);
        player.experienceLevel = level;
        player.getStats().setValue(player, Stats.CUSTOM.get(Stats.JUMP), level);
        player.getAdvancements().award(this.advancement(), CRITERION);
    }

    private void checkHas(String name) {
        ServerPlayer player = this.player(name);
        check(player.experienceLevel == LEFT_WITH, () -> name + " came back with level " + player.experienceLevel);
        int jumps = player.getStats().getValue(Stats.CUSTOM.get(Stats.JUMP));
        check(jumps == LEFT_WITH, () -> name + " came back with " + jumps + " jumps");
        check(player.getAdvancements().getOrStartProgress(this.advancement()).isDone(),
                () -> name + " came back without the advancement");
    }

    private ServerPlayer player(String name) {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayer(uuid(name)), () -> name + " is missing");
    }

    private AdvancementHolder advancement() {
        return Objects.requireNonNull(this.server.getAdvancements().get(ADVANCEMENT));
    }

    private PlayerFiles files() {
        return Objects.requireNonNull(PlayerFilesAccess.current(), "the server has no player files");
    }

    /** The held writes may not keep the server from stopping after a failure. */
    private void beginStop() {
        this.gate.released.countDown();
        this.gate.failing = false;
        this.files().setGate(PlayerFileGate.OPEN);
        if (this.finished) {
            // After the last flush, so only the server's own shutdown can save it.
            this.give(STALLED_NAME, STOPPED_WITH);
        }
    }

    private void checkStopped() {
        if (this.finished) {
            check(this.isOnDisk(STALLED_NAME, STOPPED_WITH), "the stopped server has not written the player");
            this.checkNoTemporaryFiles();
            this.stalledClient.close();
        }
    }

    /** Looks at the files themselves, without Vanadium. */
    private boolean isOnDisk(String name, int level) {
        String id = uuid(name).toString();
        try {
            return this.levelOnDisk(id) == level && this.jumpsOnDisk(id) == level
                    && this.hasAdvancementOnDisk(id);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private int levelOnDisk(String id) throws IOException {
        try {
            return NbtIo.readCompressed(this.dataFolder.resolve(id + ".dat"), NbtAccounter.unlimitedHeap())
                    .getIntOr("XpLevel", MISSING);
        } catch (NoSuchFileException _) {
            return MISSING;
        }
    }

    private int jumpsOnDisk(String id) throws IOException {
        Path file = this.statisticsFolder.resolve(id + ".json");
        if (!Files.exists(file)) {
            return MISSING;
        }
        JsonObject custom = JsonParser.parseString(Files.readString(file)).getAsJsonObject()
                .getAsJsonObject("stats").getAsJsonObject("minecraft:custom");
        // An earlier save may have been written before the player jumped.
        String jump = Stats.JUMP.toString();
        return custom != null && custom.has(jump) ? custom.get(jump).getAsInt() : MISSING;
    }

    private boolean hasAdvancementOnDisk(String id) throws IOException {
        Path file = this.advancementsFolder.resolve(id + ".json");
        if (!Files.exists(file)) {
            return false;
        }
        JsonObject progress = JsonParser.parseString(Files.readString(file)).getAsJsonObject()
                .getAsJsonObject(ADVANCEMENT.toString());
        return progress != null && progress.get("done").getAsBoolean();
    }

    /** With all files written, only those with Minecraft's names are left. */
    private void checkNoTemporaryFiles() {
        for (Path folder : List.of(this.dataFolder, this.statisticsFolder, this.advancementsFolder)) {
            try (Stream<Path> files = Files.list(folder)) {
                files.forEach(file -> {
                    // 36 characters are the player's ID. Minecraft's temporary files have more before the dot.
                    String name = file.getFileName().toString();
                    check(name.matches(".{36}\\.(dat|dat_old|json)"), () -> "there is a file " + file);
                });
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static UUID uuid(String name) {
        return UUIDUtil.createOfflinePlayerUUID(name);
    }
}
