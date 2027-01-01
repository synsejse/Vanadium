package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.MapFiles;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A player's tick runs in the entity wave. What it changes beyond the player, and rarely, waits for the wave's end. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
    /** A player's maps are looked at in every tick. Their files must not hold up the wave when the player joins. */
    @WrapOperation(method = "synchronizeSpecialItemUpdates", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/MapItem;getSavedData(Lnet/minecraft/world/level/saveddata/maps/MapId;"
                    + "Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"))
    private @Nullable MapItemSavedData vanadium$readMapInBackground(@Nullable MapId id, Level level,
                                                                    Operation<MapItemSavedData> original) {
        return Vanadium.config().enabled
                ? MapFiles.getOrRead(id, ((ServerPlayer) (Object) this).level()) : original.call(id, level);
    }

    @WrapMethod(method = "die")
    private synchronized void vanadium$die(DamageSource damageSource, Operation<Void> original) {
        original.call(damageSource);
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return;
        }

        // The client shows its respawn button after a second. By then the place is loaded.
        ServerPlayer self = (ServerPlayer) (Object) this;
        CurrentWave.runAfterParallelWave(() -> vanadium.arrivals().prepare(
                () -> self.findRespawnPositionAndUseSpawnBlock(false, TeleportTransition.DO_NOTHING)));
    }

    /** Closing a menu counts a viewer off its container, frees its villager, and may drop items. */
    @WrapOperation(method = {"tick", "doTick"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;stillValid("
                    + "Lnet/minecraft/world/entity/player/Player;)Z"))
    private boolean vanadium$closeAfterWave(AbstractContainerMenu menu, Player player, Operation<Boolean> original) {
        if (original.call(menu, player)) {
            return true;
        }

        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().isActive()) {
            return false;
        }

        CurrentWave.runAfterParallelWave(() -> {
            if (player.containerMenu == menu && !menu.stillValid(player)) {
                ((ServerPlayer) player).closeContainer();
            }
        });
        return true;
    }

    /** A spectator goes where their camera is, and the chunks around them load and unload. */
    @WrapOperation(method = {"tick", "setCamera"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;move(Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void vanadium$moveAfterWave(ServerChunkCache chunks, ServerPlayer player, Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(chunks, player));
    }

    /** Frees the bed and counts the level's sleeping players. */
    @WrapMethod(method = "stopSleepInBed")
    private void vanadium$wakeAfterWave(boolean forcefulWakeUp, boolean updateLevelList, Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(forcefulWakeUp, updateLevelList));
    }

    /** Takes the player out of the level. */
    @WrapMethod(method = "showEndCredits")
    private void vanadium$showCreditsAfterWave(Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> {
            if (!((ServerPlayer) (Object) this).isRemoved()) {
                original.call();
            }
        });
    }

    @WrapMethod(method = "adjustSpawnLocation")
    private BlockPos vanadium$findSpawnPlace(ServerLevel level, BlockPos suggestion, Operation<BlockPos> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        BlockPos place = vanadium == null ? null : vanadium.arrivals().spawnPlace(level, suggestion);
        return place != null ? place : original.call(level, suggestion);
    }
}
