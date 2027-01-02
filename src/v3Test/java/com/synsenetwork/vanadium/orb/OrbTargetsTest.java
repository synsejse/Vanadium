package com.synsenetwork.vanadium.orb;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

final class OrbTargetsTest {
    private static final UUID FIRST = new UUID(2, 1);
    private static final UUID SECOND = new UUID(2, 2);

    /** Just outside of the corner where the sections around zero meet, so that the player is in another one. */
    private static final Vec3 PLAYER = new Vec3(-0.5, -0.5, -0.5);

    @Test
    void aPlayerAttractsOrbsInAllSectionsInReach() {
        OrbTarget player = player(FIRST, PLAYER, true);
        OrbTargets targets = new OrbTargets(List.of(player));
        for (int x = -1; x <= 1; x += 2) {
            for (int y = -1; y <= 1; y += 2) {
                for (int z = -1; z <= 1; z += 2) {
                    assertEquals(player, targets.choose(PLAYER.add(4.0 * x, 4.0 * y, 4.0 * z), null));
                }
            }
        }
        assertNull(targets.choose(PLAYER.add(8.0, 0.0, 0.0), null), "vanilla doesn't count the edge itself");
        assertNull(targets.choose(PLAYER.add(6.0, 6.0, 0.0), null));
        assertNull(targets.choose(PLAYER.add(300.0, 0.0, 0.0), null));
    }

    @Test
    void anOrbKeepsItsPlayerUntilOutOfReach() {
        OrbTarget near = player(FIRST, PLAYER, true);
        OrbTarget far = player(SECOND, PLAYER.add(10.0, 0.0, 0.0), true);
        OrbTargets targets = new OrbTargets(List.of(near, far));
        Vec3 orb = PLAYER.add(3.0, 0.0, 0.0);

        assertEquals(near, targets.choose(orb, null));
        assertEquals(far, targets.choose(orb, SECOND));
        assertEquals(far, targets.choose(PLAYER.add(2.0, 0.0, 0.0), SECOND), "the edge counts for who is followed");
        assertEquals(near, targets.choose(PLAYER.add(1.5, 0.0, 0.0), SECOND));
    }

    @Test
    void aDeadPlayerGetsNoOtherOrbs() {
        OrbTarget dead = player(FIRST, PLAYER, false);
        OrbTarget alive = player(SECOND, PLAYER.add(5.0, 0.0, 0.0), true);
        OrbTargets targets = new OrbTargets(List.of(dead, alive));
        Vec3 orb = PLAYER.add(1.0, 0.0, 0.0);

        assertEquals(dead, targets.choose(orb, FIRST));
        assertNull(targets.choose(orb, null), "vanilla only asks the nearest");
        assertEquals(alive, targets.choose(PLAYER.add(4.0, 0.0, 0.0), null));
    }

    @Test
    void aPlayerWhoHasLeftIsForgotten() {
        assertNull(OrbTargets.NONE.choose(PLAYER, FIRST));
    }

    static OrbTarget player(UUID player, Vec3 position, boolean isAlive) {
        return new OrbTarget(player, position, position.add(0.0, 0.81, 0.0), isAlive);
    }
}
