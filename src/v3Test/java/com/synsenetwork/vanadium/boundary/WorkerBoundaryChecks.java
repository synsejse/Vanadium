package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Each guard of {@link WorkerBoundary} catches a real worker, so a run without a breach proves something. A turn calls
 * every guarded method once. A job of the generation asks the live level for a biome, whose look at a chunk is two
 * calls further down.
 *
 * <p>Nothing is damaged if a guard should fail: the calls only read, change nothing, or work on objects that belong to
 * no level. Comes before the other checks, which rely on the guards.
 */
public final class WorkerBoundaryChecks {
    private static final Duration LIMIT = Duration.ofSeconds(60);
    private static final TicketType PROBE = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** Nobody loads it, so asking for it without loading finds nothing. In blocks. */
    private static final BlockPos FAR = new BlockPos(20_000_000, 0, 20_000_000);

    /** Below the run directory. Stays empty unless the guard of a save fails. */
    private static final Path SCRATCH = Path.of("worker-boundary");

    /** @param access the name that its guard gives */
    private record Offence(String access, Runnable call) {
    }

    /** What ran on a worker, and how it ended. */
    private abstract static class Offender {
        private @Nullable Throwable failure;

        /** Written after the failure, and read before it. */
        private volatile boolean done;

        abstract void offend();

        /** Keeps what the checks throw: it must not stop the server before the host can report it. On a worker. */
        final void run() {
            try {
                this.offend();
            } catch (Throwable t) {
                this.failure = t;
            }
            this.done = true;
        }

        /** Server thread. */
        final boolean isDone() {
            if (!this.done) {
                return false;
            }

            Throwable thrown = this.failure;
            if (thrown != null) {
                throw new AssertionError("a guard of the live world does not work", thrown);
            }
            return true;
        }
    }

    private final class OffendingTurn extends Offender implements Turn {
        @Override
        public void run(TurnHandle handle, int worker) {
            this.run();
        }

        @Override
        void offend() {
            for (Offence offence : WorkerBoundaryChecks.this.offences) {
                WorkerBreach breach = WorkerBoundary.provoke(offence.access(), offence.call());
                check(breach.owner().equals(this.toString()), () -> "the wrong owner is blamed: " + breach);
            }
        }

        @Override
        public String toString() {
            return "the checks of the worker boundary";
        }
    }

    private final class OffendingGeneration extends Offender {
        @Override
        void offend() {
            WorkerBreach breach = WorkerBoundary.provoke("ServerChunkCache.getChunk",
                    () -> WorkerBoundaryChecks.this.level.getNoiseBiome(0, 0, 0));
            check(breach.owner().contains("generation of chunks"), () -> "the wrong owner is blamed: " + breach);

            boolean namesCaller = false;
            for (StackTraceElement frame : breach.getStackTrace()) {
                namesCaller |= frame.getMethodName().equals("getNoiseBiome");
            }
            check(namesCaller, "the breach does not say who asked for the chunk");
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final VanadiumServer vanadium;

    /** Filled before the turn is signalled, and unchanged from then on. */
    private final List<Offence> offences = new ArrayList<>();

    private final OffendingTurn turn = new OffendingTurn();
    private final OffendingGeneration generation = new OffendingGeneration();

    /** From {@link #begin} on. */
    private TurnHandle handle;
    private SimpleRegionStorage regions;
    private SavedDataStorage data;

    public WorkerBoundaryChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
    }

    public void schedule(TickedChecks checks) {
        checks.then("worker boundary: ask for a live chunk", () ->
                this.level.getChunkSource().addTicketWithRadius(PROBE, ChunkPos.ZERO, 0));
        checks.await("worker boundary: the live chunk is ready", LIMIT, () ->
                this.level.getChunkSource().getChunkNow(0, 0) != null);
        checks.then("worker boundary: workers break every rule", this::begin);
        checks.await("worker boundary: each guard has caught the turn", LIMIT, this.turn::isDone);
        checks.await("worker boundary: a guard has caught the generation", LIMIT, this.generation::isDone);
        checks.then("worker boundary: nobody else has broken a rule", this::end);
    }

    private void begin() {
        this.addChunkOffences();
        this.addLevelOffences();
        this.addOutputOffences();

        this.handle = Objects.requireNonNull(this.vanadium.turns().admit(TurnPriority.ORDINARY, 0, this.turn),
                "the pool has no place for the checks");
        check(this.handle.signal(), "the turn of the checks can't begin");
        this.vanadium.generation().executor(GenerationTurns.Step.TERRAIN, Runnable::run)
                .execute(this.generation::run);
    }

