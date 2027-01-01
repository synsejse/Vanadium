package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.travel.DragonArena;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.levelgen.feature.EndPodiumFeature;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A dragon fight whose arena nobody has seen, in place of the End's own. While the generation is held, it is asked
 * for the dragon, doesn't know its portal, and the server goes on. Then it builds the portal. With most of the arena
 * unloaded again four crystals ask once more, and the respawn begins without anybody asking a third time.
 *
 * <p>Then a dragon is killed twice while its arena is unloaded. The portal, the egg and the gateway have to be where
 * the terrain wants them, once after the arena has come back and once in what the stopping server does.
 *
 * <p>No player may be in the End.
 */
final class DragonArenaChecks {
    /** In the middle of a chunk, over the void between the main island and the others, in blocks. */
    private static final BlockPos ORIGIN = new BlockPos(488, 0, 488);
    private static final ChunkPos CHUNK = ChunkPos.containing(ORIGIN);

    /** The last one that the fight waits for. */
    private static final ChunkPos CORNER = new ChunkPos(CHUNK.x() + EnderDragonFight.ARENA_TICKET_LEVEL,
            CHUNK.z() + EnderDragonFight.ARENA_TICKET_LEVEL);

    /** From the middle of the portal, in blocks. */
    private static final int CRYSTAL_DISTANCE = 3;

    /** In blocks along y, above everything that is in the column before. The second is above the first one's egg. */
    private static final int FIRST_GROUND = 70;
    private static final int SECOND_GROUND = 100;

    /** The first in vanilla's circle of gateways, and where that is. */
    private static final int GATEWAY_NUMBER = 0;
    private static final BlockPos GATEWAY = new BlockPos(96, 75, 0);

    /** Vanilla's, in ticks without players. From then on a dragon fight doesn't tick. */
    private static final int EMPTY_TICKS = 300;
    private static final Field EMPTY_TIME = Reflection.field(ServerLevel.class, "emptyTime");

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 300;

    /** Up to two arenas of 361 chunks are generated. */
    private static final Duration LIMIT = Duration.ofSeconds(120);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_dragon_arena_checks", "release");

    private final ServerLevel end;

    /** Where vanilla puts the portal in a column without blocks. */
    private final BlockPos portal;

    private final int backgroundWorkers = CpuBudget.detect().backgroundWorkers();
    private final AtomicInteger heldWorkers = new AtomicInteger();
    private final CountDownLatch released = new CountDownLatch(1);

    /** The jobs that hold the workers. A failure of theirs is only in here. */
    private final List<CompletableFuture<Void>> held = new ArrayList<>();
    private final List<EndCrystal> crystals = new ArrayList<>();

    /** The level's own. */
    private @Nullable EnderDragonFight original;
    private @Nullable EnderDragonFight fight;
    private @Nullable EnderDragon dragon;

