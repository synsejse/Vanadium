package com.synsenetwork.vanadium.live;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.UUID;

/**
 * One thing that a {@link TestClient} was told, in the order of its connection. Entities go by their network ID, and
 * positions are absolute.
 */
public sealed interface Observation {
    /** Another entity came into view. The client's own player never does. */
    record EntitySpawned(int entity, UUID uuid, EntityType<?> type, Vec3 position, Vec3 movement)
            implements Observation {
    }

    /**
     * An entity went to this position. Turning alone is no move.
     *
     * @param absolute whether the position was sent as it is, and not relative to the last one
     */
    record EntityMoved(int entity, Vec3 position, boolean onGround, boolean absolute) implements Observation {
    }

    /** The server set an entity down somewhere else, with a packet for teleports. */
    record EntityTeleported(int entity, Vec3 position, Vec3 movement, boolean onGround) implements Observation {
    }

    /** An entity got this velocity, in blocks per tick. It can be the client's own player, such as when it is hit. */
    record EntityMotion(int entity, Vec3 movement) implements Observation {
    }

    record EntityRemoved(int entity) implements Observation {
    }

    /**
     * The server spoke of an entity that this client doesn't have. Vanilla's client ignores that.
     *
     * @param packet the type of the packet that did
     */
    record UnknownEntity(int entity, String packet) implements Observation {
    }

    /**
     * An entity picked up an item, an arrow or an experience orb. The picked up one is removed separately.
     *
     * @param amount how many items of the stack it took
     */
    record ItemTaken(int item, int collector, int amount) implements Observation {
    }

    /** A block changed after its chunk was sent, alone or with others of its section. */
    record BlockChanged(BlockPos block, BlockState state) implements Observation {
    }

    /** The server has dealt with all of the client's block actions up to this sequence number. */
    record ActionsAcknowledged(int sequence) implements Observation {
    }

    /** The server placed the client's own player, on joining, on a teleport or to correct a move. */
    record PlayerPlaced(int teleport, PositionMoveRotation placement) implements Observation {
    }

    /** The server opened a menu. Like all about menus, only for who {@linkplain TestClient#watchMenus watches} them. */
    record MenuOpened(int menu, MenuType<?> type) implements Observation {
    }

    /**
     * All that is in a menu, as on its opening and after a click with an outdated state number.
     *
     * @param menu 0 for the player's own inventory
     */
    record MenuContents(int menu, int state, List<ItemStack> slots, ItemStack cursor) implements Observation {
    }

    /** @param menu 0 for the player's own inventory */
    record MenuSlotChanged(int menu, int state, int slot, ItemStack stack) implements Observation {
    }

    /** The server corrected what is on the cursor. That has no state number. */
    record CursorChanged(ItemStack stack) implements Observation {
    }

    /** The server closed the menu. */
    record MenuClosed(int menu) implements Observation {
    }
}
