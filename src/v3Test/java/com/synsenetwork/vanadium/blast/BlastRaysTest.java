package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.blast.BlastTargets.Verdict;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BlastRaysTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Weak, strong, wet and unbreakable, with air between them. */
    private static final List<Block> BLOCKS = List.of(Blocks.AIR, Blocks.AIR, Blocks.CAVE_AIR, Blocks.DIRT,
            Blocks.STONE, Blocks.GLASS, Blocks.WATER, Blocks.OBSIDIAN, Blocks.TNT, Blocks.SHORT_GRASS);

    private final BlastTerrain terrain = new BlastTerrain();
    private final BlastRays rays = BlastTerrain.rays();

    @Test
    void raysEndWhereVanillasDo() {
        Random random = new Random(1);
        // On section borders on both sides of the origin, and at both ends of the world.
        for (BlastOrigin origin : List.of(new BlastOrigin(0.0, 0.0, 0.0, 11), new BlastOrigin(-16.5, 64.06, 15.99, 12),
                new BlastOrigin(1000.2, BlastTerrain.MIN_Y + 1.5, -1000.7, 13),
                new BlastOrigin(-0.01, BlastTerrain.MAX_Y + 0.5, -32.0, -14))) {
            this.placeAround(origin, random);
            Map<BlockPos, Integer> expected = this.vanilla(origin);
            assertFalse(expected.isEmpty());
            assertEquals(expected, byPosition(this.trace(origin)), origin::toString);
        }
    }

    /** In air the rays get as far as they ever do, so this also holds if the reach is too short. */
    @Test
    void noRayGetsBeyondTheReach() {
        for (int seed = 0; seed < 20; seed++) {
            BlastOrigin origin = new BlastOrigin(15.99, 79.99, -0.01, seed);
            Map<BlockPos, Integer> reached = byPosition(this.trace(origin));
            assertEquals(this.vanilla(origin), reached);
            for (BlockPos pos : reached.keySet()) {
                assertTrue(pos.distChessboard(BlockPos.containing(origin.x(), origin.y(), origin.z()))
                        <= BlastRays.REACH);
            }
        }
    }

    @Test
    void theSameOriginHasTheSameBlastWhateverCameBefore() {
        this.terrain.place(new BlockPos(3, 64, 3), Blocks.STONE.defaultBlockState());
        BlastOrigin origin = new BlastOrigin(0.5, 64.5, 0.5, 5);
        BlastTargets first = this.trace(origin);
        this.trace(new BlastOrigin(40.5, 64.5, 0.5, 6));
        BlastTargets again = this.trace(origin);

        assertArrayEquals(first.positions(), again.positions());
        assertArrayEquals(first.stateIds(), again.stateIds());
    }

    /** Also for those that no ray gets through: if one goes, the blast reaches further. */
    @Test
    void blocksThatStopAllRaysAreMetButNotReached() {
        BlockPos wall = new BlockPos(0, 63, 0);
        BlastOrigin origin = new BlastOrigin(0.5, 64.5, 0.5, 7);
        this.terrain.place(wall, Blocks.OBSIDIAN.defaultBlockState());
        BlastTargets targets = this.trace(origin);

        assertFalse(targets.reachedPositions().contains(wall));
        assertEquals(Verdict.CURRENT, this.verdict(targets));
        this.terrain.place(wall, Blocks.AIR.defaultBlockState());
        assertEquals(Verdict.OPENED, this.verdict(targets));
    }

    /** The wall itself was air that the rays went through, and what is behind it hasn't changed. */
    @Test
    void aLateWallShieldsWhatIsBehindIt() {
        BlockPos behind = new BlockPos(0, 62, 0);
        this.terrain.place(behind, Blocks.DIRT.defaultBlockState());
        BlastOrigin origin = new BlastOrigin(0.5, 64.5, 0.5, 7);
        BlastTargets old = this.trace(origin);
        assertTrue(old.reachedPositions().contains(behind));

        for (BlockPos pos : BlockPos.betweenClosed(-1, 63, -1, 1, 63, 1)) {
            this.terrain.place(pos.immutable(), Blocks.OBSIDIAN.defaultBlockState());
        }
        assertEquals(Verdict.SHIELDED, this.verdict(old));
        BlastTargets again = this.trace(origin);
        assertEquals(Verdict.CURRENT, this.verdict(again));
        assertFalse(again.reachedPositions().contains(behind));
    }

    /** Or a blast that another one has opened the way for could destroy what vanilla would spare. */
    @Test
    void openedTerrainStillHasAllThatTheBlastReached() {
        Random random = new Random(2);
        BlastOrigin origin = new BlastOrigin(0.5, 64.5, 0.5, 8);
        this.placeAround(origin, random);
        BlastTargets old = this.trace(origin);

        for (BlockPos pos : old.reachedPositions()) {
            if (random.nextBoolean()) {
                this.terrain.place(pos, Blocks.AIR.defaultBlockState());
            }
        }
        assertEquals(Verdict.OPENED, this.verdict(old));
        assertTrue(new HashSet<>(this.trace(origin).reachedPositions()).containsAll(old.reachedPositions()));
    }

    @Test
    void aBlockInAnUnloadedChunkIsMissing() {
        BlastTargets targets = this.trace(new BlastOrigin(0.5, 64.5, 0.5, 9));
        assertEquals(Verdict.MISSING, targets.verdict(
                pos -> pos.getX() < 0 ? null : this.terrain.state(pos), BlastTerrain.MATERIALS));
    }

    @Test
    void missingTerrainEndsTheBlastAndIsAskedForOnce() {
        SectionPos missing = SectionPos.of(-1, 4, 0);
        this.terrain.takeAway(missing);

        assertNull(this.rays.trace(new BlastOrigin(0.5, 65.5, 8.5, 1), this.terrain));
        assertEquals(1, this.terrain.asked().stream().filter(missing::equals).count());
        // All others were looked at too, so that they are captured together.
        assertEquals(new HashSet<>(this.terrain.asked()).size(), this.terrain.asked().size());
        assertTrue(this.terrain.asked().contains(SectionPos.of(-1, 3, 0)));
    }

    /** Nothing behind a wall that holds may keep a blast waiting. */
    @Test
    void terrainThatNoRayReachesIsNotAskedFor() {
        for (BlockPos pos : BlockPos.betweenClosed(7, 63, 7, 9, 65, 9)) {
            this.terrain.place(pos.immutable(), Blocks.OBSIDIAN.defaultBlockState());
        }
        this.terrain.place(new BlockPos(8, 64, 8), Blocks.AIR.defaultBlockState());

        this.trace(new BlastOrigin(8.5, 64.5, 8.5, 1));
        assertEquals(new HashSet<>(List.of(SectionPos.of(0, 3, 0), SectionPos.of(0, 4, 0))),
                new HashSet<>(this.terrain.asked()));
    }

    private BlastTargets trace(BlastOrigin origin) {
        BlastTargets targets = this.rays.trace(origin, this.terrain);
        assertNotNull(targets);
        return targets;
    }

    private Verdict verdict(BlastTargets targets) {
        return targets.verdict(this.terrain::state, BlastTerrain.MATERIALS);
    }

    /** Random blocks in all of the blast's reach. */
    private void placeAround(BlastOrigin origin, Random random) {
        BlockPos center = BlockPos.containing(origin.x(), origin.y(), origin.z());
        for (BlockPos pos : BlockPos.betweenClosed(
                center.offset(-BlastRays.REACH, -BlastRays.REACH, -BlastRays.REACH),
                center.offset(BlastRays.REACH, BlastRays.REACH, BlastRays.REACH))) {
            if (pos.getY() >= BlastTerrain.MIN_Y && pos.getY() <= BlastTerrain.MAX_Y) {
                this.terrain.place(pos.immutable(), BLOCKS.get(random.nextInt(BLOCKS.size())).defaultBlockState());
            }
        }
    }

    /** What the blast reaches. */
    private static Map<BlockPos, Integer> byPosition(BlastTargets targets) {
        Map<BlockPos, Integer> byPosition = new HashMap<>();
        for (int i = 0; i < targets.reached(); i++) {
            assertNull(byPosition.put(BlockPos.of(targets.positions()[i]), targets.stateIds()[i]),
                    "a block came twice");
        }
        return byPosition;
    }

    /** {@code ServerExplosion.calculateExplodedPositions}, with its calculator, on this terrain. */
    private Map<BlockPos, Integer> vanilla(BlastOrigin origin) {
        ExplosionDamageCalculator calculator = new ExplosionDamageCalculator();
        RandomSource random = RandomSource.create(origin.seed());
        Map<BlockPos, Integer> reached = new HashMap<>();
        for (int xx = 0; xx < 16; xx++) {
            for (int yy = 0; yy < 16; yy++) {
                for (int zz = 0; zz < 16; zz++) {
                    if (xx != 0 && xx != 15 && yy != 0 && yy != 15 && zz != 0 && zz != 15) {
                        continue;
                    }

                    double xd = xx / 15.0F * 2.0F - 1.0F;
                    double yd = yy / 15.0F * 2.0F - 1.0F;
                    double zd = zz / 15.0F * 2.0F - 1.0F;
                    double d = Math.sqrt(xd * xd + yd * yd + zd * zd);
                    xd /= d;
                    yd /= d;
                    zd /= d;
                    float remainingPower = 4.0F * (0.7F + random.nextFloat() * 0.6F);
                    double xp = origin.x();
                    double yp = origin.y();
                    double zp = origin.z();
                    while (remainingPower > 0.0F) {
                        BlockPos pos = BlockPos.containing(xp, yp, zp);
                        BlockState block = this.terrain.state(pos);
                        if (pos.getY() < BlastTerrain.MIN_Y || pos.getY() > BlastTerrain.MAX_Y) {
                            break;
                        }

                        // It looks at nothing but the block and its fluid.
                        Optional<Float> resistance = calculator.getBlockExplosionResistance(null, null, pos, block,
                                block.getFluidState());
                        if (resistance.isPresent()) {
                            remainingPower -= (resistance.get() + 0.3F) * 0.3F;
                        }
                        if (remainingPower > 0.0F) {
                            reached.put(pos, Block.getId(block));
                        }

                        xp += xd * 0.3F;
                        yp += yd * 0.3F;
                        zp += zd * 0.3F;
                        remainingPower -= 0.22500001F;
                    }
                }
            }
        }
        return reached;
    }
}
