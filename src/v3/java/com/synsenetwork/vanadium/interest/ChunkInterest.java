package com.synsenetwork.vanadium.interest;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;

/**
 * Brings a player's view of a level's entities up to date in place of vanilla's tests of all of them: owns the level's
 * {@link InterestIndex} and has vanilla test what the index can't decide. Belongs to the level's {@link ChunkMap} and
 * lasts as long. Server thread.
 */
public final class ChunkInterest {
    private final ChunkMap chunks;
    private final InterestIndex index = new InterestIndex();
    private final ShownToAll shownToAll = new ShownToAll();

    public ChunkInterest(ChunkMap chunks) {
        this.chunks = chunks;
    }

    public static ChunkInterest of(ServerLevel level) {
        return ((ChunkInterestAccess) level.getChunkSource().chunkMap).vanadium$interest();
    }

    /** After vanilla has begun to track the entity, and before anybody sees it. */
    public void add(TrackedEntityAccess tracker) {
        Entity entity = tracker.vanadium$entity();
        int range = PassengerRanges.widest(entity, tracker.vanadium$range());
        InterestMember member = this.shownToAll.get(entity.getClass())
                ? InterestMember.shownToAll(tracker, range) : InterestMember.selective(tracker, range);

        this.index.add(member, entity.chunkPosition().x(), entity.chunkPosition().z());
        ((InterestedEntityAccess) entity).vanadium$setInterest(member);
    }

    /** After vanilla has stopped to track the entity, and before the clients that have it remove it. */
    public void remove(TrackedEntityAccess tracker) {
        InterestedEntityAccess entity = (InterestedEntityAccess) tracker.vanadium$entity();
        InterestMember member = entity.vanadium$interest();
        if (member == null || member.tracker() != tracker) {
            throw new IllegalStateException("The entity was tracked and is not in the index");
        }

        this.index.remove(member);
        entity.vanadium$setInterest(null);
    }

    /** The player comes to see and stops to see what vanilla's test of every entity would find. */
    public void update(ServerPlayer player) {
        int viewDistance = ((ChunkInterestAccess) this.chunks).vanadium$viewDistance(player);
        PlayerSight sight = new PlayerSight(player, this.chunks, SectionPos.sectionToBlockCoord(viewDistance));
        update(player, this.index.unsettled(sight));
    }

    /** After the closing packet of a batch. A stationary player may have had their last move before the chunks. */
    public void sent(ServerPlayer player, List<LevelChunk> chunks) {
        List<InterestMember> inside = new ArrayList<>();
        for (LevelChunk chunk : chunks) {
            this.index.addInChunk(chunk.getPos().pack(), inside);
        }
        update(player, inside);
    }

    private static void update(ServerPlayer player, List<InterestMember> members) {
        for (InterestMember member : members) {
            // A mod that hears of an earlier one may have removed it.
            if (member.isIndexed()) {
                member.tracker().vanadium$updatePlayer(player);
            }
        }
    }

    /** The player leaves the level, and sees nothing of it any more. */
    public void forget(ServerPlayer player) {
        for (InterestMember member : this.index.seenBy(player.connection)) {
            if (member.isIndexed()) {
                member.tracker().vanadium$removePlayer(player);
            }
        }
    }

    public InterestProgress progress() {
        return this.index.progress();
    }

    /** For tests. */
    public InterestIndex index() {
        return this.index;
    }
}
