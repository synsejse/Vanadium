package com.synsenetwork.vanadium.drop;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * The entities of one level that stop others, such as boats and shulkers, found once per tick for all items in a
 * section. Vanilla searches around every single item, twice. One per level. Server thread.
 */
final class SolidEntities {
    private final ServerLevel level;

    /** How far around a section an item in it asks, in blocks. */
    private final double reach;

    /** By packed section position. */
    private final Long2ObjectOpenHashMap<List<Entity>> bySection = new Long2ObjectOpenHashMap<>();

    SolidEntities(ServerLevel level, double reach) {
        this.level = level;
        this.reach = reach;
    }

    /** At the start of each tick, as they move on. */
    void clear() {
        this.bySection.clear();
    }

    /**
     * Whether one of them is in the region of an item.
     *
     * @param item where it is, which the region doesn't exceed by more than the reach
     */
    boolean areIn(AABB region, Entity item) {
        int sectionX = SectionPos.posToSectionCoord(item.getX());
        int sectionY = SectionPos.posToSectionCoord(item.getY());
        int sectionZ = SectionPos.posToSectionCoord(item.getZ());
        long section = SectionPos.asLong(sectionX, sectionY, sectionZ);
        List<Entity> solids = this.bySection.get(section);
        if (solids == null) {
            solids = this.find(sectionX, sectionY, sectionZ);
            this.bySection.put(section, solids);
        }

        for (int i = 0; i < solids.size(); i++) {
            Entity solid = solids.get(i);
            if (!solid.isRemoved() && solid.getBoundingBox().intersects(region)) {
                return true;
            }
        }
        return false;
    }

    private List<Entity> find(int sectionX, int sectionY, int sectionZ) {
        int x = SectionPos.sectionToBlockCoord(sectionX);
        int y = SectionPos.sectionToBlockCoord(sectionY);
        int z = SectionPos.sectionToBlockCoord(sectionZ);
        AABB around = new AABB(x, y, z, x + SectionPos.SECTION_SIZE, y + SectionPos.SECTION_SIZE,
                z + SectionPos.SECTION_SIZE).inflate(this.reach);
        return this.level.getEntities((Entity) null, around,
                entity -> !entity.isSpectator() && entity.canBeCollidedWith(null));
    }
}
