package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.integration.Races.Companion.AREA
import com.synsenetwork.vanadium.integration.Races.Companion.ORIGIN
import com.synsenetwork.vanadium.integration.Races.Companion.RACERS
import com.synsenetwork.vanadium.integration.Races.Companion.busy
import com.synsenetwork.vanadium.live.TestPlayer
import net.minecraft.core.Direction
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.world.Container
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.ai.goal.BreedGoal
import net.minecraft.world.entity.ai.goal.EatBlockGoal
import net.minecraft.world.entity.animal.Animal
import net.minecraft.world.entity.animal.fox.Fox
import net.minecraft.world.entity.animal.sheep.Sheep
import net.minecraft.world.entity.animal.turtle.Turtle
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.projectile.arrow.AbstractArrow
import net.minecraft.world.entity.vehicle.minecart.Minecart
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.ItemContainerContents
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.HopperBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.gamerules.GameRules
import net.minecraft.world.phys.EntityHitResult
import net.minecraft.world.phys.Vec3

/** Entities that hit, pick up, breed or carry one another in the same instant: each thing happens once ([Races]). */
internal object EntityRaceChecks {
    fun run(level: ServerLevel) {
        TestPlayer(level, "Racer", Vec3.atBottomCenterOf(ORIGIN), recording = false).use { client ->
            val player = client.player
            // Nobody hurts a player whose client is still loading.
            player.connection.handleAcceptPlayerLoad(ServerboundPlayerLoadedPacket())
            Races.run(level) {
                race("chestMinecart") { container(EntityTypes.CHEST_MINECART) }
                race("chestBoat") { container(EntityTypes.OAK_CHEST_BOAT) }
                race("itemFrame") { itemFrame() }
                race("armorStand") { armorStand() }
                race("flameArrows") { flameArrows() }
                race("burntShulkerBox") { burntShulkerBox() }
                race("sheepGrass") { sheepGrass() }
                race("turtles") { turtles() }
                race("foxes") { offspring(EntityTypes.FOX) }
                race("cows") { offspring(EntityTypes.COW) }
                race("orbs") { orbs(player) }
                race("lastOneLeaves") { lastOneLeaves() }
                race("killedPickingUp") { killedPickingUp(player) }
                race("parrots") { parrots(player) }
                race("teams") { teams(it) }
                race("rewards") { rewards(player) }
                race("dismount") { dismount() }
                race("minecarts") { minecarts() }
                race("hoppers") { hoppers() }
                race("burningShulkerBox") { burningShulkerBox(player) }
                race("parrotKilled") { parrotKilled(player) }
                race("beacons") { beacons(player) }
            }
        }
        println("ENTITY_RACE_CHECKS_PASSED")
    }

    /** All hit it hard enough to break it. */
    private fun <T> Races.container(type: EntityType<T>): Boolean where T : Entity, T : Container {
        val vehicle = create(type)
        vehicle.setItem(0, ItemStack(Items.STONE, 5))
        check(level.addFreshEntity(vehicle)) { "$vehicle was not added" }
        together(racers(EntityTypes.PIG)) { vehicle.hurtServer(level, level.damageSources().mobAttack(it), 100f) }
        return vehicle.isRemoved && dropped(Items.STONE) == 5 && dropped() == 6
    }

    /** The first hit takes the item out, the second breaks the frame. */
    private fun Races.itemFrame(): Boolean {
        level.setBlock(ORIGIN.south(), Blocks.STONE.defaultBlockState(), 2)
        val frame = ItemFrame(level, ORIGIN, Direction.NORTH)
        frame.setItem(ItemStack(Items.DIAMOND))
        check(level.addFreshEntity(frame)) { "the frame was not added" }
        together(racers(EntityTypes.PIG)) { frame.hurtServer(level, level.damageSources().mobAttack(it), 1f) }
        return frame.isRemoved && dropped(Items.DIAMOND) == 1 && dropped(Items.ITEM_FRAME) == 1
    }

    private fun Races.armorStand(): Boolean {
        val stand = create(EntityTypes.ARMOR_STAND)
        stand.setItemSlot(EquipmentSlot.HEAD, ItemStack(Items.DIAMOND_HELMET))
        check(level.addFreshEntity(stand)) { "the armour stand was not added" }
        together(racers(EntityTypes.PIG)) { stand.hurtServer(level, level.damageSources().explosion(it, it), 1f) }
        return stand.isRemoved && dropped() == 1
    }

