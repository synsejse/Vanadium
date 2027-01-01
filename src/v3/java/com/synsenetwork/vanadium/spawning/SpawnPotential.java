package com.synsenetwork.vanadium.spawning;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.PotentialCalculator;

/**
 * Vanilla's spawn costs over the charges of a census. Vanilla's own list has only what came after it. Server thread.
 */
final class SpawnPotential extends PotentialCalculator {
    private final ChargeField field;

    SpawnPotential(ChargeField field) {
        this.field = field;
    }

    void add(MobCharge charge) {
        this.addCharge(new BlockPos(charge.x(), charge.y(), charge.z()), charge.charge());
    }

    @Override
    public double getPotentialEnergyChange(BlockPos pos, double charge) {
        // Where a mob stands the potential is infinite, and no charge would make that no number.
        if (charge == 0) {
            return 0;
        }
        return super.getPotentialEnergyChange(pos, charge)
                + this.field.potentialAt(pos.getX(), pos.getY(), pos.getZ()) * charge;
    }
}
