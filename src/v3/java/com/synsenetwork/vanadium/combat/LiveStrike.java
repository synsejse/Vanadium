package com.synsenetwork.vanadium.combat;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * The vanilla objects of one strike. They stay the authority on who is hurt and how. Vanilla's own attack carries the
 * strike out, so damage, knockback, death, drops, statistics, advancements, sounds and other mods' events happen where
 * and as often as they always did.
 *
 * @param connection the player's at the click
 * @param victim     who was clicked on
 * @param item       what was in the main hand then
 * @param charge     what the click has used up
 */
record LiveStrike(ServerLevel level, ServerPlayer player, ServerGamePacketListenerImpl connection,
                  LivingEntity victim, Item item, float charge) implements StrikeHost {
    /** What vanilla allows beyond the player's own reach, because both sides see the target somewhere else. */
    private static final double REACH_TOLERANCE = 3.0;

    @Override
    public boolean isPossible() {
        if (this.player.isRemoved() || !this.player.isAlive() || this.player.isSpectator()
                || this.player.level() != this.level || this.player.connection != this.connection
                || this.victim.isRemoved() || !this.victim.isAlive() || this.victim.level() != this.level) {
            return false;
        }

        ItemStack held = this.player.getMainHandItem();
        return held.getItem() == this.item
                && this.level.getWorldBorder().isWithinBounds(this.victim.blockPosition())
                && this.player.isWithinAttackRange(held, this.victim.getBoundingBox(), REACH_TOLERANCE);
    }

    @Override
    public @Nullable Weapon weapon() {
        return Weapon.of(this.player);
    }

    @Override
    public @Nullable Target target() {
        return Target.of(this.victim, this.player.getMainHandItem().getDamageSource(this.player));
    }

    @Override
    public int targetTick() {
        return this.victim.tickCount;
    }

    @Override
    public void land(@Nullable Blow blow) {
        LandingBlow landing = new LandingBlow(this.charge, blow);
        AttackingPlayerAccess attacker = (AttackingPlayerAccess) this.player;
        StruckEntityAccess struck = (StruckEntityAccess) this.victim;
        attacker.vanadium$setStrike(landing);
        struck.vanadium$setLandingBlow(landing);
        try {
            this.player.attack(this.victim);
        } finally {
            struck.vanadium$setLandingBlow(null);
            attacker.vanadium$setStrike(null);
        }
    }
}
