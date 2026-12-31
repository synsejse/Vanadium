package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.chunk.TravellerAccess
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.config.DeveloperProperties
import com.synsenetwork.vanadium.navigation.BlockChangesAccess
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.WaveHomes
import java.util.function.Consumer
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.AreaEffectCloud
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LightningBolt
import net.minecraft.world.entity.animal.golem.CopperGolem
import net.minecraft.world.entity.boss.enderdragon.EndCrystal
import net.minecraft.world.entity.boss.enderdragon.EnderDragon
import net.minecraft.world.entity.boss.wither.WitherBoss
import net.minecraft.world.entity.item.PrimedTnt
import net.minecraft.world.entity.monster.warden.Warden
import net.minecraft.world.entity.projectile.EvokerFangs
import net.minecraft.world.entity.projectile.LlamaSpit
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.arrow.Arrow
import net.minecraft.world.entity.projectile.arrow.SpectralArrow
import net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball
import net.minecraft.world.entity.projectile.throwableitemprojectile.Snowball
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEgg
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownExperienceBottle
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecartContainer
import net.minecraft.world.entity.vehicle.minecart.MinecartCommandBlock
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT

/**
 * The ENTITY stage: every level's entities in one wave with no regions. Each task owns its entity ([Interactions]) and
 * runs what vanilla's `ServerLevel.tick` does for it. Tasks persist across ticks ([PersistentTickTasks]): the levels'
 * tick lists report adds and removes (`EntityTickListMixin`), and portal entry and mounting report possible serial-rule
 * changes (`EntityTickRuleMixin`), so an unchanged server dispatches without visiting its entities.
 */
