package com.synsenetwork.vanadium.poi;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.level.block.Block;

import java.util.List;

/**
 * What a villager has asked for, with the live objects that the answer is about. The workers never see it. Server
 * thread.
 *
 * @param brain    the villager's then; it gets another one with a new profession or when it grows up
 * @param deadline the game time after which nobody waits for the answer
 */
record PoiRequest(PoiSearch search, PathfinderMob body, Brain<?> brain, List<Candidate> candidates, long deadline) {
    /**
     * @param record the very object that is installed: a bed placed again at the same position has another one
     * @param block  what stood there. Vanilla keeps the record if a bed of another colour takes its place
     */
    record Candidate(PoiRecord record, Block block) {
    }

    /** Whether the villager is still the one that asked, and lives in the level. */
    boolean isCurrent(ServerLevel level) {
        return this.body.isAlive() && !this.body.isRemoved() && this.body.level() == level
                && this.body.getBrain() == this.brain;
    }
}
