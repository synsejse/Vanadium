package com.synsenetwork.vanadium.combat;

import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/** What a strike needs of the player who attacks. Server thread. */
public interface AttackingPlayerAccess {
    /** Whether a charged hit would be critical now. */
    boolean vanadium$canCritical(Entity target);

    /** Whether a charged hit that is neither critical nor a sprinting one would hit others, too, now. */
    boolean vanadium$canSweep();

    /** The strike that the player's next attack carries out, or null once that is over. */
    void vanadium$setStrike(@Nullable LandingBlow strike);
}
