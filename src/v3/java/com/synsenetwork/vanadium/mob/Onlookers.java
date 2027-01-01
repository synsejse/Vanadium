package com.synsenetwork.vanadium.mob;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * The players near an animal, as far as it minds them.
 *
 * @param tempting whether one holds something that it follows, which vanilla's goals do
 * @param eyes     the eyes of the nearest within vanilla's distance for looking at players, or null
 */
record Onlookers(boolean tempting, @Nullable Vec3 eyes) {
    private static final double LOOK_DISTANCE = 6.0;

    /** Server thread. */
    static Onlookers of(ServerLevel level, Animal animal) {
        double temptDistance = animal.getAttributeValue(Attributes.TEMPT_RANGE);
        double nearest = LOOK_DISTANCE * LOOK_DISTANCE;
        ServerPlayer watched = null;
        for (ServerPlayer player : level.players()) {
            double distance = player.distanceToSqr(animal);
            if (player.isSpectator() || !player.isAlive()) {
                continue;
            }
            if (distance <= temptDistance * temptDistance
                    && (isTempting(animal, player.getMainHandItem()) || isTempting(animal, player.getOffhandItem()))) {
                return new Onlookers(true, null);
            }
            if (distance <= nearest) {
                nearest = distance;
                watched = player;
            }
        }
        return new Onlookers(false, watched == null ? null : watched.getEyePosition());
    }

    private static boolean isTempting(Animal animal, ItemStack held) {
        // Most hands are empty, and the tags of an item take longer to look up.
        return !held.isEmpty() && (animal.isFood(held) || animal instanceof Pig && held.is(Items.CARROT_ON_A_STICK));
    }
}
