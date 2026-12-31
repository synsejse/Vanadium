package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.ambient.Bat;
import net.minecraft.world.entity.animal.axolotl.Axolotl;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
import net.minecraft.world.entity.animal.panda.Panda;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.animal.squid.GlowSquid;
import net.minecraft.world.entity.animal.squid.Squid;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Silverfish;
import net.minecraft.world.entity.monster.Zoglin;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.cubemob.SulfurCube;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.PiglinBrute;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.entity.raid.Raider;
import net.minecraft.world.entity.vehicle.VehicleEntity;
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT;
import org.spongepowered.asm.mixin.Mixin;

/**
 * What a class does itself when it is hurt, instead of {@code LivingEntity.hurtServer} or around it, which takes the
 * same scope. Explosions and most mobs call this method directly, past {@code Entity.hurt}: two of them at once would
 * break a chest boat twice and drop all that is in it twice.
 */
@Mixin({ArmorStand.class, BlockAttachedEntity.class, EndCrystal.class, ExperienceOrb.class, ItemEntity.class,
        ItemFrame.class,
        MinecartTNT.class, ShulkerBullet.class, VehicleEntity.class,
        AbstractHorse.class, AbstractNautilus.class, Axolotl.class, Bat.class, Bee.class, Creaking.class,
        Enderman.class,
        GlowSquid.class, Guardian.class, Hoglin.class, Panda.class, Parrot.class, Piglin.class, PiglinBrute.class,
        Player.class,
        Raider.class, Shulker.class, Silverfish.class, Squid.class, SulfurCube.class, Warden.class, WitherBoss.class,
        Wolf.class,
        Zoglin.class, Zombie.class})
public abstract class HurtServerMixin {
    /** Who finds it gone after waiting for it would not have found it at all in vanilla. */
    @WrapMethod(method = "hurtServer")
    private boolean vanadium$hurtOneAtATime(ServerLevel level, DamageSource source, float damage,
                                            Operation<Boolean> original) {
        Entity self = (Entity) (Object) this;
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().enter(self, Interactions.Write.HURT)) {
            return original.call(level, source, damage);
        }

        try {
            return !self.isRemoved() && original.call(level, source, damage);
        } finally {
            vanadium.interactions().exit();
        }
    }
}
