package com.synsenetwork.vanadium.interest;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The tracked entities of a level by chunk, and how many of each chunk every client has. Most often that is all of
 * them or none, and a player's place shows that it has to stay so for the whole chunk. Only the other entities need
 * vanilla's test, which goes on deciding who sees whom.
 *
 * <p>Nothing is remembered about a player's place, view distance or chunks: each look reads them again. So the index is
 * right as long as it hears of every entity that comes, goes, changes its chunk or its range, and of every client that
 * gets or removes one. Server thread.
 */
public final class InterestIndex {
    /**
     * Beyond the view distance, in blocks. Vanilla rounds the distance to an entity, and one that is just too far must
     * not be left out for that.
     */
    private static final int ROUNDING = 1;

    private final Long2ObjectOpenHashMap<InterestCell> cells = new Long2ObjectOpenHashMap<>();

    /** How many entities of which groups a client has. Neither holds a 0 or an empty map. */
    private final Reference2ObjectOpenHashMap<ServerPlayerConnection, Reference2IntOpenHashMap<InterestGroup>> seen =
            new Reference2ObjectOpenHashMap<>();

    /** The number of all members. */
    private int size;

    /** Of {@link InterestProgress}. */
    private long looks;
    private long pairs;
    private long asked;

    /** Nobody may see the entity elsewhere. Those in its {@link TrackedEntityAccess#vanadium$seenBy} are counted. */
    void add(InterestMember member, int chunkX, int chunkZ) {
        if (member.isIndexed()) {
            throw new IllegalStateException("The entity is already in an index");
        }

        long chunk = ChunkPos.pack(chunkX, chunkZ);
        InterestCell cell = this.cells.get(chunk);
        if (cell == null) {
            cell = InterestCell.of(chunkX, chunkZ);
            this.cells.put(chunk, cell);
        }

        InterestGroup group = cell.groupOf(member);
        group.add(member);
        member.enter(this, group);
        this.size++;
        for (ServerPlayerConnection viewer : member.tracker().vanadium$seenBy()) {
            this.countSeen(group, viewer);
        }
    }

    void remove(InterestMember member) {
        InterestGroup group = groupOf(member);
        for (ServerPlayerConnection viewer : member.tracker().vanadium$seenBy()) {
            this.countUnseen(group, viewer);
        }
        group.remove(member);
        member.leave();
        this.size--;

        long chunk = ChunkPos.pack(group.chunkX(), group.chunkZ());
        if (this.cells.get(chunk).isEmpty()) {
            this.cells.remove(chunk);
        }
    }

    void move(InterestMember member, int chunkX, int chunkZ) {
        InterestGroup group = groupOf(member);
        if (group.chunkX() == chunkX && group.chunkZ() == chunkZ) {
            return;
        }

        this.remove(member);
        this.add(member, chunkX, chunkZ);
    }

    void noteSeen(InterestMember member, ServerPlayerConnection viewer) {
        this.countSeen(groupOf(member), viewer);
    }

    void noteUnseen(InterestMember member, ServerPlayerConnection viewer) {
        this.countUnseen(groupOf(member), viewer);
    }

    private static InterestGroup groupOf(InterestMember member) {
        InterestGroup group = member.group();
        if (group == null) {
            throw new IllegalStateException("The entity is in no index");
        }
        return group;
    }

    private void countSeen(InterestGroup group, ServerPlayerConnection viewer) {
        Reference2IntOpenHashMap<InterestGroup> counts = this.seen.get(viewer);
        if (counts == null) {
            counts = new Reference2IntOpenHashMap<>();
            this.seen.put(viewer, counts);
        }
        counts.addTo(group, 1);
    }

    private void countUnseen(InterestGroup group, ServerPlayerConnection viewer) {
        Reference2IntOpenHashMap<InterestGroup> counts = this.seen.get(viewer);
        int count = counts == null ? 0 : counts.getInt(group);
        if (count == 0) {
            throw new IllegalStateException("A client had an entity that was not counted for it");
        }

        if (count > 1) {
            counts.put(group, count - 1);
            return;
        }
        counts.removeInt(group);
        if (counts.isEmpty()) {
            this.seen.remove(viewer);
        }
    }

    /**
     * The entities for which vanilla's test could change anything for this player. For all others it would find what
     * the client already has. The list is the caller's: what follows from a test may change the index.
     */
    List<InterestMember> unsettled(Sight sight) {
        List<InterestMember> found = new ArrayList<>();
        Reference2IntOpenHashMap<InterestGroup> counts = this.seen.get(sight.viewer());
        int reach = sight.viewBlocks() + ROUNDING;
        int minX = SectionPos.blockToSectionCoord(Mth.floor(sight.x() - reach));
        int maxX = SectionPos.blockToSectionCoord(Mth.floor(sight.x() + reach));
        int minZ = SectionPos.blockToSectionCoord(Mth.floor(sight.z() - reach));
        int maxZ = SectionPos.blockToSectionCoord(Mth.floor(sight.z() + reach));

        if (this.cells.size() <= (maxX - minX + 1) * (maxZ - minZ + 1)) {
            for (InterestCell cell : this.cells.values()) {
                addUnsettled(cell, sight, counts, found);
            }
        } else {
            for (int chunkX = minX; chunkX <= maxX; chunkX++) {
                for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                    InterestCell cell = this.cells.get(ChunkPos.pack(chunkX, chunkZ));
                    if (cell != null) {
                        addUnsettled(cell, sight, counts, found);
                    }
                }
            }
            if (counts != null) {
                addSeenOutside(counts, minX, maxX, minZ, maxZ, found);
            }
        }

