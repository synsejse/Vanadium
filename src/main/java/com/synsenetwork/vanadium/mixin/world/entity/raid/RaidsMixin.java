package com.synsenetwork.vanadium.mixin.world.entity.raid;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raids;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Map;

/** Raids begin after the wave. */
@Mixin(Raids.class)
public abstract class RaidsMixin {
    /**
     * Two players' omens may end in the same wave, at the same village. The raid takes its level from the player's
     * effect, which is over by then, so it is put back for the call. The effect ignores the result.
     */
    @WrapMethod(method = "createOrExtendRaid")
    private @Nullable Raid vanadium$raidAfterWave(ServerPlayer player, BlockPos position, Operation<Raid> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().isActive()) {
            return original.call(player, position);
        }

        MobEffectInstance omen = player.getEffect(MobEffects.RAID_OMEN);
        CurrentWave.runAfterParallelWave(() -> {
            Map<Holder<MobEffect>, MobEffectInstance> effects = player.getActiveEffectsMap();
            MobEffectInstance next = effects.get(MobEffects.RAID_OMEN);
            if (omen != null) {
                effects.put(MobEffects.RAID_OMEN, omen);
            }
            try {
                original.call(player, position);
            } finally {
                if (next != null) {
                    effects.put(MobEffects.RAID_OMEN, next);
                } else {
                    effects.remove(MobEffects.RAID_OMEN);
                }
            }
        });
        return null;
    }
}
