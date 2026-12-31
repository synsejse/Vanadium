package com.synsenetwork.vanadium.entity

import java.util.function.Predicate
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.ai.targeting.TargetingConditions

/**
 * A level's players and where they were when a step of the frame began. Every mob asks in most of its ticks who is
 * nearest (to despawn, follow, look or attack), and vanilla puts the question to every player: whether they hold wheat,
 * can be seen and so on, and only then how far they are. With 250 players and 2,000 mobs that took a fifth of the
 * entity wave (crowd bench, 2026-12-31). Here the distance comes first, from an array, and only a player nearer than the
 * best so far is asked the rest.
 *
 * The level has one while spawning, entities and block entities run ([PlayerPositionsAccess]); otherwise vanilla's
 * methods answer. A player who moves meanwhile is found where they were.
 */
class PlayerPositions(players: List<ServerPlayer>) {
    private val players = players.toTypedArray()
    private val xs = DoubleArray(this.players.size) { this.players[it].x }
    private val ys = DoubleArray(this.players.size) { this.players[it].y }
    private val zs = DoubleArray(this.players.size) { this.players[it].z }

    private fun distanceSqr(player: Int, x: Double, y: Double, z: Double): Double {
        val dx = xs[player] - x
        val dy = ys[player] - y
        val dz = zs[player] - z
        return dx * dx + dy * dy + dz * dz
    }

    /** `EntityGetter.getNearestPlayer`: any distance is in a negative [range]. */
    fun nearest(x: Double, y: Double, z: Double, range: Double, accepts: Predicate<Entity>?): ServerPlayer? {
        var best = if (range < 0) Double.POSITIVE_INFINITY else range * range
        var nearest: ServerPlayer? = null
        for (i in players.indices) {
            val distance = distanceSqr(i, x, y, z)
            if (distance >= best || accepts != null && !accepts.test(players[i])) continue
            best = distance
            nearest = players[i]
        }
        return nearest
    }

    /**
     * `ServerEntityGetter.getNearestPlayer`: the nearest to a point of those who meet [conditions], whose range is measured
     * from [source].
     */
    fun nearest(level: ServerLevel, conditions: TargetingConditions, source: LivingEntity?, x: Double, y: Double, z: Double): ServerPlayer? {
        val limited = source != null && conditions.range > 0 && !rangesVary
        val reach = if (limited) maxOf(conditions.range, LEAST_RANGE) else 0.0
        var best = Double.POSITIVE_INFINITY
        var nearest: ServerPlayer? = null
        for (i in players.indices) {
            val distance = distanceSqr(i, x, y, z)
            if (distance >= best) continue
            if (limited && distanceSqr(i, source.x, source.y, source.z) > reach * reach) continue
            if (!conditions.test(level, source, players[i])) continue
            best = distance
            nearest = players[i]
        }
        return nearest
    }

    /** `EntityGetter.hasNearbyAlivePlayer`. */
    fun hasAliveWithin(x: Double, y: Double, z: Double, range: Double): Boolean {
        for (i in players.indices) {
            if (range >= 0 && distanceSqr(i, x, y, z) >= range * range) continue
            if (!players[i].isSpectator && players[i].isAlive) return true
        }
        return false
    }

    companion object {
        /** `TargetingConditions` never tests a shorter one. */
        private const val LEAST_RANGE = 2.0

        /**
         * Whether there is an item that makes its wearer easier to see, so that a mob may see them beyond its range. Only data packs
         * and commands make such items.
         */
        @JvmField
        @Volatile
        var rangesVary = false
    }
}
