package com.synsenetwork.vanadium.player;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;

import java.util.Optional;

/**
 * What vanilla's {@code findSupportingBlock} finds for a player on the ground at the end of a move. Only true with the
 * terrain of the {@link SolvedMove}.
 *
 * @param area    the thin box below the player's feet in which vanilla looks
 * @param support the block that holds the player, or empty if there is certainly none
 */
public record Footing(AABB area, Optional<BlockPos> support) {
}
