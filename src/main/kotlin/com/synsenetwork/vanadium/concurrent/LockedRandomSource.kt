package com.synsenetwork.vanadium.concurrent

import net.minecraft.util.RandomSource
import net.minecraft.world.level.levelgen.PositionalRandomFactory

/** [source] for several threads, whose draws interleave: each is made under the monitor of [source]. */
class LockedRandomSource(private val source: RandomSource) : RandomSource {
    override fun fork(): RandomSource = synchronized(source) { source.fork() }
    override fun forkPositional(): PositionalRandomFactory = synchronized(source) { source.forkPositional() }
    override fun setSeed(seed: Long) = synchronized(source) { source.setSeed(seed) }
    override fun nextInt(): Int = synchronized(source) { source.nextInt() }
    override fun nextInt(bound: Int): Int = synchronized(source) { source.nextInt(bound) }
    override fun nextLong(): Long = synchronized(source) { source.nextLong() }
    override fun nextBoolean(): Boolean = synchronized(source) { source.nextBoolean() }
    override fun nextFloat(): Float = synchronized(source) { source.nextFloat() }
    override fun nextDouble(): Double = synchronized(source) { source.nextDouble() }
    override fun nextGaussian(): Double = synchronized(source) { source.nextGaussian() }
}
