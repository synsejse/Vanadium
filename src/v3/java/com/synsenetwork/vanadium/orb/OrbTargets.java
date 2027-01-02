package com.synsenetwork.vanadium.orb;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The players of one level at one moment, by the sections in which an orb can be that one of them attracts. An orb so
 * looks at the players around it only, however many there are elsewhere. Never changes once it is made. Any thread.
 */
final class OrbTargets {
    static final OrbTargets NONE = new OrbTargets(List.of());

    /** How far from an orb a player attracts it, in blocks. Less than a section, so a player is in at most eight. */
    static final double REACH = 8.0;

    /** By packed section position, each in the level's order. */
    private final Long2ObjectOpenHashMap<List<OrbTarget>> bySection = new Long2ObjectOpenHashMap<>();

    /** @param players in the level's order, which decides between two that are as near */
    OrbTargets(List<OrbTarget> players) {
        for (OrbTarget player : players) {
            this.add(player);
        }
    }

    private void add(OrbTarget player) {
        Vec3 position = player.position();
        int lastX = SectionPos.posToSectionCoord(position.x + REACH);
        int lastY = SectionPos.posToSectionCoord(position.y + REACH);
        int lastZ = SectionPos.posToSectionCoord(position.z + REACH);
        for (int x = SectionPos.posToSectionCoord(position.x - REACH); x <= lastX; x++) {
            for (int y = SectionPos.posToSectionCoord(position.y - REACH); y <= lastY; y++) {
                for (int z = SectionPos.posToSectionCoord(position.z - REACH); z <= lastZ; z++) {
                    this.bySection.computeIfAbsent(SectionPos.asLong(x, y, z), _ -> new ArrayList<>()).add(player);
                }
            }
        }
    }

    /**
     * Whom an orb follows, with the rules of {@code ExperienceOrb.followNearbyPlayer}: the same player as before while
     * that one is in reach, and else the nearest. Null if there is none, or if the nearest is dead.
     *
     * @param orb      where it is
     * @param followed whom it has followed so far, or null
     */
    @Nullable OrbTarget choose(Vec3 orb, @Nullable UUID followed) {
        List<OrbTarget> near = this.bySection.get(SectionPos.asLong(SectionPos.posToSectionCoord(orb.x),
                SectionPos.posToSectionCoord(orb.y), SectionPos.posToSectionCoord(orb.z)));
        if (near == null) {
            return null;
        }

        OrbTarget nearest = null;
        double nearestDistance = REACH * REACH;
        for (int i = 0; i < near.size(); i++) {
            OrbTarget candidate = near.get(i);
            double distance = candidate.position().distanceToSqr(orb);
            if (distance <= REACH * REACH && candidate.player().equals(followed)) {
                return candidate;
            }
            if (distance < nearestDistance) {
                nearest = candidate;
                nearestDistance = distance;
            }
        }
        return nearest != null && nearest.isAlive() ? nearest : null;
    }
}