    /** The first to hit hurts and ignites it, the others do nothing. */
    private fun Races.flameArrows(): Boolean {
        val target = create(EntityTypes.PIG)
        val arrows = racers(EntityTypes.ARROW)
        for (arrow in arrows) {
            arrow.setDeltaMovement(2.0, 0.0, 0.0)
            arrow.igniteForSeconds(5f)
        }
        together(arrows) { HIT.invoke(it, EntityHitResult(target)) }
        return target.isOnFire && target.health < target.maxHealth && arrows.count { it.isRemoved } == 1
    }

    /** It burns while zombies reach for it: one of them has it whole, or what it held falls out, which they may pick up. */
    private fun Races.burntShulkerBox(): Boolean {
        val box = ItemStack(Items.SHULKER_BOX)
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(listOf(ItemStack(Items.STONE, 5))))
        val item = ItemEntity(level, ORIGIN.x + 0.5, ORIGIN.y.toDouble(), ORIGIN.z + 0.5, box)
        check(level.addFreshEntity(item)) { "the shulker box was not added" }
        val zombies = racers(EntityTypes.ZOMBIE)
        for (zombie in zombies) {
            zombie.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY)
            zombie.setCanPickUpLoot(true)
        }
        together(zombies) {
            if (zombies.indexOf(it) < 2) item.hurtServer(level, level.damageSources().onFire(), 100f) else it.aiStep()
        }
        val held = zombies.sumOf { if (it.mainHandItem.`is`(Items.SHULKER_BOX)) 5 else it.mainHandItem.count }
        return item.isRemoved && dropped(Items.STONE) + held == 5
    }

    private fun Races.sheepGrass(): Boolean {
        level.setBlock(ORIGIN.below(), Blocks.GRASS_BLOCK.defaultBlockState(), 2)
        val sheep: List<Sheep> = racers(EntityTypes.SHEEP)
        val goals = sheep.associateWith { Races.goal(it, "EatBlockGoal") }
        for ((it, goal) in goals) {
            it.isSheared = true
            // The next tick bites.
            EAT_ANIMATION_TICK.setInt(goal, BITE_TICK + 1)
        }
        together(sheep) { goals.getValue(it).tick() }
        return sheep.count { !it.isSheared } == 1 && level.getBlockState(ORIGIN.below()).`is`(Blocks.DIRT)
    }

    /** Of each pair one lays the eggs. */
    private fun Races.turtles(): Boolean {
        val turtles: List<Turtle> = racers(EntityTypes.TURTLE)
        breed(turtles)
        return turtles.chunked(2).all { pair -> pair.count { it.hasEgg() } == 1 } &&
            level.getEntitiesOfClass(ExperienceOrb::class.java, AREA).sumOf { COUNT.getInt(it) } == 2
    }

    private fun <T : Animal> Races.offspring(type: EntityType<T>): Boolean {
        breed(racers(type))
        return level.getEntitiesOfClass(Animal::class.java, AREA).size == 2
    }

    /** Two pairs, in which both have waited long enough. */
    private fun Races.breed(animals: List<Animal>) {
        val goals = animals.associateWith { animal -> Races.goal(animal, if (animal is Turtle) "TurtleBreedGoal" else if (animal is Fox) "FoxBreedGoal" else "BreedGoal") }
        animals.chunked(2).forEach { (first, second) ->
            for ((animal, partner) in listOf(first to second, second to first)) {
                animal.setInLoveTime(600)
                PARTNER.set(goals.getValue(animal), partner)
                LOVE_TIME.setInt(goals.getValue(animal), 60)
            }
        }
        together(animals) { goals.getValue(it).tick() }
    }

    /** Some points are added to an orb that lies there while the player picks it up. */
    private fun Races.orbs(player: ServerPlayer): Boolean {
        val before = player.totalExperience
        val spot = player.position()
        val pigs = racers(EntityTypes.PIG, RACERS - 1)
        together<LivingEntity>(pigs + player) {
            repeat(POINTS) { _ ->
                if (it is ServerPlayer) {
                    it.takeXpDelay = 0
                    level.getEntitiesOfClass(ExperienceOrb::class.java, AREA).firstOrNull()?.playerTouch(it)
                } else {
                    ExperienceOrb.award(level, spot, 1)
                }
            }
        }
        val left = level.getEntitiesOfClass(ExperienceOrb::class.java, AREA).sumOf { COUNT.getInt(it) * it.value }
        return player.totalExperience - before + left == POINTS * pigs.size
    }

    /** Stones are dropped in a section that its last entity just leaves, and the section with it. */
    private fun Races.lastOneLeaves(): Boolean {
        // The highest section below the player's.
        val spot = Vec3(ORIGIN.x + 0.5, AREA.minY - 0.1, ORIGIN.z + 0.5)
        val last = create(EntityTypes.PIG)
        last.setPos(spot)
        check(level.addFreshEntity(last)) { "the pig was not added" }
        val pigs = racers(EntityTypes.PIG)
        together(pigs) {
            if (it === pigs[0]) last.discard() else level.addFreshEntity(ItemEntity(level, spot.x, spot.y, spot.z, ItemStack(Items.STONE)))
        }
        return last.isRemoved && dropped(Items.STONE) == RACERS - 1
    }

    /** What the dead leave behind and what they were just picking up lies on the ground: what they still have is lost with them. */
    private fun Races.killedPickingUp(player: ServerPlayer): Boolean {
        player.inventory.clearContent()
        player.inventory.add(ItemStack(Items.STONE, 7))
        val item = ItemEntity(level, player.x, player.y, player.z, ItemStack(Items.STONE, 5)).apply { setNoPickUpDelay() }
        check(level.addFreshEntity(item)) { "the item was not added" }
        val pigs = racers(EntityTypes.PIG, RACERS - 1)
        together<LivingEntity>(pigs + player) {
            if (it is ServerPlayer) item.playerTouch(it) else player.hurtServer(level, level.damageSources().mobAttack(it), 1000f)
        }
        val died = player.isDeadOrDying
        // As if they had not died.
        DEAD.setBoolean(player, false)
        WAITING_FOR_RESPAWN.setBoolean(player.connection, false)
        player.health = player.maxHealth
        player.deathTime = 0
        player.damageCooldownTime = 0
        return died && dropped(Items.STONE) == 12
    }

    private fun Races.parrots(player: ServerPlayer): Boolean {
        player.setOnGround(true)
        SHOULDERS.forEach { it.invoke(player, CompoundTag()) }
        val parrots = racers(EntityTypes.PARROT)
        together(parrots) { it.setEntityOnShoulder(player) }
        val riding = listOf(player.shoulderEntityLeft, player.shoulderEntityRight).map { it.getIntArray("UUID").orElse(null)?.toList() }
        SHOULDERS.forEach { it.invoke(player, CompoundTag()) }
        return parrots.count { it.isRemoved } == 2 && null !in riding && riding.distinct().size == 2
    }

    private fun Races.teams(round: Int): Boolean {
        val scoreboard = level.scoreboard
        val team = scoreboard.getPlayerTeam("racers") ?: scoreboard.addPlayerTeam("racers")
        val pigs = racers(EntityTypes.PIG)
        together(pigs) { scoreboard.addPlayerToTeam("$round-${pigs.indexOf(it)}", team) }
        val joined = pigs.indices.count { scoreboard.getPlayersTeam("$round-$it") === team } == RACERS && team.players.size == RACERS
        together(pigs) { scoreboard.removePlayerFromTeam("$round-${pigs.indexOf(it)}", team) }
        val left = team.players.isEmpty()
        return joined && left
    }

    /**
     * Pigs each complete one of the player's advancements, as an arrow does that kills something. The player collects experience
     * and completes one too. They get all the experience, and nobody waits for them who holds their advancements.
     */
    private fun Races.rewards(player: ServerPlayer): Boolean {
        val racers = racers(EntityTypes.PIG, RACERS - 1) + player
        val rewarding = level.server.advancements.allAdvancements.filter { it.value().rewards().experience() > 0 }.take(RACERS)
        player.totalExperience = 0
        player.experienceLevel = 0
        player.experienceProgress = 0f
        level.gameRules.set(GameRules.SHOW_ADVANCEMENT_MESSAGES, false, level.server)
        together<LivingEntity>(racers) {
            if (it is ServerPlayer) repeat(COLLECTED) { player.giveExperiencePoints(1) }
            val advancement = rewarding[racers.indexOf(it)]
            for (criterion in advancement.value().criteria().keys) player.advancements.award(advancement, criterion)
        }
        level.gameRules.set(GameRules.SHOW_ADVANCEMENT_MESSAGES, true, level.server)
        val done = rewarding.count { player.advancements.getOrStartProgress(it).isDone }
        for (advancement in rewarding) for (criterion in advancement.value().criteria().keys) player.advancements.revoke(advancement, criterion)
        return done == RACERS && player.totalExperience == COLLECTED + rewarding.sumOf { it.value().rewards().experience() }
    }

    /** A pig leaves its boat while others pull it out and the boat breaks. */
    private fun Races.dismount(): Boolean {
        val boat = create(EntityTypes.OAK_BOAT)
        check(level.addFreshEntity(boat)) { "the boat was not added" }
        val pigs = racers(EntityTypes.PIG)
        check(pigs[0].startRiding(boat, true, false)) { "the pig cannot ride" }
        together(pigs) {
            if (it === pigs[1]) boat.hurtServer(level, level.damageSources().mobAttack(it), 100f) else pigs[0].stopRiding()
        }
        return boat.isRemoved && boat.passengers.isEmpty() && pigs[0].vehicle == null && dropped() == 1
    }

    /** Two pairs of minecarts that touch and share their speed: each of a pair pushes the other, one after the other. */
    private fun Races.minecarts(): Boolean {
        val inTurn = listOf(true, false).map { firstFirst ->
            val (first, second) = collidingMinecarts()
            if (firstFirst) first.push(second)
            second.push(first)
            if (!firstFirst) first.push(second)
            first.deltaMovement to second.deltaMovement
        }
        val pairs = List(RACERS / 2) { collidingMinecarts() }
        val others = pairs.flatMap { (first, second) -> listOf(first to second, second to first) }.toMap()
        together(others.keys.toList()) { it.push(others.getValue(it)) }
        return pairs.all { (first, second) -> first.deltaMovement to second.deltaMovement in inTurn }
    }

    private fun Races.collidingMinecarts(): Pair<Minecart, Minecart> {
        val (first, second) = racers(EntityTypes.MINECART, 2)
        second.setPos(first.x + 0.75, first.y, first.z)
        first.setDeltaMovement(0.4, 0.0, 0.0)
        second.setDeltaMovement(-0.1, 0.0, 0.0)
        return first to second
    }

    /** Four full hoppers lead into a chest with one free slot. An item lies in each, whose tick has the hopper pass a stone on. */
    private fun Races.hoppers(): Boolean {
        level.setBlock(ORIGIN, Blocks.CHEST.defaultBlockState(), 2)
        val chest = level.getBlockEntity(ORIGIN) as ChestBlockEntity
        for (slot in 1 until chest.containerSize) chest.setItem(slot, ItemStack(Items.STONE, 64))
        val hoppers = Direction.Plane.HORIZONTAL.associate { side ->
            val pos = ORIGIN.relative(side)
            level.setBlock(pos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, side.opposite), 2)
            val hopper = level.getBlockEntity(pos) as HopperBlockEntity
            for (slot in 0 until hopper.containerSize) hopper.setItem(slot, ItemStack(Items.STONE, 64))
            ItemEntity(level, pos.x + 0.5, pos.y + 0.75, pos.z + 0.5, ItemStack(Items.STONE)) to hopper
        }
        together(hoppers.keys.toList()) { item ->
            val hopper = hoppers.getValue(item)
            HopperBlockEntity.entityInside(level, hopper.blockPos, hopper.blockState, item, hopper)
        }
        val full = hoppers.values.all { hopper -> (0 until hopper.containerSize).all { hopper.getItem(it).count == 64 } }
        return chest.getItem(0).count == RACERS && full && hoppers.keys.all { it.isRemoved }
    }

    /**
     * It burns in its own tick, near a sculk catalyst, while a player picks it up. What it holds is there once: in the box or on
     * the ground.
     */
    private fun Races.burningShulkerBox(player: ServerPlayer): Boolean {
        level.setBlock(ORIGIN.below(2), Blocks.SCULK_CATALYST.defaultBlockState(), 2)
        player.inventory.clearContent()
        val box = ItemStack(Items.SHULKER_BOX)
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(listOf(ItemStack(Items.STONE, 5))))
        val item = ItemEntity(level, player.x, player.y, player.z, box).apply { setNoPickUpDelay() }
        check(level.addFreshEntity(item)) { "the shulker box was not added" }
        val pigs = racers(EntityTypes.PIG, RACERS - 2)
        together(pigs + item + player) {
            when (it) {
                item -> item.hurtServer(level, level.damageSources().onFire(), 100f)
                player -> item.playerTouch(player)
                // Others change blocks meanwhile, for which everybody waits who wants to do so too.
                else -> repeat(4) { i -> level.setBlock(ORIGIN.offset(3, i, pigs.indexOf(it)), Blocks.STONE.defaultBlockState(), 3) }
            }
        }
        val pickedUp = player.inventory.countItem(Items.SHULKER_BOX)
        player.inventory.clearContent()
        return item.isRemoved && dropped(Items.STONE) + 5 * pickedUp == 5
    }

    /** A parrot is killed while it lands on a player who is still ticking: it is dead, or sits on the shoulder. */
    private fun Races.parrotKilled(player: ServerPlayer): Boolean {
        player.setOnGround(true)
        SHOULDERS.forEach { it.invoke(player, CompoundTag()) }
        val parrot = create(EntityTypes.PARROT)
        val pigs = racers(EntityTypes.PIG, RACERS - 2)
        together(pigs + parrot + player) {
            when (it) {
                parrot -> parrot.setEntityOnShoulder(player)
                player -> busy()
                else -> parrot.hurtServer(level, level.damageSources().mobAttack(it), 100f)
            }
        }
        val landed = !player.shoulderEntityLeft.isEmpty
        SHOULDERS.forEach { it.invoke(player, CompoundTag()) }
        return landed != parrot.isDeadOrDying
    }

    /** Beacons in several regions give one player an effect, each a longer one than the last. */
    private fun Races.beacons(player: ServerPlayer): Boolean {
        player.removeAllEffects()
        inRegions { beacon ->
            repeat(POINTS) { player.addEffect(MobEffectInstance(MobEffects.HASTE, 100 + it * RACERS + beacon)) }
        }
        val longest = player.getEffect(MobEffects.HASTE)?.duration == 100 + POINTS * RACERS - 1
        val modifiers = checkNotNull(player.getAttribute(Attributes.ATTACK_SPEED)) { "players have no attack speed" }.modifiers.size
        player.removeAllEffects()
        return longest && modifiers == 1
    }

    private const val POINTS = 40

    /** Point by point, this takes the player longer than the pigs take for their advancements. */
    private const val COLLECTED = 20_000

    /** `adjustedTickDelay(4)` for a goal that does not tick every tick. */
    private const val BITE_TICK = 2
    private val EAT_ANIMATION_TICK = EatBlockGoal::class.java.getDeclaredField("eatAnimationTick").apply { isAccessible = true }
    private val PARTNER = BreedGoal::class.java.getDeclaredField("partner").apply { isAccessible = true }
    private val LOVE_TIME = BreedGoal::class.java.getDeclaredField("loveTime").apply { isAccessible = true }
    private val COUNT = ExperienceOrb::class.java.getDeclaredField("count").apply { isAccessible = true }
    private val DEAD = LivingEntity::class.java.getDeclaredField("dead").apply { isAccessible = true }
    private val WAITING_FOR_RESPAWN = ServerGamePacketListenerImpl::class.java.getDeclaredField("waitingForRespawn").apply { isAccessible = true }
    private val HIT = AbstractArrow::class.java.getDeclaredMethod("onHitEntity", EntityHitResult::class.java).apply { isAccessible = true }
    private val SHOULDERS = listOf("setShoulderEntityLeft", "setShoulderEntityRight").map { name ->
        ServerPlayer::class.java.getDeclaredMethod(name, CompoundTag::class.java).apply { isAccessible = true }
    }
}