class EntityStage(
    private val server: MinecraftServer,
    private val scheduler: TickScheduler,
    private val interactions: Interactions,
) : PersistentTickTasks.TickList<Entity> {
    val tasks = PersistentTickTasks(this)

    /** Kept as objects: a reference made per entity would allocate. */
    private val body = Consumer(::tick)
    private val tickNonPassenger = Consumer<Entity> { entity -> (entity.level() as ServerLevel).tickNonPassenger(entity) }
    private val attempt = Consumer<Entity> { entity -> Attempt.tick(tickNonPassenger, entity) }

    /**
     * Runs this tick's entities: serial-rule entities inline, in order, then the rest as one wave, entity types with
     * the costliest ticks first ([PersistentTickTasks]), on as many threads as finish the rest while the longest tick
     * runs ([TickScheduler.flatParticipants]). The wave has a home per possible participant ([WaveHomes]): each thread
     * ticks the same entities from tick to tick, so their data stays in its core's caches.
     *
     * When the game does not [run] (`/tick freeze`, between `/tick step`s), only players and vehicles carrying one tick
     * (`TickRateManager.isEntityFrozen`), so a wave would wake workers only to check each entity. The tick lists are
     * then visited on this thread, as vanilla does; the tasks keep collecting membership changes, and the next normal
     * tick dispatches them. With parallel entities off the tasks drop their state as well ([PersistentTickTasks.stop]).
     *
     * After [nanos] ([Long.MAX_VALUE] for no limit) only what [canWait] says no to still ticks.
     */
    fun run(runs: Boolean, nanos: Long) {
        for (level in server.allLevels) (level as BlockChangesAccess).`vanadium$blockChanges`().publish()
        val config = Vanadium.config()
        if (!config.parallelEntities) tasks.stop()
        if (!config.parallelEntities || !runs) {
            for (level in server.allLevels) level.entityTickList.forEach(body)
            return
        }
        val homes = if (HOMES) scheduler.workerCount() + 1 else 0
        val deadline = if (nanos == Long.MAX_VALUE) PersistentTickTasks.NO_DEADLINE else System.nanoTime() + nanos
        val waited = tasks.waited
        tasks.dispatch(config.serialEntityRulesKey(), homes, body, deadline)
        val profile = scheduler.profile() ?: return
        tasks.recordLastWave(profile, Stage.ENTITY)
        profile.recordCarriedOver(Stage.ENTITY, tasks.waited - waited)
    }

    /** What vanilla's `ServerLevel.tick` does for each entity of its tick list. */
    private fun tick(entity: Entity) {
        val level = entity.level() as ServerLevel
        if (entity.isRemoved || !Frame.ticksEntities(level) || level.tickRateManager().isEntityFrozen(entity)) return
        val traveller = entity as TravellerAccess
        if (traveller.`vanadium$isTravelling`()) return
        entity.checkDespawn()
        val distances = level.chunkSource.chunkMap.distanceManager
        if (entity !is ServerPlayer && !distances.inEntityTickingRange(entity.chunkPosition().pack())) return
        val vehicle = entity.vehicle
        if (vehicle != null) {
            if (!vehicle.isRemoved && vehicle.hasPassenger(entity)) return
            entity.stopRiding()
        }
        try {
            level.guardEntityTick(attempt, entity)
        } catch (failure: Throwable) {
            throw Frame.failed(level, failure)
        }
        if (traveller.`vanadium$isTravelling`()) traveller.`vanadium$waitHere`()
    }

    /**
     * Whether [entity] ticks on the server thread before the wave. A vehicle and its passengers execute together,
     * so the strictest member decides their thread.
     */
    fun requiresSerial(entity: Entity): Boolean = fixedSerial(entity) || changingSerial(entity)

    /** Unsafe/modded projectiles, entities that [changesManyOthers], and configured serial types. */
    override fun fixedSerial(item: Entity): Boolean {
        val config = Vanadium.config()
        return (item is Projectile && !isParallelSafeProjectile(item)) || changesManyOthers(item) ||
                config.hasSerialEntityRules() && config.isSerialEntity(BuiltInRegistries.ENTITY_TYPE.getKey(item.type))
    }

    /**
     * Exact-class whitelist of vanilla projectiles whose foreign writes (damage, effects, fire, block hits,
     * arrow pickup, redirection) are covered by [Interactions] scopes and whose ticks never teleport immediately.
     * Modded subclasses and player-coupled/explosive/AoE/teleporting projectiles (ender pearls, fishing hooks,
     * fireworks, tridents, shulker bullets, potions, large fireballs, wither skulls, dragon fireballs, wind
     * charges) stay serial on the server thread.
     */
    private fun isParallelSafeProjectile(entity: Projectile): Boolean = when (entity.javaClass) {
        Arrow::class.java,
        SpectralArrow::class.java,
        Snowball::class.java,
        ThrownEgg::class.java,
        ThrownExperienceBottle::class.java,
        LlamaSpit::class.java,
        SmallFireball::class.java,
        -> true
        else -> false
    }

    /** Serial passengers, which a hook on mounting reports (`EntityTickRuleMixin`). */
    override fun changingSerial(item: Entity): Boolean = item.passengers.any(::requiresSerial)

    /**
     * Entities whose ticks mostly change other things: blocks and entities in bulk (explosives, bosses,
     * lightning, effect clouds, fangs), containers (hopper and chest minecarts, copper golems), listeners
     * that other ticks write to (wardens) or whatever a command names. In the entity wave each of their writes
     * would queue for a lock, so they run on the server thread before it, as projectiles do.
     */
    private fun changesManyOthers(entity: Entity): Boolean =
        entity is PrimedTnt || entity is MinecartTNT || entity is AbstractMinecartContainer || entity is MinecartCommandBlock || entity is EnderDragon ||
                entity is WitherBoss || entity is EndCrystal || entity is LightningBolt || entity is AreaEffectCloud ||
                entity is EvokerFangs || entity is CopperGolem || entity is Warden

    override fun id(item: Entity): Int = item.id

    /** By identity: a respawned player reuses the old player's id. The list's map is never swapped (see the mixin). */
    override fun isMember(item: Entity): Boolean = (item.level() as ServerLevel).entityTickList.active.get(item.id) === item

    override fun owner(item: Entity): Entity? = item.vehicle

    override fun kind(item: Entity): Any = item.type

    /** Players never miss a tick, nor does what carries them or flies: a pause in those is seen at once. */
    override fun canWait(item: Entity): Boolean =
        item !is ServerPlayer && item !is Projectile && item.passengers.all(::canWait)

    override fun tick(item: Entity, body: Consumer<Entity>) = interactions.tick(item, body)

    override fun forEachMember(action: Consumer<Entity>) {
        for (level in server.allLevels) level.entityTickList.forEach(action)
    }

    override fun participants(members: Int, longestNanos: Double): Int =
        scheduler.flatParticipants(Stage.ENTITY, members, longestNanos)

    override fun runWave(groups: List<Runnable>, members: Int, participants: Int, homes: WaveHomes?) =
        scheduler.runFlat(Stage.ENTITY, groups, members, participants, homes)

    private companion object {
        /** Whether the entity wave has homes ([WaveHomes]); `-Dvanadium.entityHomes=false` claims it in list order. */
        private val HOMES = DeveloperProperties.flag("vanadium.entityHomes", true)
    }
}
