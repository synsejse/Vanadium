package com.synsenetwork.vanadium.fluid;

import net.minecraft.world.level.material.Fluid;

/**
 * One scheduled tick of a fluid that is due and not done. Any thread.
 *
 * @param position packed block position
 * @param type     what was scheduled. Vanilla ignores the tick if another fluid is there, source and flowing included
 * @param refusals how many results for it were thrown away one after the other
 */
record Flow(long position, Fluid type, int refusals) {
}
