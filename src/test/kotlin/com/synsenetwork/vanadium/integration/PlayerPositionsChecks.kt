package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.entity.ConspicuousItems
import com.synsenetwork.vanadium.entity.PlayerPositions
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess
import java.util.SplittableRandom
import java.util.UUID
import net.minecraft.core.HolderSet
import net.minecraft.core.component.DataComponents
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.EntitySelector
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.ai.targeting.TargetingConditions
import net.minecraft.world.entity.monster.zombie.Zombie
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.MobVisibility
import net.minecraft.world.level.GameType

/** [PlayerPositions] and the reordered search give the players that vanilla's methods give, for all kinds of players and questions. */
internal object PlayerPositionsChecks {
    private class Unconnected(level: ServerLevel, name: String, private val mode: GameType) :
        ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), name), ClientInformation.createDefault()) {
        override fun gameMode() = mode
    }

    fun run(level: ServerLevel) {
        val random = SplittableRandom(26)
        val ground = 200.0
        val players = List(60) { i ->
            Unconnected(level, "Placed$i", GameType.entries[i % 4]).apply {
                setPos(random.nextDouble(-40.0, 40.0), ground + random.nextInt(4), random.nextDouble(-40.0, 40.0))
                isShiftKeyDown = random.nextInt(4) == 0
                isInvisible = random.nextInt(5) == 0
                if (random.nextInt(3) == 0) setItemInHand(InteractionHand.MAIN_HAND, ItemStack(Items.WHEAT))
                if (random.nextInt(8) == 0) health = 0f
            }
        }
        val zombie = Zombie(EntityTypes.ZOMBIE, level)
        val conditions = listOf(
            TargetingConditions.forCombat().range(20.0),
            TargetingConditions.forCombat().range(35.0).ignoreLineOfSight(),
            TargetingConditions.forNonCombat().range(10.0).ignoreLineOfSight().selector { target, _ -> target.mainHandItem.`is`(Items.WHEAT) },
            TargetingConditions.forNonCombat().range(1.0),
            TargetingConditions.forNonCombat().ignoreLineOfSight(),
        )
        val access = level as PlayerPositionsAccess
        check(access.`vanadium$playerPositions`() == null, "positions outlived their frame")
        check(!ConspicuousItems.exist(), "an item already extends the range at which mobs see")
        val present = level.players().toList()
        level.players().addAll(players)
        var found = 0
        try {
            repeat(600) { round ->
                if (round == 400) {
                    // From three times as far.
                    val sign = ItemStack(Items.CARVED_PUMPKIN)
                    sign.set(DataComponents.MOB_VISIBILITY, MobVisibility(HolderSet.direct(zombie.typeHolder()), 3f))
                    check(ConspicuousItems.exist(), "nobody noticed an item that extends the range at which mobs see")
                    for (player in players) if (random.nextInt(3) == 0) player.setItemSlot(EquipmentSlot.HEAD, sign.copy())
                }
                val x = random.nextDouble(-50.0, 50.0)
                val y = ground + random.nextInt(4)
                val z = random.nextDouble(-50.0, 50.0)
                zombie.setPos(x, y, z)
                val range = if (round % 4 == 0) -1.0 else random.nextDouble(1.0, 30.0)
                val asked = conditions[round % conditions.size]
                fun answers(): List<Any?> = listOf(
                    level.getNearestPlayer(x, y, z, range, false),
                    level.getNearestPlayer(x, y, z, range, true),
                    level.getNearestPlayer(x, y, z, range, null),
                    level.getNearestPlayer(zombie, range),
                    level.getNearestPlayer(x, y, z, range, EntitySelector.LIVING_ENTITY_STILL_ALIVE),
                    level.hasNearbyAlivePlayer(x, y, z, range),
                    level.getNearestPlayer(asked, zombie),
                    level.getNearestPlayer(asked, zombie, x, zombie.eyeY, z),
                    level.getNearestPlayer(asked, x, y, z),
                    level.getNearestEntity(players, asked, zombie, x, y, z),
                )
                val vanilla = withVanillaPaths(::answers)
                // Without positions only the order of the tests differs.
                check(answers() == vanilla) { "round $round without positions: ${answers()} instead of $vanilla" }
                access.`vanadium$setPlayerPositions`(PlayerPositions(level.players()))
                val answers = answers()
                access.`vanadium$setPlayerPositions`(null)
                check(answers == vanilla) { "round $round: $answers instead of $vanilla" }
                found += answers.count { it is Player }
            }
        } finally {
            ConspicuousItems.setExist(false)
            access.`vanadium$setPlayerPositions`(null)
            level.players().clear()
            level.players().addAll(present)
        }
        check(found > 1000) { "only $found questions had an answer" }
        println("PLAYER_POSITIONS_CHECKS_PASSED found=$found")
    }
}
