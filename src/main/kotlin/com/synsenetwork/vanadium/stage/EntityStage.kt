package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.config.DeveloperProperties
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.WaveHomes
import it.unimi.dsi.fastutil.ints.Int2ObjectMap
import net.minecraft.core.registries.BuiltInRegistries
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
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT
import net.minecraft.world.level.entity.EntityTickList
import java.util.function.Consumer

/**
 * Per-level ENTITY collection: vanilla's whole per-entity body runs as each entity's task, and the tasks form
 * one wave with no regions. Each task owns its entity ([Interactions]). Tasks persist across ticks
 * ([PersistentTickTasks]): the tick list reports adds and removes, and portal entry and mounting report
 * possible serial-rule changes, so an unchanged level dispatches without visiting its entities.
 * [active] is the tick list's map, which `EntityTickListMixin` installs once and never swaps.
 */
class EntityStage(private val list: EntityTickList, private val active: Int2ObjectMap<Entity>) : PersistentTickTasks.TickList<Entity> {
    val tasks = PersistentTickTasks(this)

    /**
     * Runs this tick's entities: serial-rule entities inline with [body], in order, then the rest as one wave,
     * entity types with the costliest ticks first ([PersistentTickTasks]), on as many threads as finish the rest
     * while the longest tick runs ([TickScheduler.flatParticipants]). The wave has a home per possible participant
     * ([WaveHomes]): each thread ticks the same entities from tick to tick, so their data stays in its core's caches.
     *
     * When the game does not [runsNormally] (`/tick freeze`, between `/tick step`s), vanilla's body skips every
     * entity but players and vehicles carrying one (`TickRateManager.isEntityFrozen`), so a wave would wake workers
     * only to check each entity. The tick list then runs [body] serially on this thread, exactly as vanilla does;
     * tracking keeps collecting membership changes, and the next normal tick dispatches them.
     *
     * With parallel entities off the tasks drop their state ([PersistentTickTasks.stop]) and [body] runs serially.
     */
    fun dispatch(body: Consumer<Entity>, runsNormally: Boolean) {
        val config = Vanadium.config
        if (!config.enabled || !config.parallelEntities) {
            tasks.stop()
            list.forEach(body)
            return
        }
        if (!runsNormally) {
            list.forEach(body)
            return
        }
        val scheduler = Vanadium.scheduler
        val homes = if (HOMES) scheduler.workerCount + 1 else 0
        tasks.dispatch(config.serialEntityRulesKey(), scheduler.detailedDiagnostics, homes, body)
        val profile = scheduler.profile
        if (profile != null) tasks.recordLastWave(profile, Stage.ENTITY)
    }

    /** Updates persistent entity tasks ahead of a shared multi-dimension wave; returns parallel entity count. */
    fun prepareForMulti(): Int =
        tasks.prepareForBatch(Vanadium.config.serialEntityRulesKey(), Vanadium.scheduler.detailedDiagnostics)

    /** Runs this level's serial entities inline and appends its parallel groups to [out]. */
    fun collectMulti(participants: Int, body: Consumer<Entity>, out: MutableList<Runnable>) {
        tasks.collectBatch(participants, body, out)
    }

    /** Completes learning and profiling after a shared multi-dimension entity wave. */
    fun finishMulti(completed: Boolean) {
        tasks.finishBatch(completed)
        val profile = Vanadium.scheduler.profile
        if (completed && profile != null) tasks.recordLastWave(profile, Stage.ENTITY)
    }

    /**
     * Whether [entity] ticks on the server thread before the wave. A vehicle and its passengers execute together,
     * so the strictest member decides their thread.
     */
    fun requiresSerial(entity: Entity): Boolean = fixedSerial(entity) || changingSerial(entity)

    /** Unsafe/modded projectiles, entities that [changesManyOthers], and configured serial types. */
    override fun fixedSerial(item: Entity): Boolean {
        val config = Vanadium.config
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

    /** Portal contact and serial passengers, which portal-entry and mount hooks report (`EntityTickRuleMixin`). */
    override fun changingSerial(item: Entity): Boolean =
        item.portalProcess?.isInsidePortalThisTick == true || item.passengers.any(::requiresSerial)

    /**
     * Entities whose ticks mostly change other things: blocks and entities in bulk (explosives, bosses,
     * lightning, effect clouds, fangs), containers (hopper and chest minecarts, copper golems) or listeners
     * that other ticks write to (wardens). In the entity wave each of their writes would queue for a lock,
     * so they run on the server thread before it, as projectiles do.
     */
    private fun changesManyOthers(entity: Entity): Boolean =
        entity is PrimedTnt || entity is MinecartTNT || entity is AbstractMinecartContainer || entity is EnderDragon ||
                entity is WitherBoss || entity is EndCrystal || entity is LightningBolt || entity is AreaEffectCloud ||
                entity is EvokerFangs || entity is CopperGolem || entity is Warden

    override fun id(item: Entity): Int = item.id

    /** By identity: a respawned player reuses the old player's id. [active] is never swapped (see the mixin). */
    override fun isMember(item: Entity): Boolean = active.get(item.id) === item

    override fun owner(item: Entity): Entity? = item.vehicle

    override fun label(item: Entity): String = BuiltInRegistries.ENTITY_TYPE.getKey(item.type).toString()

    override fun kind(item: Entity): Any = item.type

    override fun tick(item: Entity, body: Consumer<Entity>) = Interactions.tick(item, body)

    override fun forEachMember(action: Consumer<Entity>) = list.forEach(action)

    override fun participants(members: Int, longestNanos: Double): Int =
        Vanadium.scheduler.flatParticipants(Stage.ENTITY, members, longestNanos)

    override fun runWave(groups: List<Runnable>, members: Int, participants: Int, homes: WaveHomes?) =
        Vanadium.scheduler.runFlat(Stage.ENTITY, groups, members, participants, homes)

    private companion object {
        /** Whether the entity wave has homes ([WaveHomes]); `-Dvanadium.entityHomes=false` claims it in list order. */
        private val HOMES = DeveloperProperties.boolean("vanadium.entityHomes", true)
    }
}
