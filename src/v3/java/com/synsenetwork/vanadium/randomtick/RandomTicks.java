package com.synsenetwork.vanadium.randomtick;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

/**
 * The random ticks of the blocks and fluids of one level, and the choice of where it snows and freezes, in place of
 * vanilla's {@code ServerLevel.tickChunk}. Vanilla goes on deciding which chunks tick. Workers draw which blocks are
 * hit ({@link TickColumns}), and the blocks themselves are ticked here, in the live level.
 *
 * <p>Thunder, the weather and spawning stay vanilla's. One per level, which closes it. Server thread.
 */
public final class RandomTicks implements AutoCloseable {
    private final ServerLevel level;
    private final TickColumns<LevelChunk> columns;
    private boolean closed;

    /** Before the level ticks, once the registries are frozen. */
    public RandomTicks(VanadiumServer server, ServerLevel level) {
        this.level = level;
        this.columns = new TickColumns<>(new LiveTicks(level), TickingBlocks.ofRegisteredBlocks(), server.turns(),
                System::nanoTime);
    }

    /** The level's, or null before it starts and after it has closed. */
    public static @Nullable RandomTicks of(ServerLevel level) {
        WorldSimulation world = WorldSimulation.of(level);
        return world == null ? null : world.randomTicks();
    }

    /** For tests: every chunk whose ticks are drawn from now on passes this gate. */
    public void setGate(DrawGate gate) {
        this.columns.setGate(gate);
    }

    public RandomTickProgress progress() {
        return this.columns.progress();
    }

    /** For tests: whether the chunk gets random ticks at this moment. */
    public boolean isTicked(ChunkPos chunk) {
        return this.columns.contains(chunk.pack());
    }

    /** In each game tick in which chunks tick, which is none while the game is frozen. */
    public void beginTick() {
        if (!this.closed) {
            this.columns.beginTick(this.level.getGameRules().get(GameRules.RANDOM_TICK_SPEED));
        }
    }

    /** In place of vanilla's tick of a chunk, between {@link #beginTick} and {@link #endTick}. */
    public void visit(LevelChunk chunk) {
        this.columns.visit(chunk, chunk.getPos().x(), chunk.getPos().z());
    }

    /** Ticks the blocks, after vanilla has gone through all chunks. */
    public void endTick() {
        if (!this.closed) {
            this.columns.endTick();
        }
    }

    /** When a chunk goes, before it is saved for the last time. */
    public void unload(LevelChunk chunk) {
        this.columns.unload(chunk, chunk.getPos().x(), chunk.getPos().z());
    }

    /** Waits for no turn. Calling it again does nothing. */
    @Override
    public void close() {
        this.closed = true;
        this.columns.close();
    }
}
