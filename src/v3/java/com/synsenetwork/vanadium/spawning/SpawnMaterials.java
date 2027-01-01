package com.synsenetwork.vanadium.spawning;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnPlacementTypes;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/**
 * What each block state means for a monster that spawns on the ground, so that a worker asks no block. Where the answer
 * depends on more than the state, such as the monster or a tag, it is yes: the host asks vanilla again. Any thread.
 */
final class SpawnMaterials {
    /** By block state id. */
    private final boolean[] ground;
    private final boolean[] open;

    /** The table keeps the arrays; each has an element per block state. */
    SpawnMaterials(boolean[] ground, boolean[] open) {
        this.ground = ground;
        this.open = open;
    }

    /** Of all registered blocks. Once the registries are frozen. */
    static SpawnMaterials ofRegisteredBlocks() {
        List<EntityType<?>> monsters = new ArrayList<>();
        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            if (type.getCategory() == MobCategory.MONSTER
                    && SpawnPlacements.getPlacementType(type) == SpawnPlacementTypes.ON_GROUND) {
                monsters.add(type);
            }
        }

        boolean[] ground = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
        boolean[] open = new boolean[ground.length];
        for (int id = 0; id < ground.length; id++) {
            BlockState state = Block.stateById(id);
            boolean dynamic = state.getBlock().hasDynamicShape();
            ground[id] = dynamic || carriesAny(state, monsters);
            open[id] = state.getFluidState().isEmpty() && !state.isSignalSource()
                    && (dynamic || !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        }
        return new SpawnMaterials(ground, open);
    }

    private static boolean carriesAny(BlockState state, List<EntityType<?>> monsters) {
        if (state.isAir()) {
            return false;
        }
        for (EntityType<?> type : monsters) {
            if (state.isValidSpawn(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, type)) {
                return true;
            }
        }
        return false;
    }

    /** Whether some monster may spawn on top of the block. */
    boolean isGround(int stateId) {
        return this.ground[stateId];
    }

    /** Whether the feet or the head of some monster may be in the block when it spawns. */
    boolean isOpen(int stateId) {
        return this.open[stateId];
    }
}
