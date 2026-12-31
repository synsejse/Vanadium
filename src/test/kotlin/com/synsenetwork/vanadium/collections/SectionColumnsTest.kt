package com.synsenetwork.vanadium.collections

import java.util.BitSet
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos

class SectionColumnsTest {
    private val columns = SectionColumns<String>(BOTTOM, HEIGHT)
    private val chunk = ChunkPos.pack(-3, 7)

    private fun section(y: Int) = SectionPos.asLong(-3, y, 7)

    @Test
    fun emptyColumnHasEveryEmptySection() {
        assertNull(columns.get(section(BOTTOM)))
        assertNull(columns.occupied(chunk))
        columns.addEmpty(chunk)
        for (y in BOTTOM until BOTTOM + HEIGHT) assertEquals(Optional.empty(), columns.get(section(y)))
        assertNull(columns.get(section(BOTTOM - 1)))
        assertNull(columns.get(section(BOTTOM + HEIGHT)))
        assertEquals(BitSet(), columns.occupied(chunk))
        assertEquals(HEIGHT, columns.size)
        assertNull(columns.get(SectionPos.asLong(7, BOTTOM, -3)), "another column")
    }

    @Test
    fun writesStayInTheirColumn() {
        val other = ChunkPos.pack(4, 4)
        columns.addEmpty(chunk)
        columns.addEmpty(other)
        val value = Optional.of("bell")
        assertEquals(Optional.empty(), columns.put(section(5), value))
        assertSame(value, columns.get(section(5)))
        assertEquals(BitSet().apply { set(5 - BOTTOM) }, columns.occupied(chunk))
        assertEquals(BitSet(), columns.occupied(other))
        columns.addEmpty(chunk)
        assertSame(value, columns.get(section(5)), "a loaded column was replaced")
        assertSame(value, columns.put(section(5), Optional.empty()))
        assertEquals(BitSet(), columns.occupied(chunk))
        assertFailsWith<IllegalArgumentException> { columns.put(section(BOTTOM + HEIGHT), value) }
    }

    /** Vanilla stores a loaded column section by section, and C2ME removes it so. */
    @Test
    fun aPartOfAColumnIsNotTakenForTheWhole() {
        for (y in BOTTOM until BOTTOM + HEIGHT) {
            assertNull(columns.occupied(chunk), "before section $y")
            columns.put(section(y), if (y == 5) Optional.of("bed") else Optional.empty())
        }
        assertEquals(BitSet().apply { set(5 - BOTTOM) }, columns.occupied(chunk))
        for (y in BOTTOM until BOTTOM + HEIGHT) {
            columns.remove(section(y))
            assertNull(columns.occupied(chunk), "after section $y")
            assertNull(columns.get(section(y)))
        }
        assertTrue(columns.isEmpty())
        assertNull(columns.remove(section(BOTTOM)))
        columns.put(section(3), Optional.of("bed"))
        assertEquals(mapOf(section(3) to Optional.of("bed")), columns.toMap())
    }

    @Test
    fun concurrentWritesToOneColumnAreKept() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(HEIGHT)
        try {
            val jobs = (BOTTOM until BOTTOM + HEIGHT).map { y ->
                pool.submit {
                    check(start.await(5, TimeUnit.SECONDS))
                    for (i in 0..500) columns.put(section(y), Optional.of("$y/$i"))
                }
            }
            start.countDown()
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        for (y in BOTTOM until BOTTOM + HEIGHT) assertEquals(Optional.of("$y/500"), columns.get(section(y)))
        assertEquals(HEIGHT, columns.occupied(chunk)!!.cardinality())
    }

    private companion object {
        const val BOTTOM = -4
        const val HEIGHT = 24
    }
}
