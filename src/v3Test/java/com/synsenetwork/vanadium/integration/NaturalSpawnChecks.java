package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.spawning.NaturalSpawns;
import com.synsenetwork.vanadium.spawning.ScoutGate;
import com.synsenetwork.vanadium.spawning.SpawnProgress;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnPool;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two floors in the void of the End, in an area for natural spawning each, and a player between them. There is no other
 * ground for a monster in reach. While the scout of one area is held with places that it has found, monsters spawn on
 * the other floor. The held floor goes away, and nothing may come of those places. Once it is back monsters spawn there
 * as well. Then the scout is held again until the player has left, and nothing may come of that either.
 *
 * <p>The other players are spectators meanwhile, near whom nothing spawns.
 */
final class NaturalSpawnChecks {
    private static final String NAME = "Spawner";

    /** Within the End's inner ring, where only endermen spawn. The areas of 8 by 8 chunks meet at x = -40. */
    private static final ChunkPos PLAYER_CHUNK = new ChunkPos(-40, -36);
    private static final ChunkPos HELD_FLOOR = new ChunkPos(-43, -36);
    private static final ChunkPos OTHER_FLOOR = new ChunkPos(-37, -36);

    /** Also above the void, and too far from the floors for anything to spawn there. */
    private static final ChunkPos AWAY_CHUNK = new ChunkPos(-40, -12);

    /** From a chunk's position to that of its area. */
    private static final int AREA_SHIFT = 3;

    /** From the bottom of the level, in blocks. So low because vanilla tries any height below the surface. */
    private static final int FLOOR_HEIGHT = 1;
    private static final int PLAYER_HEIGHT = 20;

    /** Vanilla's, in blocks. */
    private static final double MIN_PLAYER_DISTANCE = 24;

    private static final double SAME_PLACE = 0.01;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 90;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_natural_spawn_checks", "release");

    /** Holds the first scout that finds something in the area of {@link #HELD_FLOOR}, and lets all others pass. */
    private static final class HeldScout implements ScoutGate {
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void scouted(int areaX, int areaZ, int clusters) {
            if (clusters == 0 || areaX != HELD_FLOOR.x() >> AREA_SHIFT || areaZ != HELD_FLOOR.z() >> AREA_SHIFT
                    || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held scout was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held scout was interrupted", e);
            }
        }
    }

    /** What to give back to a player who is a spectator for these checks. */
    private record Spectator(ServerPlayer player, GameType mode) {
    }

    private final MinecraftServer server;
    private final ServerLevel end;

    /** The one that is installed or was the last. */
    private HeldScout hold = new HeldScout();

    /** The turn that it holds or held, once it was seen. */
    private @Nullable Turn heldTurn;

    /** From {@link #begin} until {@link #clear}. */
    private boolean isWatching;
    private List<Spectator> spectators = List.of();
    private boolean spawnMobs;

    /** From {@link #begin} on. */
    private TestClient client;

    /** From the step that places the player on. */
    private ServerPlayer player;

    /** Monsters that were added to the End since {@link #begin}, by the chunk where they came. */
    private final List<ChunkPos> spawned = new ArrayList<>();

    /** Those of them that haven't been removed yet. */
    private final List<Mob> present = new ArrayList<>();

    private long placedAtStart;
    private SpawnProgress before = new SpawnProgress(0, 0, 0, 0);
    private int spawnedBefore;

    NaturalSpawnChecks(MinecraftServer server) {
        this.server = server;
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
        ServerEntityEvents.ENTITY_LOAD.register(this::noteMonster);
    }

    /** While no other check needs its players to be seen or has the rule for spawning on. */
    void schedule(TickedChecks checks) {
        checks.then("natural spawning: connect a player", this::begin);
        checks.await("natural spawning: the player is in the game", LIMIT, () ->
                this.view().status() == ClientView.Status.READY);
        checks.then("natural spawning: go to the End", () -> {
            this.player = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
            this.teleport(PLAYER_CHUNK);
        });
        checks.await("natural spawning: the player is there and the chunks tick", LIMIT, () ->
                this.isAt(PLAYER_CHUNK) && this.end.isPositionEntityTicking(middleOf(HELD_FLOOR))
                        && this.end.isPositionEntityTicking(middleOf(OTHER_FLOOR)));

        this.scheduleHeldArea(checks);
        this.scheduleLeaving(checks);
        this.scheduleEnd(checks);
    }

