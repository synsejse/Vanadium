package com.synsenetwork.vanadium.mob;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The players near a mob, as far as it minds them.
 *
 * @param tempting whether one holds something that it follows, which vanilla's goals do
 * @param eyes     the eyes of the nearest within vanilla's distance for looking at players, or null
 */
record Onlookers(boolean tempting, @Nullable Vec3 eyes) {
    private static final double LOOK_DISTANCE = 6.0;
    /** The same for zombies and creepers. */
    private static final double HOSTILE_LOOK_DISTANCE = 8.0;

    private static final Onlookers NOBODY = new Onlookers(false, null);
    private static final Onlookers TEMPTING = new Onlookers(true, null);

    /** Tests where the players are at this moment, what they hold and whether they count. Server thread. */
    static Onlookers of(NearbyPlayers<ServerPlayer> players, Mob mob) {
        // Only animals follow food and have the attribute.
        Animal animal = mob instanceof Animal tempted ? tempted : null;
        int species = animal == null ? 0 : HeldFood.speciesOf(animal);
        double temptDistance = animal == null ? 0.0 : animal.getAttributeValue(Attributes.TEMPT_RANGE);
        double lookDistance = animal == null ? HOSTILE_LOOK_DISTANCE : LOOK_DISTANCE;
        double nearest = lookDistance * lookDistance;
        ServerPlayer watched = null;
        List<NearbyPlayers.Nearby<ServerPlayer>> nearby =
                players.around(mob.position(), Math.max(temptDistance, lookDistance));
        for (int i = 0; i < nearby.size(); i++) {
            NearbyPlayers.Nearby<ServerPlayer> candidate = nearby.get(i);
            ServerPlayer player = candidate.player();
            double distance = player.distanceToSqr(mob);
            boolean canTempt = animal != null && distance <= temptDistance * temptDistance;
            if (!canTempt && distance > nearest || player.isSpectator() || !player.isAlive()) {
                continue;
            }
            if (canTempt && (candidate.mainHand().attracts(species, player.getMainHandItem())
                    || candidate.offhand().attracts(species, player.getOffhandItem()))) {
                return TEMPTING;
            }
            if (distance <= nearest) {
                nearest = distance;
                watched = player;
            }
        }
        return watched == null ? NOBODY : new Onlookers(false, watched.getEyePosition());
    }
}
