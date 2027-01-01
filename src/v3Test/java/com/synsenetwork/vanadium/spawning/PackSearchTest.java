package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.spawning.PackTerrain.Layer;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PackSearchTest {
    private static final int PACKS = 3;

    /** Vanilla's longest step along an axis. */
    private static final int MAX_STEP = 5;

    /** At negative coordinates, on a border between sections. */
    private static final SpawnStart START = new SpawnStart(-16, 0, -33, 7);

    private final PackSearch search = new PackSearch(PackTerrain.MATERIALS);

    private List<SpawnSite[]> find(SpawnStart start, TerrainView terrain) {
        List<SpawnSite[]> packs = new ArrayList<>();
        assertTrue(this.search.search(start, terrain, packs), "terrain was missing");
        return packs;
    }

    @Test
    void packsWanderOverOpenGround() {
        List<SpawnSite[]> packs = this.find(START, PackTerrain.ground());
        assertEquals(PACKS, packs.size());
        for (SpawnSite[] pack : packs) {
            assertEquals(PackSearch.MAX_PACK_STEPS, pack.length);
            int x = START.x();
            int z = START.z();
            for (int step = 0; step < pack.length; step++) {
                SpawnSite site = pack[step];
                assertEquals(step, site.step());
                assertEquals(START.y(), site.y());
                assertTrue(Math.abs(site.x() - x) <= MAX_STEP && Math.abs(site.z() - z) <= MAX_STEP,
                        "a step is too long");
                x = site.x();
                z = site.z();
            }
        }
    }

    @Test
    void theSeedDecidesTheWay() {
        SpawnSite[] first = this.find(START, PackTerrain.ground()).getFirst();
        assertArrayEquals(first, this.find(START, PackTerrain.ground()).getFirst());
        SpawnStart other = new SpawnStart(START.x(), START.y(), START.z(), START.seed() + 1);
        assertNotEquals(List.of(first), List.of(this.find(other, PackTerrain.ground()).getFirst()));
    }

    @Test
    void aMonsterNeedsGroundAndRoomForFeetAndHead() {
        Layer ground = new Layer(-1, PackTerrain.STONE);
        assertTrue(this.find(START, PackTerrain.of()).isEmpty(), "in the air");
        assertTrue(this.find(new SpawnStart(0, 1, 0, 1), PackTerrain.ground()).isEmpty(), "above the ground");
        assertTrue(this.find(START, PackTerrain.of(ground, new Layer(0, PackTerrain.WATER))).isEmpty(), "in water");
        assertTrue(this.find(START, PackTerrain.of(ground, new Layer(1, PackTerrain.STONE))).isEmpty(),
                "under a low roof");
        assertFalse(this.find(START, PackTerrain.of(ground, new Layer(2, PackTerrain.STONE))).isEmpty());
        assertTrue(this.find(START, PackTerrain.of(new Layer(-1, PackTerrain.WATER))).isEmpty(), "on water");
    }

    /** The other side of the border still counts, and the caller hears that something was missing. */
    @Test
    void thereIsNoSiteInMissingTerrain() {
        int missing = SectionPos.blockToSectionCoord(START.x());
        List<SpawnSite[]> packs = new ArrayList<>();
        boolean complete = true;
        for (int seed = 0; seed < 8; seed++) {
            complete &= this.search.search(new SpawnStart(START.x(), 0, START.z(), seed),
                    PackTerrain.groundWithout(missing), packs);
        }
        assertFalse(complete);
        assertFalse(packs.isEmpty());
        for (SpawnSite[] pack : packs) {
            for (SpawnSite site : pack) {
                assertNotEquals(missing, SectionPos.blockToSectionCoord(site.x()));
            }
        }

        // Nothing of it is left for the next search.
        assertEquals(PACKS, this.find(START, PackTerrain.ground()).size());
    }
}
