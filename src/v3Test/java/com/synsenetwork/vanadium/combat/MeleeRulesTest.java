package com.synsenetwork.vanadium.combat;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The expected numbers are worked out by hand from vanilla's formulas. */
final class MeleeRulesTest {
    private static final int TICK = 100;
    private static final double EXACT = 1.0E-6;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Attacker SWORD = new Attacker(new Weapon(Items.DIAMOND_SWORD, 7.0F, 0.0F), false);
    private static final Target COW = new Target(10.0F, 0.0F, 0, 0.0F, 0.0, 0.0F, 0);

    private static Swing swing(float charge, boolean sprinting, boolean falling) {
        // Two blocks west of the target, and looking south.
        return new Swing(charge, sprinting, falling, true, 0.0F, Vec3.ZERO, new Vec3(2, 0, 0), TICK);
    }

    private static Blow hit(Target target) {
        return MeleeRules.decide(swing(1.0F, false, false), SWORD, target, 0);
    }

    private static Target cooling(float lastHurt, int ticksLeft) {
        return new Target(10.0F, 0.0F, 0, 0.0F, 0.0, lastHurt, TICK + ticksLeft);
    }

    @Test
    void theChargeScalesTheDamage() {
        assertEquals(7.0F, hit(COW).damage());
        assertEquals(1.4F, MeleeRules.decide(swing(0.0F, false, false), SWORD, COW, 0).damage(), EXACT);
        assertEquals(2.8F, MeleeRules.decide(swing(0.5F, false, false), SWORD, COW, 0).damage(), EXACT);
        assertEquals(3.0F, hit(COW).after().health());
    }

    @Test
    void onlyAChargedHitIsCriticalOrSweeps() {
        Blow critical = MeleeRules.decide(swing(1.0F, false, true), SWORD, COW, 0);
        assertTrue(critical.critical());
        assertFalse(critical.sweep());
        assertEquals(10.5F, critical.damage());
        assertEquals(0.0F, critical.after().health());
        assertTrue(hit(COW).sweep());

        Blow weak = MeleeRules.decide(swing(0.9F, true, true), SWORD, COW, 0);
        assertFalse(weak.critical() || weak.sweep() || weak.sprintHit());
    }

    /** A strike that the live player doesn't know of yet can have ended the sprint of the next. */
    @Test
    void aSprintCountsOnce() {
        Blow first = MeleeRules.decide(swing(1.0F, true, false), SWORD, COW, 0);
        assertTrue(first.sprintHit());
        assertFalse(first.sweep());
        Push extra = Objects.requireNonNull(first.extraPush());
        assertEquals(0.5, extra.power(), EXACT);
        // To the south, where the attacker looks.
        assertEquals(0.5, extra.apply(Vec3.ZERO, false).z, EXACT);

        Blow second = MeleeRules.decide(swing(1.0F, true, false), SWORD.withSprintSpent(), COW, 0);
        assertFalse(second.sprintHit());
        assertNull(second.extraPush());
    }

    @Test
    void theCooldownLeavesOnlyTheDifference() {
        Blow weaker = hit(cooling(7.0F, 11));
        assertEquals(Impact.NONE, weaker.impact());
        assertSame(weaker.before(), weaker.after());
        assertNull(weaker.push());

        Blow stronger = hit(cooling(5.0F, 20));
        assertEquals(Impact.DIFFERENCE, stronger.impact());
        assertEquals(8.0F, stronger.after().health());
        assertEquals(7.0F, stronger.after().lastHurt());
        assertEquals(TICK + 20, stronger.after().cooldownEnd());
        assertNull(stronger.push());

        assertEquals(Impact.FULL, hit(cooling(7.0F, 10)).impact());
    }

    @Test
    void aFullHitBeginsACooldownAndAThrow() {
        Blow blow = hit(COW);
        assertEquals(TICK + Target.HURT_COOLDOWN, blow.after().cooldownEnd());
        assertEquals(Impact.NONE, blow.after().impactOf(7.0F, TICK));

        Push push = Objects.requireNonNull(blow.push());
        Vec3 onGround = push.apply(new Vec3(0.2, 0, 0.1), true);
        assertEquals(0.5, onGround.x, EXACT);
        assertEquals(0.4, onGround.y, EXACT);
        assertEquals(0.05, onGround.z, EXACT);
        assertEquals(-0.3, push.apply(new Vec3(0, -0.3, 0), false).y, EXACT);
    }

