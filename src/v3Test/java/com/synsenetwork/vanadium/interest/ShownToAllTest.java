package com.synsenetwork.vanadium.interest;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.item.ItemEntity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That {@link ShownToAll} knows whose class has a say in who sees them. No class is initialized. */
final class ShownToAllTest {
    private final ShownToAll shownToAll = new ShownToAll();

    @Test
    void leavesPlayersTheirChoice() {
        assertFalse(this.shownToAll.get(ServerPlayer.class));
    }

    @Test
    void knowsThatOthersHaveNone() {
        assertTrue(this.shownToAll.get(Cow.class));
        assertTrue(this.shownToAll.get(ItemEntity.class));
    }
}
