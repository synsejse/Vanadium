package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Objects;

/**
 * The mobs of one level that count for natural spawning, by chunk. Each that comes, goes or moves to another chunk
 * changes the numbers at once, so nobody goes through all of them. {@link #capture} copies the chunks that changed for
 * the next {@link SpawnCensus}, and {@link #addArrivals} adds the mobs that the newest one doesn't have yet.
 *
 * <p>Knows nothing of the live level, so it can be tested without one. Server thread.
 */
final class CountedMobs {
    private static final MobCategory[] CATEGORIES = MobCategory.values();
    private static final MobCharge[] NO_CHARGES = {};

    /** Mobs that no census has yet. With more of them nothing spawns until one has. Chosen, not measured. */
    static final int MAX_ARRIVALS = 512;

    private static final class Column {
        private final int[] mobs = new int[CATEGORIES.length];

        /** By object: two mobs in one block have equal ones. */
        private final ReferenceOpenHashSet<MobCharge> charges = new ReferenceOpenHashSet<>();

        /** The charges as they were captured, or null if they have changed. */
        private MobCharge @Nullable [] capturedCharges = NO_CHARGES;

        /** Also those that don't count for players. */
        private int size;

        /** Whether it is in {@link CountedMobs#changed}. */
        private boolean isChanged;
    }

    /** @param revision of the first request that has the mob */
    private record Arrival(SpawnMember member, long revision) {
    }

    /** By packed position. One that is empty stays until it was captured. */
    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private final LongArrayList changed = new LongArrayList();

    /** In the whole level, by the ordinal of the category. */
    private final int[] totals = new int[CATEGORIES.length];

    private final ArrayDeque<Arrival> arrivals = new ArrayDeque<>();
    private long nextRevision = 1;

    /** Of the request that has the last mob for which there was no place in {@link #arrivals}, or 0. */
    private long overflowRevision;

    /** Does nothing if it counts already. */
    void count(SpawnMember member) {
        if (member.isCounted) {
            return;
        }
        member.isCounted = true;
        this.totals[member.category.ordinal()]++;
        this.addToColumn(member);

        if (this.arrivals.size() < MAX_ARRIVALS) {
            this.arrivals.add(new Arrival(member, this.nextRevision));
        } else {
            this.overflowRevision = this.nextRevision;
        }
    }

    /** Does nothing if it doesn't count. */
    void uncount(SpawnMember member) {
        if (member.isCounted) {
            member.isCounted = false;
            this.totals[member.category.ordinal()]--;
            this.removeFromColumn(member);
        }
    }

    void move(SpawnMember member, int chunkX, int chunkZ) {
        if (member.chunkX == chunkX && member.chunkZ == chunkZ) {
            return;
        }

        if (member.isCounted) {
            this.removeFromColumn(member);
        }
        member.chunkX = chunkX;
        member.chunkZ = chunkZ;
        if (member.isCounted) {
            this.addToColumn(member);
        }
    }

    void setCharge(SpawnMember member, @Nullable MobCharge charge) {
        if (Objects.equals(member.charge, charge)) {
            return;
        }

        if (member.isCounted) {
            this.removeFromColumn(member);
        }
        member.charge = charge;
        if (member.isCounted) {
            this.addToColumn(member);
        }
    }

    private void addToColumn(SpawnMember member) {
        long position = ChunkPos.pack(member.chunkX, member.chunkZ);
        Column column = this.columns.get(position);
        if (column == null) {
            column = new Column();
            this.columns.put(position, column);
        }

        column.size++;
        if (member.countsForPlayers) {
            column.mobs[member.category.ordinal()]++;
        }
        if (member.charge != null) {
            column.charges.add(member.charge);
            column.capturedCharges = null;
        }
        this.noteChange(position, column);
    }

    private void removeFromColumn(SpawnMember member) {
        long position = ChunkPos.pack(member.chunkX, member.chunkZ);
        Column column = this.columns.get(position);
        column.size--;
        if (member.countsForPlayers) {
            column.mobs[member.category.ordinal()]--;
        }
        if (member.charge != null) {
            column.charges.remove(member.charge);
            column.capturedCharges = null;
        }
        this.noteChange(position, column);
    }

    private void noteChange(long position, Column column) {
        if (!column.isChanged) {
            column.isChanged = true;
            this.changed.add(position);
        }
    }

    boolean hasChanges() {
        return !this.changed.isEmpty();
    }

    /** Copies what has changed since the last time. Each request has to be counted, in this order. */
    CountRequest capture(PlayerSpots players) {
        long[] positions = this.changed.toLongArray();
        this.changed.clear();
        @Nullable ColumnCount[] counts = new ColumnCount[positions.length];
        for (int i = 0; i < positions.length; i++) {
            Column column = this.columns.get(positions[i]);
            column.isChanged = false;
            if (column.size == 0) {
                this.columns.remove(positions[i]);
                continue;
            }
            if (column.capturedCharges == null) {
                column.capturedCharges = column.charges.toArray(NO_CHARGES);
            }
            counts[i] = new ColumnCount(column.mobs.clone(), column.capturedCharges);
        }
        return new CountRequest(this.nextRevision++, positions, counts, players);
    }

    /** Forgets the arrivals that the census with this revision has. */
    void forgetArrivals(long revision) {
        while (!this.arrivals.isEmpty() && this.arrivals.peek().revision() <= revision) {
            this.arrivals.remove();
        }
    }

    /** Whether the census with this revision lacks more mobs than {@link #addArrivals} knows of. */
    boolean isMissingArrivals(long revision) {
        return this.overflowRevision > revision;
    }

    /** Adds the mobs that came after the census, where they are now. Those that have gone again don't count. */
    void addArrivals(MobHeadroom headroom, SpawnPotential potential) {
        for (Arrival arrival : this.arrivals) {
            SpawnMember member = arrival.member();
            if (!member.isCounted) {
                continue;
            }
            if (member.countsForPlayers) {
                headroom.add(member.category, member.chunkX, member.chunkZ);
            }
            if (member.charge != null) {
                potential.add(member.charge);
            }
        }
    }

    int total(MobCategory category) {
        return this.totals[category.ordinal()];
    }

    /** As vanilla's, a map of the caller's own without the categories that have no mobs. */
    Object2IntOpenHashMap<MobCategory> totals() {
        Object2IntOpenHashMap<MobCategory> counts = new Object2IntOpenHashMap<>();
        for (MobCategory category : CATEGORIES) {
            if (this.total(category) != 0) {
                counts.put(category, this.total(category));
            }
        }
        return counts;
    }
}
