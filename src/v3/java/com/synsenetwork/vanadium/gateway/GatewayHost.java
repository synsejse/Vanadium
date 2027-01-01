package com.synsenetwork.vanadium.gateway;

import com.synsenetwork.vanadium.travel.ChunkLoad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** What a {@link GatewayPassage} asks of the live level, so that tests need none. Server thread. */
interface GatewayHost {
    /** Of the gateway that is entered. */
    BlockPos pos();

    /** Where the gateway leads to, or null if nobody has looked for a place yet. */
    @Nullable BlockPos exit();

    /** @param radius in chunks around the center, in each direction */
    ChunkLoad load(ChunkPos center, int radius);

    /** Whether the chunk has only air. It has to be loaded. */
    boolean isEmpty(ChunkPos chunk);

    /**
     * Builds the gateway on the other side, with an island if there is no ground, and connects both. The chunks within
     * {@link GatewayPassage#CREATION_RADIUS} have to be loaded.
     *
     * @param place where {@link ExitScan} has ended
     */
    void createExit(Vec3 place);
}
