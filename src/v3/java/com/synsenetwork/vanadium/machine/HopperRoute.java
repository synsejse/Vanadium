package com.synsenetwork.vanadium.machine;

import net.minecraft.world.Container;
import org.jspecify.annotations.Nullable;

/**
 * The live containers that a hopper moves items between, as the server thread has just found them. Positions are
 * packed block positions.
 *
 * @param source the container above, or null if none is there. Then {@code sourcePosition} means nothing
 */
record HopperRoute(long hopperPosition, Container hopper, long destinationPosition, Container destination,
                   long sourcePosition, @Nullable Container source) {
}
