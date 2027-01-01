package com.synsenetwork.vanadium.interest;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * Whether entities of a class leave {@link Entity#broadcastToPlayer} as it is, which shows them to everybody. A
 * player's doesn't, and a mod's may not.
 */
final class ShownToAll extends ClassValue<Boolean> {
    @Override
    protected Boolean computeValue(Class<?> type) {
        try {
            return type.getMethod("broadcastToPlayer", ServerPlayer.class).getDeclaringClass() == Entity.class;
        } catch (NoSuchMethodException e) {
            throw new IllegalArgumentException(type + " is no entity", e);
        } catch (NoClassDefFoundError _) {
            // A mod's class can name one that only clients have. Asking it every time is right for any class.
            return false;
        }
    }
}