    private void end() {
        this.handle.retire();
        this.level.getChunkSource().removeTicketWithRadius(PROBE, ChunkPos.ZERO, 0);
        try (SimpleRegionStorage _ = this.regions) {
            this.data.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        WorkerBreach breach = WorkerBoundary.first();
        if (breach != null) {
            throw new AssertionError("a worker has touched the live world", breach);
        }
    }

    private void add(String access, Runnable call) {
        this.offences.add(new Offence(access, call));
    }

    private void addChunkOffences() {
        ServerChunkCache source = this.level.getChunkSource();
        LevelChunk chunk = Objects.requireNonNull(source.getChunkNow(0, 0), "the live chunk went away");
        ChunkPos far = ChunkPos.containing(FAR);
        this.add("ServerChunkCache.getChunk", () -> source.getChunk(0, 0, ChunkStatus.FULL, false));
        this.add("ServerChunkCache.getChunkNow", () -> source.getChunkNow(0, 0));
        this.add("ServerChunkCache.getChunkFuture",
                () -> source.getChunkFuture(far.x(), far.z(), ChunkStatus.FULL, false));
        this.add("ServerChunkCache.getChunkForLighting", () -> source.getChunkForLighting(0, 0));
        this.add("ServerChunkCache.blockChanged", () -> source.blockChanged(FAR));

        BlockPos bottom = new BlockPos(0, this.level.getMinY(), 0);
        BlockState state = chunk.getBlockState(bottom);
        check(!state.hasBlockEntity(), () -> "the lowest block is " + state);
        // Vanilla refuses it, because the block there has none.
        BlockEntity chest = new ChestBlockEntity(bottom, Blocks.CHEST.defaultBlockState());
        this.add("LevelChunk.getBlockState", () -> chunk.getBlockState(bottom));
        this.add("LevelChunk.getFluidState", () -> chunk.getFluidState(bottom));
        this.add("LevelChunk.setBlockState", () -> chunk.setBlockState(bottom, state, 0));
        this.add("LevelChunk.getBlockEntity", () -> chunk.getBlockEntity(bottom));
        this.add("LevelChunk.setBlockEntity", () -> chunk.setBlockEntity(chest));
        this.add("LevelChunk.removeBlockEntity", () -> chunk.removeBlockEntity(bottom));
        this.add("BlockEntity.setChanged", chest::setChanged);

        TicketStorage tickets = new TicketStorage();
        Ticket ticket = new Ticket(TicketType.UNKNOWN, 0);
        this.add("TicketStorage.addTicket", () -> tickets.addTicket(far.pack(), ticket));
        this.add("TicketStorage.removeTicket", () -> tickets.removeTicket(far.pack(), ticket));

        LevelTicks<Block> ticks = new LevelTicks<>(_ -> true);
        this.add("LevelTicks.schedule", () -> ticks.schedule(new ScheduledTick<>(Blocks.STONE, FAR, 0, 0)));
    }

    private void addLevelOffences() {
        Marker marker = new Marker(EntityTypes.MARKER, this.level);
        this.add("ServerLevel.getEntities", () -> this.level.getEntities(marker, new AABB(FAR), _ -> true));
        this.add("Entity.baseTick", marker::baseTick);
        this.add("Entity.setPosRaw", () -> marker.setPosRaw(marker.getX(), marker.getY(), marker.getZ()));
        this.add("Entity.setRemoved", () -> marker.setRemoved(Entity.RemovalReason.DISCARDED));

        // Vanilla doesn't add what is removed already.
        Marker removed = new Marker(EntityTypes.MARKER, this.level);
        removed.discard();
        this.add("ServerLevel.addEntity", () -> this.level.addFreshEntity(removed));

        this.add("BlockableEventLoop.managedBlock", () -> this.server.managedBlock(() -> true));
    }

    /** What is sent and saved here has no channel, and no file that belongs to the world. */
    private void addOutputOffences() {
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        this.add("Connection.send", () -> connection.send(new ClientboundKeepAlivePacket(0)));
        this.add("Connection.flushChannel", connection::flushChannel);
        this.add("Connection.disconnect",
                () -> connection.disconnect(new DisconnectionDetails(Component.literal("worker boundary"))));

        this.regions = new SimpleRegionStorage(
                new RegionStorageInfo("worker-boundary", this.level.dimension(), "worker-boundary"),
                SCRATCH.resolve("region"), this.server.getFixerUpper(), false, DataFixTypes.CHUNK);
        this.add("SimpleRegionStorage.write", () -> this.regions.write(ChunkPos.ZERO, new CompoundTag()));

        this.data = new SavedDataStorage(SCRATCH.resolve("data"), this.server.getFixerUpper(),
                this.server.registryAccess());
        this.add("SavedDataStorage.scheduleSave", this.data::scheduleSave);
    }
}
