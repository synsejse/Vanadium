package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.mixin.world.entity.ai.goal.BowAttackGoalAccessor;
import com.synsenetwork.vanadium.mixin.world.entity.monster.skeleton.SkeletonBowAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * What the server thread does for skeletons with turns besides what {@link HostileMobs} does for all: it shows the bow
 * that their turns draw, and shoots for them if the live skeleton can. The arrow, its sound and its flight are
 * vanilla's. It also finds out when vanilla's goals would avoid the sun or run away from wolves.
 *
 * <p>One per level. Server thread.
 */
final class Skeletons {
    private final ServerLevel level;
    private final Frights wolves;

    /**
     * The bows that skeletons without turns still draw, until their next tick. By skeleton, and weakly: one that is
     * unloaded before that is never heard of again.
     */
    private final Map<Skeleton, ItemStack> drawnBows = new WeakHashMap<>();

    Skeletons(ServerLevel level) {
        this.level = level;
        this.wolves = new Frights(level, List.of(Wolf.class));
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.wolves.clear();
    }

    /**
     * Whether the skeleton holds a bow as it comes from a crafting table and has no other equipment. Anything else can
     * have effects that only vanilla's tick knows.
     */
    static boolean hasPlainBow(Skeleton skeleton) {
        ItemStack bow = skeleton.getMainHandItem();
        if (!bow.is(Items.BOW) || !bow.getComponentsPatch().isEmpty()) {
            return false;
        }
        for (int i = 0; i < EquipmentSlot.VALUES.size(); i++) {
            EquipmentSlot slot = EquipmentSlot.VALUES.get(i);
            if (slot != EquipmentSlot.MAINHAND && !skeleton.getItemBySlot(slot).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** Whether the skeleton uses an item that its turns know nothing of. */
    static boolean usesOther(AdoptedMob known, Skeleton skeleton) {
        return skeleton.isUsingItem() && !isDrawing(skeleton, known.drawnBow);
    }

    private static boolean isDrawing(Skeleton skeleton, @Nullable ItemStack bow) {
        return bow != null && skeleton.isUsingItem() && skeleton.getUseItem() == bow;
    }

    /** Whether something happens to the skeleton here that doesn't wait for the end of a hunt. */
    boolean isClaimed(Skeleton skeleton) {
        return this.isNearDaylight(skeleton) || this.wolves.frighten(skeleton);
    }

    /**
     * Whether the skeleton could walk into the sun, which vanilla's goals avoid by day. Skylight loses a level per
     * block, so where there is none the sky is further away than the skeleton gets before this is asked again.
     */
    private boolean isNearDaylight(Skeleton skeleton) {
        return this.level.isBrightOutside() && this.level.getBrightness(LightLayer.SKY,
                BlockPos.containing(skeleton.getX(), skeleton.getEyeY(), skeleton.getZ())) > 0;
    }

    /** Before the first turn, which waits for its first draw as long as vanilla's goal would have. */
    MobBody equip(Skeleton skeleton, MobBody body) {
        BowAttackGoalAccessor goal = goal(skeleton);
        // The goal counts one down before it looks, and would have done so in this tick.
        int wait = Math.max(0, goal.vanadium$attackTime() - 1);
        return body.withHunt(MobHunt.NONE.withAim(
                BowAim.resting(goal.vanadium$attackInterval(), body.lastTurn() + 1 + wait)));
    }

    /**
     * Shows whether the skeleton draws its bow, and shoots if a turn has asked for it since the last call. Each shot is
     * looked at once: what the live skeleton can't do now doesn't happen later. Clients have to have seen it draw.
     *
     * @param target whom the hunt is about, or null if the live skeleton can't hunt them any more
     */
    void followBow(AdoptedMob known, Skeleton skeleton, MobHunt hunt, @Nullable LivingEntity target) {
        BowAim aim = Objects.requireNonNull(hunt.aim(), "a skeleton's turns have no bow");
        boolean shoots = aim.shotSlot() > known.attackTurn;
        if (shoots) {
            // Before the shot, whose callbacks may do anything.
            known.attackTurn = aim.shotSlot();
        }

        // Landing on something can have changed the equipment since the beginning of the tick.
        boolean able = target != null && hasPlainBow(skeleton);
        boolean wasDrawn = isDrawing(skeleton, known.drawnBow);
        boolean draws = able && !shoots && aim.isDrawing();
        // Each is noted first: the vibration can have listeners that do anything.
        if (draws && !skeleton.isUsingItem()) {
            known.drawnBow = skeleton.getMainHandItem();
            skeleton.startUsingItem(InteractionHand.MAIN_HAND);
        } else if (!draws && wasDrawn) {
            known.drawnBow = null;
            skeleton.stopUsingItem();
        }

        if (shoots && able && wasDrawn && skeleton.hasLineOfSight(target)) {
            skeleton.performRangedAttack(target, BowItem.getPowerForTime(BowAim.DRAW_TURNS));
        }
    }

    /**
     * Before vanilla goes on with a skeleton, whose goal draws anew. It waits for that as long as the turns would have,
     * so that handing it over brings no arrow forward. A shot that nobody has looked at yet never happens. May be
     * called from the level's entity callbacks.
     *
     * @param slot the one that is due
     */
    void release(AdoptedMob known, Skeleton skeleton, long slot) {
        MobBody body = known.body();
        if (body != null) {
            BowAim aim = Objects.requireNonNull(body.intent().hunt().aim(), "a skeleton's turns have no bow");
            // The goal counts one down before it looks.
            goal(skeleton).vanadium$setAttackTime((int) Math.max(0, aim.nextDraw() - slot) + 1);
        }
        if (known.drawnBow != null) {
            this.drawnBows.put(skeleton, known.drawnBow);
            this.lowerBow(skeleton);
        }
    }

    /**
     * Ends the draw that the skeleton's turns have left behind, if there is one. Not where entities don't tick, as in
     * the callback for a skeleton that gets there: the end of a draw is a vibration, whose listeners may do anything
     * and look at blocks in chunks that aren't loaded. Until the skeleton ticks again its draw doesn't go on either.
     */
    void lowerBow(Skeleton skeleton) {
        if (this.drawnBows.isEmpty() || !this.level.isPositionEntityTicking(skeleton.blockPosition())) {
            return;
        }
        if (isDrawing(skeleton, this.drawnBows.remove(skeleton))) {
            skeleton.stopUsingItem();
        }
    }

    private static BowAttackGoalAccessor goal(Skeleton skeleton) {
        return (BowAttackGoalAccessor) ((SkeletonBowAccessor) skeleton).vanadium$bowGoal();
    }
}
