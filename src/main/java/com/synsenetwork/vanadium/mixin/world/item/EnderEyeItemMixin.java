package com.synsenetwork.vanadium.mixin.world.item;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.locate.AsyncLocate;
import com.synsenetwork.vanadium.locate.EyesOfEnder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.EnderEyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** An Eye of Ender's stronghold is searched in the background ({@link AsyncLocate}). */
@Mixin(EnderEyeItem.class)
public abstract class EnderEyeItemMixin extends Item {
    /** In chunks, as in vanilla. */
    @Unique
    private static final int VANADIUM$SEARCH_RADIUS = 100;

    private EnderEyeItemMixin(Properties properties) {
        super(properties);
    }

    @WrapMethod(method = "use")
    private InteractionResult vanadium$useAsync(Level level, Player player, InteractionHand hand,
                                                Operation<InteractionResult> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !(level instanceof ServerLevel serverLevel) || !vanadium.asyncLocate().isEnabled()) {
            return original.call(level, player, hand);
        }

        ItemStack stack = player.getItemInHand(hand);
        BlockHitResult hit = getPlayerPOVHitResult(level, player, ClipContext.Fluid.NONE);
        if (hit.getType() == HitResult.Type.BLOCK
                && level.getBlockState(hit.getBlockPos()).is(Blocks.END_PORTAL_FRAME)) {
            return InteractionResult.PASS;
        }

        player.startUsingItem(hand);
        if (!EyesOfEnder.canFindAnything(serverLevel)) {
            return InteractionResult.CONSUME;
        }

        BlockPos origin = player.blockPosition();
        vanadium.asyncLocate().locate(
                "eye of ender",
                () -> serverLevel.findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, origin,
                        VANADIUM$SEARCH_RADIUS, false),
                found -> {
                    if (found != null) {
                        EyesOfEnder.launch(serverLevel, player, stack, found);
                    }
                });
        return InteractionResult.SUCCESS_SERVER;
    }
}
