package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

/**
 * Gives the world what the turns of sheep and chickens have done ({@link MobChores}): the grass that is eaten, the wool
 * that grows back and the eggs. The vanilla chicken keeps the time until its next egg, for saves and for vanilla when
 * it gets the chicken back. An egg that was never settled is still to come there, so it is neither lost nor laid twice.
 *
 * <p>One per level. Server thread.
 */
final class AnimalChores {
    private final ServerLevel level;
    private final Pasture pasture = Pasture.ofRegisteredBlocks();

    AnimalChores(ServerLevel level) {
        this.level = level;
    }

    /** The body of a mob that is about to get its own turns, with what its species does. */
    MobBody equip(Animal mob, MobBody body) {
        if (mob instanceof Sheep) {
            return body.withTraits(body.traits().withPasture(this.pasture));
        }
        if (mob instanceof Chicken chicken) {
            // Vanilla lays in the tick in which the time runs out, and a command can set it to anything.
            return body.withChores(MobChores.laying(body.lastTurn() + Math.max(1, chicken.eggTime)));
        }
        return body;
    }

    /** Whether somebody else has changed what the turns go by, such as a command. They have to begin again then. */
    boolean wereChanged(AdoptedMob known) {
        return known.mob instanceof Chicken chicken && chicken.eggTime != known.eggTime;
    }

    /** Settles what the body has done since the last call, after the vanilla mob was given its pose. */
    void settle(AdoptedMob known, MobBody body) {
        MobChores chores = body.intent().chores();
        if (known.mob instanceof Sheep sheep) {
            this.settleMeals(known, sheep, chores);
        } else if (known.mob instanceof Chicken chicken) {
            this.settleEggs(known, chicken, chores, body.lastTurn());
        }
    }

    private void settleMeals(AdoptedMob known, Sheep sheep, MobChores chores) {
        if (chores.meals() != known.meals) {
            known.meals = chores.meals();
            if (chores.isEating()) {
                this.level.broadcastEntityEvent(sheep, EntityEvent.EAT_GRASS);
            }
        }

        // Of several bites since the last tick, only the last one counts.
        if (chores.bites() != known.bites) {
            known.bites = chores.bites();
            this.eat(sheep, BlockPos.of(chores.biteBlock()));
        }
    }

    /** The bite of vanilla's {@code EatBlockGoal}, if what it was about is still there. */
    private void eat(Sheep sheep, BlockPos feet) {
        if (!this.level.isLoaded(feet)) {
            return;
        }

        boolean changesBlocks = this.level.getGameRules().get(GameRules.MOB_GRIEFING);
        if (this.level.getBlockState(feet).is(BlockTags.EDIBLE_FOR_SHEEP)) {
            if (changesBlocks) {
                this.level.destroyBlock(feet, false);
            }
            sheep.ate();
            return;
        }

        BlockPos below = feet.below();
        if (this.level.getBlockState(below).is(Blocks.GRASS_BLOCK)) {
            if (changesBlocks) {
                this.level.levelEvent(LevelEvent.PARTICLES_AND_SOUND_DESTROY_BLOCK, below,
                        Block.getId(Blocks.GRASS_BLOCK.defaultBlockState()));
                this.level.setBlock(below, Blocks.DIRT.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            sheep.ate();
        }
    }

    private void settleEggs(AdoptedMob known, Chicken chicken, MobChores chores, long lastTurn) {
        int laid = chores.eggs() - known.eggs;
        // Before the drops, whose callbacks may do something to the chicken.
        known.eggs = chores.eggs();
        known.eggTime = (int) (chores.eggSlot() - lastTurn);
        chicken.eggTime = known.eggTime;

        for (int i = 0; i < laid; i++) {
            if (chicken.dropFromGiftLootTable(this.level, BuiltInLootTables.CHICKEN_LAY, chicken::spawnAtLocation)) {
                float pitch = (chicken.getRandom().nextFloat() - chicken.getRandom().nextFloat()) * 0.2F + 1.0F;
                chicken.playSound(SoundEvents.CHICKEN_EGG, 1.0F, pitch);
                chicken.gameEvent(GameEvent.ENTITY_PLACE);
            }
        }
    }
}
