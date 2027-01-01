package com.synsenetwork.vanadium.gateway;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Along the negative x axis, where the first chunk is 64 chunks from the middle and each step is one chunk. */
final class ExitScanTest {
    private static final BlockPos GATEWAY = new BlockPos(-96, 75, 0);

    /** Instead of a scan that never ends. */
    private static final int MANY_LOOKS = 100;

    /** @return the distances that the scan looked at, in chunks from the middle */
    private static List<Integer> scan(ExitScan scan, IntPredicate isEmpty) {
        List<Integer> looks = new ArrayList<>();
        while (!scan.isDone()) {
            int distance = -scan.chunk().x();
            looks.add(distance);
            assertTrue(looks.size() < MANY_LOOKS, "the scan goes on");
            scan.advance(isEmpty.test(distance));
        }
        return looks;
    }

    @Test
    void anIslandIsLeftInwardsAndItsFirstChunkTaken() {
        ExitScan scan = new ExitScan(GATEWAY);
        assertEquals(List.of(64, 63, 62, 61, 62), scan(scan, distance -> distance < 62));
        assertEquals(new ChunkPos(-62, 0), scan.chunk());
    }

    @Test
    void theNextIslandIsFoundOutwards() {
        ExitScan scan = new ExitScan(GATEWAY);
        assertEquals(List.of(64, 65, 66, 67), scan(scan, distance -> distance < 67));
        assertEquals(new ChunkPos(-67, 0), scan.chunk());
    }

    @Test
    void withoutAnIslandItEndsAfterSixteenSteps() {
        ExitScan scan = new ExitScan(GATEWAY);
        assertEquals(17, scan(scan, _ -> true).size());
        assertEquals(new ChunkPos(-80, 0), scan.chunk());
    }

    @Test
    void withinOneLargeIslandItEndsAfterSixteenSteps() {
        ExitScan scan = new ExitScan(GATEWAY);
        assertEquals(17, scan(scan, _ -> false).size());
        assertEquals(new ChunkPos(-48, 0), scan.chunk());
    }

    /** It has no direction, so vanilla stays in the middle as well. */
    @Test
    void aGatewayInTheMiddleEndsToo() {
        ExitScan scan = new ExitScan(new BlockPos(0, 75, 0));
        assertEquals(17, scan(scan, _ -> true).size());
        assertEquals(new ChunkPos(0, 0), scan.chunk());
    }

    @Test
    void negativeDiagonalsRoundDown() {
        ExitScan scan = new ExitScan(new BlockPos(-30, 75, -40));
        // 1024 blocks in the direction (-0.6, -0.8), which is (-614.4, -819.2).
        assertEquals(new ChunkPos(-39, -52), scan.chunk());
    }
}