    /** The point of it all. */
    private void scheduleHeldArea(TickedChecks checks) {
        checks.then("natural spawning: build two floors and let mobs spawn", () -> {
            this.fillFloor(HELD_FLOOR, Blocks.END_STONE);
            this.fillFloor(OTHER_FLOOR, Blocks.END_STONE);
            this.holdNext();
            this.server.overworld().getGameRules().set(GameRules.SPAWN_MOBS, true, this.server);
        });
        checks.await("natural spawning: a scout is held with places for monsters", LIMIT, () -> {
            this.removeMonsters();
            return this.isHeld();
        });
        checks.then("natural spawning: watch the other floor", () -> this.spawnedBefore = this.spawned.size());
        checks.await("natural spawning: monsters spawn on the other floor meanwhile", LIMIT, () -> {
            this.checkHeld();
            this.removeMonsters();
            return this.countOn(OTHER_FLOOR) > 0;
        });

        checks.then("natural spawning: take the held floor away and release the scout", () -> {
            this.checkHeld();
            check(this.countOn(HELD_FLOOR) == 0, "a monster came to a floor whose scout was held");
            this.fillFloor(HELD_FLOOR, Blocks.AIR);
            this.before = this.spawns().progress();
            this.hold.released.countDown();
        });
        checks.await("natural spawning: its places are refused", LIMIT, () -> {
            this.removeMonsters();
            return this.isHoldOver() && this.spawns().progress().refused() > this.before.refused();
        });
        // In a later tick than the one in which the answer could come in.
        checks.then("natural spawning: nobody spawned in the void, and the floor is back", () -> {
            check(this.countOn(HELD_FLOOR) == 0, "a monster came to a floor that was gone");
            this.fillFloor(HELD_FLOOR, Blocks.END_STONE);
        });
        checks.await("natural spawning: monsters spawn there now", LIMIT, () -> {
            this.removeMonsters();
            return this.countOn(HELD_FLOOR) > 0;
        });
    }

    /** The floors stay loaded, so that only the player is missing. */
    private void scheduleLeaving(TickedChecks checks) {
        checks.then("natural spawning: hold another scout", this::holdNext);
        checks.await("natural spawning: it is held", LIMIT, () -> {
            this.removeMonsters();
            return this.isHeld();
        });
        checks.then("natural spawning: the player leaves", () -> {
            this.checkHeld();
            this.teleport(AWAY_CHUNK);
        });
        checks.await("natural spawning: the areas are forgotten with their permits", LIMIT, () -> {
            check(this.isHeld(), "the scout is not held any more");
            this.removeMonsters();
            SpawnProgress progress = this.spawns().progress();
            return this.isAt(AWAY_CHUNK) && progress.areas() == 0 && progress.permits() == 0;
        });
        checks.then("natural spawning: release the scout", () -> {
            check(this.end.isPositionEntityTicking(middleOf(HELD_FLOOR)), "the held floor is not loaded any more");
            this.spawnedBefore = this.spawned.size();
            this.hold.released.countDown();
        });
        checks.await("natural spawning: its turn is over", LIMIT, this::isHoldOver);
        // As above: the level has ticked once more, and could have looked at the answer.
        checks.then("natural spawning: nothing came of its places", () ->
                check(this.spawned.size() == this.spawnedBefore, "a monster spawned where nobody is"));
    }

    private void scheduleEnd(TickedChecks checks) {
        checks.then("natural spawning: put everything back", this::clear);
        checks.await("natural spawning: the player is gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(NAME) == null);
    }

    private void begin() {
        check(this.end.getDifficulty() != Difficulty.PEACEFUL, "the fixture's world has no monsters");
        this.spawnMobs = this.end.getGameRules().get(GameRules.SPAWN_MOBS);
        check(!this.spawnMobs, "mobs spawn naturally during the other checks");

        List<Spectator> watching = new ArrayList<>();
        for (ServerPlayer other : this.server.getPlayerList().getPlayers()) {
            watching.add(new Spectator(other, other.gameMode.getGameModeForPlayer()));
            other.setGameMode(GameType.SPECTATOR);
        }
        this.spectators = List.copyOf(watching);

        // Not setChunkForced, which waits for the chunk.
        this.end.getChunkSource().updateChunkForced(HELD_FLOOR, true);
        this.end.getChunkSource().updateChunkForced(OTHER_FLOOR, true);
        this.placedAtStart = this.spawns().progress().placed();
        this.isWatching = true;
        this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess());
    }