    @Test
    void resistanceWeakensTheThrowAndCanEndIt() {
        Target half = new Target(10.0F, 0.0F, 0, 0.0F, 0.5, 0.0F, 0);
        assertEquals(0.2, Objects.requireNonNull(hit(half).push()).power(), EXACT);
        Target all = new Target(10.0F, 0.0F, 0, 0.0F, 1.0, 0.0F, 0);
        assertTrue(Objects.requireNonNull(hit(all).push()).isResisted());
    }

    /** Vanilla's random numbers decide there, which no worker may touch. */
    @Test
    void theDirectionIsLeftToVanillaInTheSamePlace() {
        Swing inside = new Swing(1.0F, false, false, false, 0.0F, Vec3.ZERO, Vec3.ZERO, TICK);
        Blow blow = MeleeRules.decide(inside, SWORD, COW, 0);
        assertNull(blow.push());
        assertEquals(7.0F, blow.dealt());
    }

    @Test
    void armorAndAbsorptionTakeTheirParts() {
        // Of 10 points of armour 7 / 2 are broken through, and each of the other 6.5 takes off a 25th.
        Target armored = new Target(10.0F, 0.0F, 10, 0.0F, 0.0, 0.0F, 0);
        assertEquals(7.0F * (1.0F - 6.5F / 25.0F), hit(armored).dealt(), EXACT);

        Target absorbing = new Target(10.0F, 4.0F, 0, 0.0F, 0.0, 0.0F, 0);
        assertEquals(7.0F, hit(absorbing).after().health());
        assertEquals(0.0F, hit(absorbing).after().absorption());
        Target shielded = new Target(10.0F, 20.0F, 0, 0.0F, 0.0, 0.0F, 0);
        assertEquals(10.0F, hit(shielded).after().health());
        assertEquals(13.0F, hit(shielded).after().absorption());
    }

    /** A zombie's own armour, and a player's in diamond, whose toughness keeps more of it against the hit. */
    @Test
    void naturalArmorAndToughnessCount() {
        Target zombie = new Target(20.0F, 0.0F, 2, 0.0F, 0.0, 0.0F, 0);
        // 7 / 2 would break through all of it, but a fifth always stays.
        assertEquals(7.0F * (1.0F - 0.4F / 25.0F), hit(zombie).dealt(), EXACT);
        Target diamond = new Target(20.0F, 0.0F, 20, 8.0F, 0.0, 0.0F, 0);
        assertEquals(7.0F * (1.0F - 18.25F / 25.0F), hit(diamond).dealt(), EXACT);
    }

    @Test
    void theDeadAreNotHitAgain() {
        Blow killing = hit(new Target(5.0F, 0.0F, 0, 0.0F, 0.0, 0.0F, 0));
        assertEquals(0.0F, killing.after().health());
        assertFalse(hit(killing.after()).hurts());
    }

    @Test
    void aBlowOnlyCountsForWhatItWasDecidedFor() {
        Blow blow = hit(COW);
        assertTrue(blow.isFor(SWORD.weapon(), COW, TICK + 1));
        assertFalse(blow.isFor(null, COW, TICK));
        assertFalse(blow.isFor(SWORD.weapon(), null, TICK));
        assertFalse(blow.isFor(new Weapon(Items.DIAMOND_SWORD, 10.0F, 0.0F), COW, TICK));
        assertFalse(blow.isFor(SWORD.weapon(), new Target(9.0F, 0.0F, 0, 0.0F, 0.0, 0.0F, 0), TICK));
        assertFalse(blow.isFor(SWORD.weapon(), new Target(10.0F, 0.0F, 2, 0.0F, 0.0, 0.0F, 0), TICK));
        // Somebody else hit it just as hard, and something healed it.
        assertFalse(blow.isFor(SWORD.weapon(), new Target(10.0F, 0.0F, 0, 0.0F, 0.0, 0.0F, TICK + 20), TICK));
        assertNotNull(blow.push());
    }
}
