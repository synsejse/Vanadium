package com.synsenetwork.vanadium.locate;

import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.tags.StructureTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.EyeOfEnder;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/** What {@code EnderEyeItem.use} does before and after it searches for a stronghold. */
public final class EyesOfEnder {
    private EyesOfEnder() {
    }

    /** Whether there is anything to search for in {@code level}. In the Nether and in the End there is not. */
    public static boolean canFindAnything(ServerLevel level) {
        if (!level.getServer().getWorldGenSettings().options().generateStructures()) {
            return false;
        }

        Optional<HolderSet.Named<Structure>> targets = level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
                .get(StructureTags.EYE_OF_ENDER_LOCATED);
        if (targets.isEmpty()) {
            return false;
        }

        ChunkGeneratorStructureState state = level.getChunkSource().getGeneratorState();
        for (Holder<Structure> target : targets.get()) {
            if (!state.getPlacementsForStructure(target).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Throws one of {@code stack} toward {@code target}, unless the player is gone or has no eye left. Vanilla's code
     * after its search. Server thread.
     */
    public static void launch(ServerLevel level, Player player, ItemStack stack, BlockPos target) {
        if (player.isRemoved() || player.level() != level) {
            return;
        }
        if (!player.hasInfiniteMaterials() && (stack.isEmpty() || !stack.is(Items.ENDER_EYE))) {
            return;
        }

        EyeOfEnder eye = new EyeOfEnder(level, player.getX(), player.getY(0.5), player.getZ());
        eye.setItem(stack.copyWithCount(1));
        eye.signalTo(Vec3.atLowerCornerOf(target));
        level.gameEvent(GameEvent.PROJECTILE_SHOOT, eye.position(), GameEvent.Context.of(player));
        level.addFreshEntity(eye);
        if (player instanceof ServerPlayer serverPlayer) {
            CriteriaTriggers.USED_ENDER_EYE.trigger(serverPlayer, target);
        }

        float pitch = Mth.lerp(level.getRandom().nextFloat(), 0.33F, 0.5F);
        level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ENDER_EYE_LAUNCH,
                SoundSource.NEUTRAL, 1.0F, pitch);
        stack.consume(1, player);
        player.awardStat(Stats.ITEM_USED.get(Items.ENDER_EYE));
    }
}
