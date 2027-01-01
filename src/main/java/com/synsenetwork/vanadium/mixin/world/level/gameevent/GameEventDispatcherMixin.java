package com.synsenetwork.vanadium.mixin.world.level.gameevent;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.GameEventDispatcher;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;

/**
 * Sculk catalysts hear a death after the listener registries have been visited, outside their monitors, and several
 * entity ticks can reach one catalyst at once. All other listeners hear inside the monitor of their registry. Catalysts
 * ignore every other event. No scope is opened for those, since it would let others at the entity that causes the
 * event: a burning item, which has just taken its last damage, could still be picked up.
 */
@Mixin(GameEventDispatcher.class)
public abstract class GameEventDispatcherMixin {
    @WrapMethod(method = "handleGameEventMessagesInQueue")
    private void vanadium$deliver(List<GameEvent.ListenerInfo> messages, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && messages.getFirst().gameEvent().is(GameEvent.ENTITY_DIE.key())
                && vanadium.interactions().enterShared(Interactions.Write.EVENT);
        try {
            original.call(messages);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