    DragonArenaChecks(MinecraftServer server) {
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the server has no End");
        this.portal = ORIGIN.atY(this.end.getMinY() + 1);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.released.countDown());
    }

    @SuppressWarnings("deprecation") // Minecraft provides setDragonFight for tests.
    void schedule(TickedChecks checks) {
        checks.then("dragon arena: hold the generation", this::holdGeneration);
        checks.await("dragon arena: no worker is left for it", LIMIT, () ->
                this.heldWorkers.get() == this.backgroundWorkers);
        this.schedulePortalSearch(checks);
        this.scheduleRespawn(checks);
        checks.then("dragon arena: remove the crystals", () -> this.crystals.forEach(EndCrystal::discard));
        this.scheduleDeath(checks);
        this.scheduleDeathBeforeStop(checks);
        checks.then("dragon arena: clean up", () -> this.end.setDragonFight(this.original));
    }

    /** Vanilla would wait for 289 chunks in the call. */
    @SuppressWarnings("deprecation") // Minecraft provides setDragonFight for tests.
    private void schedulePortalSearch(TickedChecks checks) {
        checks.then("dragon arena: ask for the dragon without a known portal", () -> {
            check(this.end.players().isEmpty(), "somebody is in the End");
            check(this.isMissing(CHUNK) && this.isMissing(CORNER), "somebody has been in the arena");
            this.original = this.end.getDragonFight();
            this.fight = new EnderDragonFight(false, true, true, Optional.empty(), 0, Optional.empty(),
                    Optional.empty(), List.of(), List.of());
            this.fight.init(this.end, this.end.getSeed(), ORIGIN);
            this.end.setDragonFight(this.fight);
            // The level goes on without players, and the middle stays when the fight lets go of the rest.
            this.end.getChunkSource().updateChunkForced(CHUNK, true);

            this.fight.tryRespawn();
        });
        checks.await("dragon arena: the server requests the far corner while the center waits", LIMIT, () -> {
            check(this.released.getCount() > 0, "the generation has gone on");
            check(this.isMissing(CHUNK), "the chunk is there while all background workers are held");
            return this.end.getChunkSource().chunkMap.getUpdatingChunkIfPresent(CORNER.pack()) != null;
        });
        checks.then("dragon arena: let the generation go on", this.released::countDown);
        checks.await("dragon arena: the held jobs end", LIMIT, () ->
                this.held.stream().allMatch(CompletableFuture::isDone));
        checks.then("dragon arena: without a failure", () -> this.held.forEach(CompletableFuture::join));
        checks.await("dragon arena: the portal is built", LIMIT, () -> this.isPortalActive(this.portal));
    }

    private void scheduleRespawn(TickedChecks checks) {
        checks.await("dragon respawn: the fight lets go of its arena", LIMIT, () -> this.isMissing(CORNER));
        checks.then("dragon respawn: place the crystals", () -> {
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                BlockPos at = this.portal.above().relative(direction, CRYSTAL_DISTANCE);
                EndCrystal crystal = new EndCrystal(this.end, at.getX() + 0.5, at.getY(), at.getZ() + 0.5);
                check(this.end.addFreshEntity(crystal), "a crystal was not added");
                this.crystals.add(crystal);
            }
            Objects.requireNonNull(this.fight).tryRespawn();
            check(this.isMissing(CORNER), "the call has waited for the arena");
            check(this.isPortalActive(this.portal), "the portal was removed before the arena was there");
        });
        checks.await("dragon respawn: it begins", LIMIT, () -> {
            check(this.crystals.stream().allMatch(EndCrystal::isAlive), "a crystal is gone");
            return this.crystals.stream().allMatch(crystal -> crystal.getBeamTarget() != null);
        });
        checks.then("dragon respawn: with the portal closed", () ->
                check(!this.isPortalActive(this.portal), "the portal is still active"));
    }

    /** Like {@code /kill} from the console: nobody is in the End, and nothing but the death asks for the arena. */
    private void scheduleDeath(TickedChecks checks) {
        this.scheduleUnloadedArena(checks, "dragon death", FIRST_GROUND);
        checks.then("dragon death: kill the dragon", this::killDragon);
        checks.await("dragon death: the portal opens once the arena is back", LIMIT, () -> {
            if (!this.currentFight().hasPreviouslyKilledDragon()) {
                return false;
            }
            // In the same tick, before the arena goes again.
            this.checkKilled(FIRST_GROUND);
            return true;
        });
    }

    /** Calls what the stopping server calls, while there are still ticks to look at the result. */
    private void scheduleDeathBeforeStop(TickedChecks checks) {
        this.scheduleUnloadedArena(checks, "dragon death before the stop", SECOND_GROUND);
        checks.then("dragon death before the stop: kill the dragon and finish", () -> {
            this.killDragon();
            DragonArena.finishAll(this.end.getServer());
            check(this.currentFight().hasPreviouslyKilledDragon(), "the death would be lost");
            this.checkKilled(SECOND_GROUND);
        });
    }

    /** Leaves a fight with a living dragon and an unknown portal, and one block in its column as the ground. */
    @SuppressWarnings("deprecation") // Minecraft provides setDragonFight for tests.
    private void scheduleUnloadedArena(TickedChecks checks, String label, int ground) {
        checks.then(label + ": load the middle", () -> this.end.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await(label + ": the middle is there", LIMIT, () -> !this.isMissing(CHUNK));
        checks.then(label + ": begin a fight", () -> {
            check(this.end.setBlockAndUpdate(ORIGIN.atY(ground), Blocks.END_STONE.defaultBlockState()),
                    "the ground was not placed");
            this.dragon = this.createDragon();
            EnderDragonFight begun = new EnderDragonFight(false, false, false, Optional.empty(), 0,
                    Optional.of(this.dragon.getUUID()), Optional.empty(), List.of(GATEWAY_NUMBER), List.of());
            begun.init(this.end, this.end.getSeed(), ORIGIN);
            this.fight = begun;
            this.end.setDragonFight(begun);
            this.end.getChunkSource().updateChunkForced(CHUNK, false);
        });
        checks.await(label + ": the arena is unloaded", LIMIT, () -> this.isMissing(CHUNK) && this.isMissing(CORNER));
    }

    /** The chunks come back on the server thread, so none can be there at the end of the call unless it has waited. */
    private void killDragon() {
        EnderDragonFight current = this.currentFight();
        Reflection.set(EMPTY_TIME, this.end, EMPTY_TICKS);
        EnderDragon stranger = this.createDragon();
        stranger.setDragonFight(current);
        stranger.kill(this.end);
        check(Reflection.<Integer>get(EMPTY_TIME, this.end) == EMPTY_TICKS,
                "the death of another dragon asks for the arena");

        EnderDragon killed = Objects.requireNonNull(this.dragon, "the fight has no dragon");
        killed.setDragonFight(current);
        killed.kill(this.end);
        check(this.isMissing(CHUNK), "the call has waited for the arena");
        check(!current.hasPreviouslyKilledDragon(), "the fight has ended without its terrain");
        check(Reflection.<Integer>get(EMPTY_TIME, this.end) < EMPTY_TICKS,
                "the fight doesn't tick while nobody is in the End");
    }

    private void checkKilled(int ground) {
        BlockPos opened = ORIGIN.atY(ground);
        check(this.isPortalActive(opened), "the portal is not on the ground");
        check(!this.isPortalActive(this.portal), "a portal is open at the bottom of the level");
        BlockPos egg = opened.above(EndPodiumFeature.PODIUM_PILLAR_HEIGHT);
        check(this.end.getBlockState(egg).is(Blocks.DRAGON_EGG), "the egg is not on the portal's pillar");
        check(this.end.getBlockState(GATEWAY).is(Blocks.END_GATEWAY), "the gateway is missing");
        check(this.end.getDragons().isEmpty(), "there is a new dragon");
    }

    /** Not in the level: no chunk of the arena is there for it. */
    private EnderDragon createDragon() {
        return Objects.requireNonNull(EntityTypes.ENDER_DRAGON.create(this.end, EntitySpawnReason.EVENT),
                "no dragon was created");
    }

    private EnderDragonFight currentFight() {
        return Objects.requireNonNull(this.fight, "there is no fight");
    }

    private boolean isMissing(ChunkPos chunk) {
        return this.end.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null;
    }

    private boolean isPortalActive(BlockPos portal) {
        LevelChunk chunk = this.end.getChunkSource().getChunkNow(CHUNK.x(), CHUNK.z());
        return chunk != null && chunk.getBlockState(portal).is(Blocks.BEDROCK)
                && chunk.getBlockState(portal.east()).is(Blocks.END_PORTAL);
    }

    /** Takes all background workers, so that no terrain of the End is generated until the release. */
    private void holdGeneration() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        for (int i = 0; i < this.backgroundWorkers; i++) {
            this.held.add(vanadium.generation().run(Step.TERRAIN, this::awaitRelease, Runnable::run));
        }
    }

    /** On a worker. */
    private void awaitRelease() {
        this.heldWorkers.incrementAndGet();
        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held generation was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held generation was interrupted", e);
        }
    }
}