    private void clear() {
        this.server.overworld().getGameRules().set(GameRules.SPAWN_MOBS, this.spawnMobs, this.server);
        this.spawns().setGate(ScoutGate.OPEN);
        this.isWatching = false;
        this.removeMonsters();
        for (ChunkPos floor : List.of(HELD_FLOOR, OTHER_FLOOR)) {
            this.fillFloor(floor, Blocks.AIR);
            this.end.getChunkSource().updateChunkForced(floor, false);
        }

        this.client.close();
        for (Spectator spectator : this.spectators) {
            spectator.player.setGameMode(spectator.mode);
        }
    }

    /** While it is added, because in its first tick it could already go elsewhere. */
    private void noteMonster(Entity entity, ServerLevel level) {
        if (!this.isWatching || level != this.end || !(entity instanceof Mob mob)
                || mob.getType().getCategory() != MobCategory.MONSTER) {
            return;
        }

        BlockPos pos = mob.blockPosition();
        check(level.getBlockState(pos.below()).is(Blocks.END_STONE), () -> mob + " spawned without ground");
        check(level.noBlockCollision(mob, mob.getBoundingBox()), () -> mob + " spawned in a block");
        check(mob.distanceToSqr(this.player) > MIN_PLAYER_DISTANCE * MIN_PLAYER_DISTANCE,
                () -> mob + " spawned beside the player");
        this.spawned.add(ChunkPos.containing(pos));
        this.present.add(mob);
    }

    /** Makes room for the next ones. All that there were have to be from the workers' places. */
    private void removeMonsters() {
        check(this.spawns().progress().placed() - this.placedAtStart == this.spawned.size(),
                "a monster came from elsewhere");
        this.present.forEach(Entity::discard);
        this.present.clear();
    }

    /** Since the steps last began to count. */
    private int countOn(ChunkPos floor) {
        int count = 0;
        for (ChunkPos chunk : this.spawned.subList(this.spawnedBefore, this.spawned.size())) {
            // A pack may have gone over the edge, but there is no ground.
            count += chunk.equals(floor) ? 1 : 0;
        }
        return count;
    }

    private void holdNext() {
        this.hold = new HeldScout();
        this.heldTurn = null;
        this.spawnedBefore = this.spawned.size();
        this.spawns().setGate(this.hold);
    }

    /** Whether the turn of the held scout runs at this moment. */
    private boolean isHeld() {
        Thread worker = this.hold.worker.get();
        if (worker == null) {
            return false;
        }
        for (TurnPool.RunningTurn running : this.runningTurns(turn -> turn.thread() == worker)) {
            this.heldTurn = running.handle().turn();
            return true;
        }
        return false;
    }

    private void checkHeld() {
        check(this.isHeld(), "the scout is not held any more");
        check(this.spawns().progress().permits() > 0, "the held area has no permits");
    }

    /** Whether the turn that was held has ended. Its answer is there then, for the next tick to look at. */
    private boolean isHoldOver() {
        Turn held = Objects.requireNonNull(this.heldTurn, "no scout was held");
        return this.runningTurns(turn -> turn.handle().turn() == held).isEmpty();
    }

    private List<TurnPool.RunningTurn> runningTurns(Predicate<TurnPool.RunningTurn> wanted) {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        return vanadium.turns().runningTurns().stream().filter(wanted).toList();
    }

    private void fillFloor(ChunkPos chunk, Block block) {
        int y = this.end.getMinY() + FLOOR_HEIGHT;
        for (BlockPos pos : BlockPos.betweenClosed(chunk.getBlockAt(0, y, 0), chunk.getBlockAt(15, y, 15))) {
            this.end.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    private BlockPos middleOf(ChunkPos chunk) {
        return chunk.getMiddleBlockPosition(this.end.getMinY() + FLOOR_HEIGHT);
    }

    private Vec3 playerSpot(ChunkPos chunk) {
        return Vec3.atBottomCenterOf(chunk.getMiddleBlockPosition(this.end.getMinY() + PLAYER_HEIGHT));
    }

    private void teleport(ChunkPos chunk) {
        Vec3 spot = this.playerSpot(chunk);
        check(this.player.teleportTo(this.end, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                "the player was not placed");
    }

    private boolean isAt(ChunkPos chunk) {
        Vec3 spot = this.playerSpot(chunk);
        ClientView view = this.view();
        return view.status() == ClientView.Status.READY && this.player.level() == this.end
                && this.player.position().distanceTo(spot) < SAME_PLACE
                && view.placement().position().distanceTo(spot) < SAME_PLACE;
    }

    private ClientView view() {
        this.client.view().checkConnected();
        return this.client.view();
    }

    private NaturalSpawns spawns() {
        return Objects.requireNonNull(NaturalSpawns.of(this.end), "Vanadium does not look for places in the End");
    }
}
