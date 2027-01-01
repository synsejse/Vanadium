package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.PotentialCalculator;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The potential of the charges, against vanilla's sum over all of them. */
final class ChargeFieldTest {
    private static final double CHARGE = 0.7;
    private static final double ROUNDING = 1e-9;

    private final Long2ObjectOpenHashMap<MobCharge[]> columns = new Long2ObjectOpenHashMap<>();
    private final PotentialCalculator vanilla = new PotentialCalculator();

    /** Within 64 blocks, on both sides of the origin. */
    @Test
    void nearbyChargesCountOneByOne() {
        Random random = new Random(3);
        for (int i = 0; i < 40; i++) {
            this.add(random.nextInt(-64, 64), random.nextInt(0, 100), random.nextInt(-64, 64));
        }
        BlockPos pos = new BlockPos(-5, 120, 7);
        assertEquals(this.vanilla.getPotentialEnergyChange(pos, CHARGE), this.energyAt(pos), ROUNDING);
    }

    /** A pack of a few blocks is as good as one charge in its middle. */
    @Test
    void distantPackCountsAsOneCharge() {
        for (int i = 0; i < 10; i++) {
            this.add(1000 + i, 64, -1000 - i);
        }
        BlockPos pos = new BlockPos(0, 64, 0);
        double expected = this.vanilla.getPotentialEnergyChange(pos, CHARGE);
        assertEquals(expected, this.energyAt(pos), expected * 0.001);
    }

    @Test
    void nothingSpawnsInsideAChargedMob() {
        this.add(-1, 64, -1);
        assertEquals(Double.POSITIVE_INFINITY, this.energyAt(new BlockPos(-1, 64, -1)));
        // For a type without costs, where infinity times 0 would be no number.
        assertEquals(0, new SpawnPotential(ChargeField.of(this.columns))
                .getPotentialEnergyChange(new BlockPos(-1, 64, -1), 0));
    }

    @Test
    void laterSpawnsAddToTheField() {
        this.add(10, 64, 10);
        SpawnPotential potential = new SpawnPotential(ChargeField.of(this.columns));
        potential.addCharge(new BlockPos(0, 64, 10), CHARGE);
        this.vanilla.addCharge(new BlockPos(0, 64, 10), CHARGE);
        BlockPos pos = new BlockPos(5, 64, 5);
        double expected = this.vanilla.getPotentialEnergyChange(pos, CHARGE);
        assertTrue(expected > 0);
        assertEquals(expected, potential.getPotentialEnergyChange(pos, CHARGE), ROUNDING);
    }

    @Test
    void emptyFieldHasNoPotential() {
        assertEquals(0, this.energyAt(BlockPos.ZERO));
    }

    private void add(int x, int y, int z) {
        long chunk = ChunkPos.pack(x >> 4, z >> 4);
        MobCharge[] before = this.columns.get(chunk);
        int size = before == null ? 0 : before.length;
        MobCharge[] charges = new MobCharge[size + 1];
        if (before != null) {
            System.arraycopy(before, 0, charges, 0, size);
        }
        charges[size] = new MobCharge(x, y, z, CHARGE);
        this.columns.put(chunk, charges);
        this.vanilla.addCharge(new BlockPos(x, y, z), CHARGE);
    }

    private double energyAt(BlockPos pos) {
        return new SpawnPotential(ChargeField.of(this.columns)).getPotentialEnergyChange(pos, CHARGE);
    }
}