        this.looks++;
        this.pairs += this.size;
        this.asked += found.size();
        return found;
    }

    /** What the client has and is out of reach since the player's last look. */
    private static void addSeenOutside(Reference2IntOpenHashMap<InterestGroup> counts, int minX, int maxX, int minZ,
                                       int maxZ, List<InterestMember> found) {
        for (InterestGroup group : counts.keySet()) {
            boolean isInside = group.chunkX() >= minX && group.chunkX() <= maxX
                    && group.chunkZ() >= minZ && group.chunkZ() <= maxZ;
            if (!isInside) {
                group.addAllTo(found);
            }
        }
    }

    private static void addUnsettled(InterestCell cell, Sight sight,
                                     @Nullable Reference2IntOpenHashMap<InterestGroup> counts,
                                     List<InterestMember> found) {
        InterestGroup shownToAll = cell.shownToAll();
        int seen = counts == null ? 0 : counts.getInt(shownToAll);
        boolean isSettled = shownToAll.size() == 0
                || seen == 0 && isOutOfSight(shownToAll, sight)
                || seen == shownToAll.size() && isInSight(shownToAll, sight);
        if (!isSettled) {
            shownToAll.addAllTo(found);
        }

        // Whom a selective entity shows itself to has to be asked each time, unless it is out of sight anyway.
        InterestGroup selective = cell.selective();
        seen = counts == null ? 0 : counts.getInt(selective);
        if (selective.size() != 0 && (seen != 0 || !isOutOfSight(selective, sight))) {
            selective.addAllTo(found);
        }
    }

    /**
     * Whether no entity can be seen, wherever in the chunk it is. Vanilla subtracts, squares and adds the same way, so
     * with this the rounded distance to an entity is never less than the one to the chunk's nearest edge.
     */
    private static boolean isOutOfSight(InterestGroup group, Sight sight) {
        double x = nearest(sight.x(), group.chunkX());
        double z = nearest(sight.z(), group.chunkZ());
        double range = Math.min(sight.scaled(group.widest()), sight.viewBlocks());
        return x * x + z * z > range * range || !sight.hasChunk(group.chunkX(), group.chunkZ());
    }

    /** Whether each entity that is shown to all is seen, wherever in the chunk it is. */
    private static boolean isInSight(InterestGroup group, Sight sight) {
        double x = farthest(sight.x(), group.chunkX());
        double z = farthest(sight.z(), group.chunkZ());
        double range = Math.min(sight.scaled(group.narrowest()), sight.viewBlocks());
        return x * x + z * z <= range * range && sight.hasChunk(group.chunkX(), group.chunkZ());
    }

    /** From a block coordinate to the nearest place in the chunk, along one axis. */
    private static double nearest(double from, int chunk) {
        double start = SectionPos.sectionToBlockCoord(chunk);
        double end = start + SectionPos.SECTION_SIZE;
        return Math.max(0, Math.max(start - from, from - end));
    }

    /** From a block coordinate to the farthest place in the chunk, along one axis. */
    private static double farthest(double from, int chunk) {
        double start = SectionPos.sectionToBlockCoord(chunk);
        double end = start + SectionPos.SECTION_SIZE;
        return Math.max(Math.abs(from - start), Math.abs(from - end));
    }

    /** The entities that the client has. The list is the caller's. */
    public List<InterestMember> seenBy(ServerPlayerConnection viewer) {
        List<InterestMember> found = new ArrayList<>();
        Reference2IntOpenHashMap<InterestGroup> counts = this.seen.get(viewer);
        if (counts != null) {
            for (InterestGroup group : counts.keySet()) {
                group.addAllTo(found);
            }
            found.removeIf(member -> !member.tracker().vanadium$seenBy().contains(viewer));
        }
        return found;
    }

    /** Append just the members whose chunk the viewer has received. */
    void addInChunk(long chunk, List<InterestMember> found) {
        InterestCell cell = this.cells.get(chunk);
        if (cell != null) {
            cell.shownToAll().addAllTo(found);
            cell.selective().addAllTo(found);
        }
    }

    /** How many entities there are. */
    public int size() {
        return this.size;
    }

    public InterestProgress progress() {
        return new InterestProgress(this.looks, this.pairs, this.asked);
    }
}
