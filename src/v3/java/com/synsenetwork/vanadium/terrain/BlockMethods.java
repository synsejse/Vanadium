package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Which of vanilla's methods a block's class leaves as they are, so that a mod's block that does something is never
 * taken for one that doesn't. For the tables that workers read, which ask once per state while they are made. Any
 * thread.
 *
 * @param keepsShape   whether it collides as vanilla's block does, with a shape that follows from its state
 * @param ignoresTouch whether it does nothing to an entity inside it. Its fluid may
 * @param ignoresStep  whether it does nothing to an entity that stands on it
 */
public record BlockMethods(boolean keepsShape, boolean ignoresTouch, boolean ignoresStep) {
    /** The methods of a class never change, unlike tags. */
    private static final ClassValue<BlockMethods> BY_CLASS = new ClassValue<>() {
        @Override
        protected BlockMethods computeValue(Class<?> type) {
            return new BlockMethods(
                    inherits(type, BlockBehaviour.class, "getCollisionShape", BlockState.class, BlockGetter.class,
                            BlockPos.class, CollisionContext.class),
                    inherits(type, BlockBehaviour.class, "entityInside", BlockState.class, Level.class,
                            BlockPos.class, Entity.class, InsideBlockEffectApplier.class, boolean.class),
                    inherits(type, Block.class, "stepOn", Level.class, BlockPos.class, BlockState.class,
                            Entity.class));
        }
    };

    public static BlockMethods of(Block block) {
        return BY_CLASS.get(block.getClass());
    }

    /** Whether a block's class leaves the method of {@code owner}, one of its superclasses, as it is. */
    private static boolean inherits(Class<?> block, Class<?> owner, String method, Class<?>... parameters) {
        for (Class<?> type = block; type != owner; type = type.getSuperclass()) {
            try {
                type.getDeclaredMethod(method, parameters);
                return false;
            } catch (NoSuchMethodException _) {
                // Its superclass may have it.
            } catch (NoClassDefFoundError _) {
                // A mod's block that mentions a class of the client can't be looked at. Vanilla handles it.
                return false;
            }
        }
        return true;
    }
}
