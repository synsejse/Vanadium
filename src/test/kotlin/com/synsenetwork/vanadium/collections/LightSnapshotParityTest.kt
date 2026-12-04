package com.synsenetwork.vanadium.collections

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.chunk.DataLayer
import net.minecraft.world.level.chunk.LightChunk
import net.minecraft.world.level.chunk.LightChunkGetter
import net.minecraft.world.level.lighting.BlockLightSectionStorage
import net.minecraft.world.level.lighting.DataLayerStorageMap
import net.minecraft.world.level.lighting.LayerLightSectionStorage
import net.minecraft.world.level.lighting.SkyLightSectionStorage
import org.junit.jupiter.api.Timeout

/**
 * Drives vanilla's block and sky light storages (unit tests apply no mixins) twice through one random script of the
 * light engine's storage calls: once as shipped, once with the section maps `DataLayerStorageMapMixin` installs.
 * After every batch both must publish the same visible sections, light values and (sky) top sections, and every
 * earlier snapshot must still read as it did when it was published.
 */
class LightSnapshotParityTest {
    @Test
    @Timeout(60)
    fun blockLightMatchesVanilla() = parity(BlockLightSectionStorage::class.java, seed = 11)

    @Test
    @Timeout(60)
    fun skyLightMatchesVanilla() = parity(SkyLightSectionStorage::class.java, seed = 12)

    private fun parity(type: Class<out LayerLightSectionStorage<*>>, seed: Int) {
        val vanilla = create(type)
        val shared = create(type)
        for (name in listOf("updatingSectionData", "visibleSectionData")) {
            val sections = field(LayerLightSectionStorage::class.java, name).get(shared)
            @Suppress("UNCHECKED_CAST")
            val map = MAP.get(sections) as Long2ObjectOpenHashMap<DataLayer>
            val replacement = CopyOnWriteLongObjectOpenHashMap<DataLayer>()
            replacement.putAll(map)
            MAP.set(sections, replacement)
        }

        val random = Random(seed)
        val snapshots = ArrayList<Triple<Any, Any, Map<Long, Int>>>()
        repeat(BATCHES) { batch ->
            repeat(random.nextInt(1, 40)) {
                val section = SectionPos.asLong(random.nextInt(-3, 3), random.nextInt(-4, 4), random.nextInt(-3, 3))
                val column = SectionPos.getZeroNode(section)
                when (random.nextInt(20)) {
                    in 0..5 -> both(vanilla, shared, UPDATE_STATUS, section, random.nextInt(3) == 0)
                    6, 7 -> both(vanilla, shared, SET_LIGHT_ENABLED, column, random.nextBoolean())
                    8 -> both(vanilla, shared, RETAIN_DATA, column, random.nextBoolean())
                    9 -> {
                        val bytes = if (random.nextInt(3) == 0) null else random.nextBytes(DataLayer.SIZE)
                        // Each storage takes ownership of (and may later write) its own layer.
                        QUEUE_SECTION_DATA.invoke(vanilla, section, bytes?.let { DataLayer(it.clone()) })
                        QUEUE_SECTION_DATA.invoke(shared, section, bytes?.let { DataLayer(it.clone()) })
                    }
                    else -> {
                        val storing = STORING.invoke(vanilla, section) as Boolean
                        assertEquals(storing, STORING.invoke(shared, section), "storing ${SectionPos.of(section)}")
                        if (storing) {
                            val block = randomBlock(random, section)
                            both(vanilla, shared, SET_STORED_LEVEL, block, random.nextInt(16))
                        }
                    }
                }
            }
            both(vanilla, shared, MARK_NEW_INCONSISTENCIES, null)
            both(vanilla, shared, SWAP_SECTION_MAP)

            val visible = VISIBLE.get(shared)
            assertIs<CopyOnWriteLongObjectOpenHashMap<*>>(MAP.get(visible), "copy() built the snapshot from map.clone()")
            assertEquals(fingerprint(VISIBLE.get(vanilla)), fingerprint(visible), "visible sections after batch $batch")
            for (section in SECTIONS) {
                assertContentEquals(data(DATA_LAYER_DATA.invoke(vanilla, section)), data(DATA_LAYER_DATA.invoke(shared, section)))
                repeat(2) {
                    val block = randomBlock(random, section)
                    assertEquals(LIGHT_VALUE.invoke(vanilla, block), LIGHT_VALUE.invoke(shared, block), "light at ${BlockPos.of(block)}")
                }
            }
            if (type == SkyLightSectionStorage::class.java) {
                for (section in SECTIONS) {
                    val column = SectionPos.getZeroNode(section)
                    assertEquals(TOP_SECTION.invoke(vanilla, column), TOP_SECTION.invoke(shared, column), "top section")
                }
            }
            if (batch % 10 == 0) {
                snapshots.add(Triple(VISIBLE.get(vanilla), visible, fingerprint(visible)))
            }
        }
        assertTrue(snapshots.size > 10)
        for ((vanillaSnapshot, sharedSnapshot, published) in snapshots) {
            assertEquals(published, fingerprint(vanillaSnapshot), "vanilla snapshot changed after publication")
            assertEquals(published, fingerprint(sharedSnapshot), "shared snapshot changed after publication")
        }
    }

