package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Lets the players of one level hit mobs and each other in turns of their own. A click copies the attacker and the
 * target into published state, a worker works out the blow on top of all others that are open there, and
 * {@link #settle} has vanilla's attack carry it out once, if both are still as the turn had them. If the target has
 * changed since, vanilla works the blow out itself. If they can't meet any more, nothing happens.
 *
 * <p>Covers unenchanted hands, tools and swords against grown pigs, cows, sheep, chickens and zombies without
 * equipment, and against players in survival whose own equipment is unenchanted ({@link Weapon}, {@link Target}). Two
 * players who hit each other have a turn each, and neither waits for the other's. Others that a sword sweeps are
 * vanilla's, and so is everything else. Like all players' turns, these also run during {@code /tick freeze}. One per
 * level, which closes it. Server thread, except {@link #progress}.
 */
public final class CombatTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Where in the tick vanilla's attack asks for the charge, in ticks. */
    private static final float CHARGE_OFFSET = 0.5F;

    private final ServerLevel level;
    private final PublishedCombat published;

    /** Those who hit something since they came. By object: a player who respawns is another one. */
    private final Map<ServerPlayer, AttackerTurn> attackers = new IdentityHashMap<>();

    private boolean warnedOfFullPool;
    private boolean closed;

    /** @param dimension the server's number for this level in the keys of its slots */
    public CombatTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.published = new PublishedCombat(dimension, server.publications(), server.hostPublisher(),
                server.turns());
    }

    /** For tests: every strike from now on passes this gate. */
    public void setGate(CombatGate gate) {
        this.checkHost();
        this.published.setGate(gate);
    }

    /**
     * In place of {@code ServerPlayer.attack} for a click that vanilla has accepted. False if vanilla has to do it now,
     * after all earlier strikes of the player.
     */
    public boolean strike(ServerPlayer player, Entity target) {
        this.checkHost();
        if (this.closed) {
            return false;
        }
        if (this.open(player, target)) {
            // The click uses the charge up, whatever becomes of the strike. The client's punch does it again.
            player.onAttack();
            return true;
        }

        this.settleAll(player);
        // An earlier strike can have run a command that separated them.
        return player.isRemoved() || player.level() != this.level || target.isRemoved();
    }

    private boolean open(ServerPlayer player, Entity entity) {
        if (player.getClass() != ServerPlayer.class || !player.gameMode.isSurvival()) {
            return false;
        }
        DamageSource source = player.getMainHandItem().getDamageSource(player);
        Target target = Target.of(entity, source);
        Weapon weapon = target == null ? null : Weapon.of(player);
        if (weapon == null || !isOrdinary(source)) {
            return false;
        }

        AttackerTurn attacker = this.attackers.get(player);
        if (attacker == null) {
            attacker = this.published.join(player.getUUID(), weapon);
            if (attacker == null) {
                if (!this.warnedOfFullPool) {
                    this.warnedOfFullPool = true;
                    LOGGER.warn("No turn available for a player's attacks. Minecraft resolves them until one is free");
                }
                return false;
            }
            this.attackers.put(player, attacker);
        }

        AttackingPlayerAccess access = (AttackingPlayerAccess) player;
        Swing swing = new Swing(player.getAttackStrengthScale(CHARGE_OFFSET), player.isSprinting(),
                access.vanadium$canCritical(entity), access.vanadium$canSweep(), player.getYRot(), player.position(),
                entity.position(), entity.tickCount);
        LiveStrike live = new LiveStrike(this.level, player, player.connection, (LivingEntity) entity,
                weapon.item(), swing.charge());
        return this.published.submit(attacker, weapon, entity.getUUID(), target, swing, live);
    }

    /** Whether no data pack has given the players' attacks a meaning that {@link MeleeRules} doesn't know. */
    private static boolean isOrdinary(DamageSource source) {
        return !source.is(DamageTypeTags.BYPASSES_COOLDOWN) && !source.is(DamageTypeTags.BYPASSES_ARMOR)
                && !source.is(DamageTypeTags.NO_KNOCKBACK) && !source.is(DamageTypeTags.IS_FREEZING)
                && !source.is(DamageTypeTags.DAMAGES_HELMET) && !source.scalesWithDifficulty();
    }

    /** Has the live targets hit by what the turns have decided. Once per tick, before the level's entities move. */
    public void settle() {
        this.checkHost();
        if (!this.closed) {
            this.published.settle();
        }
    }

    /**
     * Ends the player's open strikes now, decided or not. Before anything else of theirs that depends on them or that
     * they depend on, such as another item in the hand.
     */
    public void settleAll(ServerPlayer player) {
        this.checkHost();
        AttackerTurn attacker = this.attackers.get(player);
        if (attacker != null) {
            this.published.settleAll(attacker);
        }
    }

    /**
     * Ends the strikes of a player who disconnects, and then those on them, decided or not. Vanilla hit at the clicks,
     * so nobody escapes a hit by leaving. Before the player is saved.
     */
    public void settleBeforeLeaving(ServerPlayer player) {
        this.settleAll(player);
        this.published.settleAgainst(player.getUUID());
    }

    /** When an entity leaves the level's loaded entities. Attackers matter: a target is looked at when it is hit. */
    public void remove(Entity entity) {
        this.checkHost();
        if (entity instanceof ServerPlayer player) {
            AttackerTurn attacker = this.attackers.remove(player);
            if (attacker != null) {
                this.published.leave(attacker);
            }
        }
    }

    /** Any thread. */
    public CombatProgress progress() {
        return this.published.progress();
    }

    /**
     * Carries out what is decided, and drops the rest. Before vanilla saves the players and the level, and while the
     * players are still in it. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.checkHost();
        this.closed = true;
        this.published.close();
        this.attackers.clear();
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("only the server thread may touch live players and mobs, not "
                    + Thread.currentThread().getName());
        }
    }
}
