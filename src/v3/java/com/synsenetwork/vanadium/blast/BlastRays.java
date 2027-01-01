package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Finds the blocks that the blast of a primed TNT reaches, with the rays and the arithmetic of vanilla's
 * {@code ServerExplosion.calculateExplodedPositions}, on captured terrain. Its work is bounded: 1352 rays of at most
 * 24 steps. Keeps its tables for the next blast, so it belongs to one worker.
 */
final class BlastRays {
    /** The only power it traces: what TNT has unless a command or a mod says otherwise. */
    static final float POWER = 4.0F;

    /** No ray gets further, in blocks: the strongest begins with 5.2 and loses 0.225 per step of 0.3 blocks. */
    static final int REACH = 7;

    /** Rays go through the surface of a cube of so many points along each axis. */
    private static final int GRID = 16;
    private static final float STEP = 0.3F;
    private static final float LOSS_PER_STEP = 0.22500001F;

    /** {@link #REACH} touches at most two sections along each axis. */
    private static final int SECTIONS = 8;

    /** The lowest bit in {@link #met}. */
    private static final int REACHED = 1;

    private final BlastMaterials materials;
    private final int minY;
    private final int maxY;

    private final SingleThreadedRandomSource random = new SingleThreadedRandomSource(0);

    /**
     * By packed block position, in the order in which the rays got there: twice the state id that they met, and
     * {@link #REACHED} if one of them had strength left in the block.
     */
    private final Long2IntLinkedOpenHashMap met = new Long2IntLinkedOpenHashMap();

    /** By the lowest bit of each section coordinate. Null for what no ray has asked for yet or what is missing. */
    private final @Nullable TerrainSection[] sections = new TerrainSection[SECTIONS];
    private final boolean[] missing = new boolean[SECTIONS];

    /**
     * @param minY the lowest block of the world
     * @param maxY the highest block of the world
     */
    BlastRays(BlastMaterials materials, int minY, int maxY) {
        this.materials = materials;
        this.minY = minY;
        this.maxY = maxY;
    }

    /**
     * The blocks that the rays meet, or null if one came to missing terrain. Then the view has been asked for all
     * sections that are known to be missing, each once.
     */
    @Nullable BlastTargets trace(BlastOrigin origin, TerrainView terrain) {
        this.random.setSeed(origin.seed());
        this.met.clear();
        Arrays.fill(this.sections, null);
        Arrays.fill(this.missing, false);

        boolean complete = true;
        for (int x = 0; x < GRID; x++) {
            for (int y = 0; y < GRID; y++) {
                for (int z = 0; z < GRID; z++) {
                    if (isOnSurface(x) || isOnSurface(y) || isOnSurface(z)) {
                        complete &= this.follow(origin, direction(x), direction(y), direction(z), terrain);
                    }
                }
            }
        }
        // Lets go of the images.
        Arrays.fill(this.sections, null);
        return complete ? this.targets() : null;
    }

    private BlastTargets targets() {
        long[] positions = new long[this.met.size()];
        int[] stateIds = new int[positions.length];
        int reached = 0;
        int firstStopper = positions.length;
        ObjectIterator<Long2IntMap.Entry> entries = this.met.long2IntEntrySet().fastIterator();
        while (entries.hasNext()) {
            Long2IntMap.Entry entry = entries.next();
            int value = entry.getIntValue();
            int index = (value & REACHED) != 0 ? reached++ : --firstStopper;
            positions[index] = entry.getLongKey();
            stateIds[index] = value >> 1;
        }
        return new BlastTargets(positions, stateIds, reached);
    }

    private static boolean isOnSurface(int point) {
        return point == 0 || point == GRID - 1;
    }

    /** In floats as vanilla, or some rays would take another way. */
    private static double direction(int point) {
        return point / (GRID - 1.0F) * 2.0F - 1.0F;
    }

    /** One ray. False if it came to missing terrain. */
    private boolean follow(BlastOrigin origin, double towardsX, double towardsY, double towardsZ,
                           TerrainView terrain) {
        double length = Math.sqrt(towardsX * towardsX + towardsY * towardsY + towardsZ * towardsZ);
        double stepX = towardsX / length * STEP;
        double stepY = towardsY / length * STEP;
        double stepZ = towardsZ / length * STEP;
        double x = origin.x();
        double y = origin.y();
        double z = origin.z();

        float power = POWER * (0.7F + this.random.nextFloat() * 0.6F);
        while (power > 0.0F) {
            int blockX = Mth.floor(x);
            int blockY = Mth.floor(y);
            int blockZ = Mth.floor(z);
            if (blockY < this.minY || blockY > this.maxY) {
                return true;
            }
            TerrainSection section = this.section(terrain, blockX, blockY, blockZ);
            if (section == null) {
                return false;
            }

            long position = BlockPos.asLong(blockX, blockY, blockZ);
            int stateId = section.stateId(blockX, blockY, blockZ);
            power -= this.materials.loss(stateId);
            if (power > 0.0F) {
                this.met.put(position, stateId << 1 | REACHED);
            } else {
                // Another ray may have got further into it.
                this.met.putIfAbsent(position, stateId << 1);
            }

            x += stepX;
            y += stepY;
            z += stepZ;
            power -= LOSS_PER_STEP;
        }
        return true;
    }

    private @Nullable TerrainSection section(TerrainView terrain, int blockX, int blockY, int blockZ) {
        int sectionX = SectionPos.blockToSectionCoord(blockX);
        int sectionY = SectionPos.blockToSectionCoord(blockY);
        int sectionZ = SectionPos.blockToSectionCoord(blockZ);
        int index = (sectionX & 1) << 2 | (sectionY & 1) << 1 | sectionZ & 1;
        TerrainSection section = this.sections[index];
        if (section == null && !this.missing[index]) {
            section = terrain.section(sectionX, sectionY, sectionZ);
            this.sections[index] = section;
            this.missing[index] = section == null;
        }
        return section;
    }
}