    private fun both(vanilla: Any, shared: Any, method: Method, vararg args: Any?) {
        assertEquals(method.invoke(vanilla, *args), method.invoke(shared, *args), method.name)
    }

    private fun randomBlock(random: Random, section: Long): Long = BlockPos.asLong(
        SectionPos.sectionToBlockCoord(SectionPos.x(section), random.nextInt(16)),
        SectionPos.sectionToBlockCoord(SectionPos.y(section), random.nextInt(16)),
        SectionPos.sectionToBlockCoord(SectionPos.z(section), random.nextInt(16)),
    )

    /** Content hash of every section a snapshot holds in the script's area; absent sections are left out. */
    private fun fingerprint(sections: Any): Map<Long, Int> {
        val result = HashMap<Long, Int>()
        for (section in SECTIONS) {
            val layer = GET_LAYER.invoke(sections, section) as DataLayer? ?: continue
            result[section] = layer.copy().data.contentHashCode()
        }
        return result
    }

    private fun data(layer: Any?): ByteArray? = (layer as DataLayer?)?.copy()?.data

    private companion object {
        const val BATCHES = 300

        /** The script's area, one section wider on every side. */
        val SECTIONS = buildList {
            for (x in -4..3) for (y in -5..4) for (z in -4..3) add(SectionPos.asLong(x, y, z))
        }

        val CHUNKS = object : LightChunkGetter {
            override fun getChunkForLighting(x: Int, z: Int): LightChunk? = null

            override fun getLevel(): BlockGetter = error("storages never read the level")
        }

        val LAYER = LayerLightSectionStorage::class.java
        val MAP: Field = field(DataLayerStorageMap::class.java, "map")
        val VISIBLE: Field = field(LAYER, "visibleSectionData")
        val UPDATE_STATUS = method(LAYER, "updateSectionStatus", Long::class.java, Boolean::class.java)
        val SET_LIGHT_ENABLED = method(LAYER, "setLightEnabled", Long::class.java, Boolean::class.java)
        val RETAIN_DATA = method(LAYER, "retainData", Long::class.java, Boolean::class.java)
        val QUEUE_SECTION_DATA = method(LAYER, "queueSectionData", Long::class.java, DataLayer::class.java)
        val STORING = method(LAYER, "storingLightForSection", Long::class.java)
        val SET_STORED_LEVEL = method(LAYER, "setStoredLevel", Long::class.java, Int::class.java)
        val MARK_NEW_INCONSISTENCIES = LAYER.declaredMethods.single { it.name == "markNewInconsistencies" }.apply { isAccessible = true }
        val SWAP_SECTION_MAP = method(LAYER, "swapSectionMap")
        val DATA_LAYER_DATA = method(LAYER, "getDataLayerData", Long::class.java)
        val LIGHT_VALUE = method(LAYER, "getLightValue", Long::class.java)
        val TOP_SECTION = method(SkyLightSectionStorage::class.java, "getTopSectionY", Long::class.java)
        val GET_LAYER = method(DataLayerStorageMap::class.java, "getLayer", Long::class.java)

        fun create(type: Class<out LayerLightSectionStorage<*>>): Any =
            type.getDeclaredConstructor(LightChunkGetter::class.java).apply { isAccessible = true }.newInstance(CHUNKS)

        fun field(owner: Class<*>, name: String): Field = owner.getDeclaredField(name).apply { isAccessible = true }

        fun method(owner: Class<*>, name: String, vararg types: Class<*>): Method =
            owner.getDeclaredMethod(name, *types).apply { isAccessible = true }
    }
}
