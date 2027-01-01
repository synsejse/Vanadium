package com.synsenetwork.vanadium.blast;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Every block that the rays of a blast met. Written by the turn that makes it and by nobody after that.
 *
 * @param positions packed block positions, each once: first those that the blast reaches, air included, as vanilla
 *                  counts them, and then those that stopped every ray that got there
 * @param stateIds  for each position the block state that the rays met
 * @param reached   how many of the positions the blast reaches
 */
record BlastTargets(long[] positions, int[] stateIds, int reached) {
    /** How the blocks that the rays met compare to those of a later moment. */
    enum Verdict {
        /** Each takes as much from a ray as before, so the same rays reach the same blocks. */
        CURRENT,
        /** Some take less and none takes more. The same rays still reach all of these blocks, and maybe others. */
        OPENED,
        /** One takes more than before and may shield what is behind it. */
        SHIELDED,
        /** One is in a chunk that isn't loaded. */
        MISSING
    }

    /**
     * Compares with the blocks as they are. Needs no level, for tests.
     *
     * @param blocks the state at a position, which is only valid during the call, or null if it isn't loaded
     */
    Verdict verdict(Function<BlockPos, @Nullable BlockState> blocks, BlastMaterials materials) {
        Verdict verdict = Verdict.CURRENT;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < this.positions.length; i++) {
            BlockState state = blocks.apply(pos.set(this.positions[i]));
            if (state == null) {
                return Verdict.MISSING;
            }

            float before = materials.loss(this.stateIds[i]);
            float now = materials.loss(Block.getId(state));
            if (now > before) {
                return Verdict.SHIELDED;
            }
            if (now < before) {
                verdict = Verdict.OPENED;
            }
        }
        return verdict;
    }

    /** What the blast reaches, in a list that the caller may change. */
    List<BlockPos> reachedPositions() {
        List<BlockPos> blocks = new ArrayList<>(this.reached);
        for (int i = 0; i < this.reached; i++) {
            blocks.add(BlockPos.of(this.positions[i]));
        }
        return blocks;
    }
}
