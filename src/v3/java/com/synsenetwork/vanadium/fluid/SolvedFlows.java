package com.synsenetwork.vanadium.fluid;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

/**
 * What {@link FlowSolver} made of the flows of one turn: for each in order the blocks that it looked at and those that
 * it changes. Each saw the changes of the ones before it. Written by the turn that makes it and by nobody after that.
 *
 * @param count             how many flows were solved, from the first on. Nobody can tell what the others see before
 *                          these are installed
 * @param nextIsMinecrafts  whether the first one that wasn't solved never will be
 * @param readEnds          for each flow where its part of the reads ends
 * @param readPositions     packed block positions
 * @param readStates        the id of the block state that the flow found there
 * @param editEnds          for each flow where its part of the edits ends
 * @param editPositions     packed block positions, in the order of vanilla's changes
 * @param editStates        the id of the block state that is replaced
 * @param edits             the new fluid in the bits of {@link FluidMaterials}, and above {@link #DIRECTION_SHIFT} the
 *                          direction that it came from or {@link #OWN}
 */
record SolvedFlows(int count, boolean nextIsMinecrafts, int[] readEnds, long[] readPositions, int[] readStates,
                   int[] editEnds, long[] editPositions, int[] editStates, int[] edits) {
    static final int DIRECTION_SHIFT = 8;

    /** In place of a direction: the flow's own block gets another level, or dries up. */
    static final int OWN = 6;

    /**
     * Whether everything that the flow looked at is loaded and as it was. To be asked once the flows before it are
     * installed. Server thread.
     */
    boolean isCurrent(int flow, FlowHost host) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int read = flow == 0 ? 0 : this.readEnds[flow - 1]; read < this.readEnds[flow]; read++) {
            if (host.state(pos.set(this.readPositions[read])) != Block.stateById(this.readStates[read])) {
                return false;
            }
        }
        return true;
    }

    int firstEdit(int flow) {
        return flow == 0 ? 0 : this.editEnds[flow - 1];
    }
}
