package com.synsenetwork.vanadium.mixin.world.entity.ai.sensing;

import com.synsenetwork.vanadium.concurrent.StableDistance;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.sensing.PlayerSensor;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Players riding vehicles move in those vehicles' ticks while this sensor sorts them; see {@link StableDistance}. */
@Mixin(PlayerSensor.class)
public abstract class PlayerSensorMixin {
    @Redirect(method = "doTick", at = @At(value = "INVOKE",
            target = "Ljava/util/stream/Stream;sorted(Ljava/util/Comparator;)Ljava/util/stream/Stream;"))
    private Stream<Player> vanadium$sortByDistance(Stream<Player> found, Comparator<? super Player> comparator,
                                                   ServerLevel level, LivingEntity body) {
        List<Player> players = found.collect(Collectors.toList());
        StableDistance.sortByDistance(players, body);
        return players.stream();
    }
}
