package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Slot;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * How the published bodies around one push it. Each body works out its own part from where the others were published
 * last and changes nothing of theirs, so a crowd has no slot that everybody writes. No plan depends on what this reads:
 * a neighbour that moves on makes nobody begin again.
 *
 * <p>Keeps buffers between calls: one per worker, used by one thread at a time.
 */
final class MobContacts {
    /**
     * Bodies that one call looks at, whether or not they touch the one that asks, which counts too. In a larger crowd
     * each turn begins at another one, so that all get their chance. Chosen, not measured.
     */
    static final int MAX_OBSERVED = 32;

    /**
     * In blocks per turn. Vanilla's {@code Entity.push} has 0.05 and comes twice per tick: once when the body pushes
     * the neighbour, and once when the neighbour pushes the body.
     */
    private static final double STRENGTH = 2.0 * 0.05F;
    /** Vanilla doesn't separate bodies that are closer along both axes, in blocks. */
    private static final double MIN_DISTANCE = 0.01F;

    /** How often the cells are read again because a body has entered or left one meanwhile. */
    private static final int MAX_PASSES = 4;

    /**
     * For the largest body: two cells along each axis. Rounding can add a third one along x and z, where its reach is
     * exactly a cell's width.
     */
    private static final int MAX_CELLS = 3 * 2 * 3;
    /** Three cells in a row are in two areas at most. */
    private static final int MAX_AREAS = 2 * 2;

    private final MobCells cells;

    /** The cells that the current call looks at, {@link #cellCount} of them. */
    private final long[] asked = new long[MAX_CELLS];
    private int cellCount;

    /** The areas with these cells, {@link #areaCount} of them, and the crossings in each before the first look. */
    private final int[] areas = new int[MAX_AREAS];
    private final long[] crossings = new long[MAX_AREAS];
    private int areaCount;

    /** What is in them, one shard after the other; then only what isn't null, {@link #occupied} of them. */
    private final @Nullable CellMembers[] members = new CellMembers[MAX_CELLS * MobCells.SHARDS];
    private int occupied;

    MobContacts(MobCells cells) {
        this.cells = cells;
    }

    /**
     * What the neighbours add to the body's velocity in one turn. The same state gives the same answer.
     *
     * @param self the body's slot, which doesn't count as a neighbour
     * @param body as it was published last
     * @param slot the turn's
     */
    Vec3 pull(Slot<MobBody> self, MobBody body, long slot) {
        this.askAround(body);
        this.settle();
        int total = this.keepOccupied();
        Vec3 push = total == 0 ? Vec3.ZERO : this.sum(self, body, slot, total);

        // Otherwise it keeps bodies alive that are gone.
        Arrays.fill(this.members, null);
        return push;
    }

    /** Collects every cell that can have a body that touches this one. */
    private void askAround(MobBody body) {
        Vec3 position = body.pose().position();
        double reach = (body.traits().width() + MobCells.MAX_WIDTH) / 2.0;
        int minX = MobCells.cellXZ(position.x - reach);
        int minZ = MobCells.cellXZ(position.z - reach);
        int maxX = MobCells.cellXZ(position.x + reach);
        int maxY = MobCells.cellY(position.y + body.traits().height());
        int maxZ = MobCells.cellXZ(position.z + reach);
        this.cellCount = 0;
        for (int y = MobCells.cellY(position.y - MobCells.MAX_HEIGHT); y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    this.asked[this.cellCount++] = MobCells.cellAt(x, y, z);
                }
            }
        }

        this.areaCount = 0;
        for (int z = minZ >> MobCells.AREA_BITS; z <= maxZ >> MobCells.AREA_BITS; z++) {
            for (int x = minX >> MobCells.AREA_BITS; x <= maxX >> MobCells.AREA_BITS; x++) {
                this.areas[this.areaCount++] = MobCells.areaAt(x, z);
            }
        }
    }

    /**
     * Reads the cells once if nobody enters or leaves one nearby meanwhile. Otherwise reads them again until none has
     * changed, so that a body that walks from one to another is neither missed nor counted twice. Gives up where bodies
     * come and go all the time, and then that can happen for a turn.
     */
    private void settle() {
        boolean settled = this.noteCrossings();
        this.read();
        if (settled && !this.hasNewCrossings()) {
            return;
        }

        for (int pass = 0; pass < MAX_PASSES; pass++) {
            if (!this.read()) {
                return;
            }
        }
    }

    /** False if one is under way. */
    private boolean noteCrossings() {
        for (int i = 0; i < this.areaCount; i++) {
            long crossings = this.cells.settledCrossings(this.areas[i]);
            if (crossings == MobCells.UNDER_WAY) {
                return false;
            }
            this.crossings[i] = crossings;
        }
        return true;
    }

    private boolean hasNewCrossings() {
        for (int i = 0; i < this.areaCount; i++) {
            if (this.cells.begunCrossings(this.areas[i]) != this.crossings[i]) {
                return true;
            }
        }
        return false;
    }

    /** Whether anything differs from the last time. By key: a cell that was emptied has another slot afterwards. */
    private boolean read() {
        boolean changed = false;
        int index = 0;
        for (int i = 0; i < this.cellCount; i++) {
            for (int shard = 0; shard < MobCells.SHARDS; shard++) {
                CellMembers latest = this.cells.members(this.asked[i], shard);
                changed |= latest != this.members[index];
                this.members[index] = latest;
                index++;
            }
        }
        return changed;
    }

    /** Leaves only shards with bodies in them, and returns how many bodies that are. */
    private int keepOccupied() {
        this.occupied = 0;
        int total = 0;
        for (int i = 0; i < this.cellCount * MobCells.SHARDS; i++) {
            CellMembers found = this.members[i];
            if (found != null) {
                this.members[this.occupied++] = found;
                total += found.size();
            }
        }
        return total;
    }

    /** Goes around all members once, or until it has looked at enough. */
    private Vec3 sum(Slot<MobBody> self, MobBody body, long slot, int total) {
        // At random and not in steps: a body that misses turns regularly would come to the same neighbours again.
        long random = HashCommon.murmurHash3((self.key().high() ^ self.key().low()) + slot);
        int index = (int) Long.remainderUnsigned(random, total);
        int shard = 0;
        while (index >= this.members[shard].size()) {
            index -= this.members[shard].size();
            shard++;
        }

        Vec3 position = body.pose().position();
        double pushX = 0.0;
        double pushZ = 0.0;
        int observed = Math.min(total, MAX_OBSERVED);
        for (int i = 0; i < observed; i++, index++) {
            if (index == this.members[shard].size()) {
                index = 0;
                shard = shard + 1 == this.occupied ? 0 : shard + 1;
            }
            Slot<MobBody> neighbour = this.members[shard].body(index);
            if (neighbour == self) {
                continue;
            }

            MobBody other = neighbour.observe().value();
            if (other == null || !touches(body, other)) {
                continue;
            }

            // Entity.push, which weakens with the distance only from one block on.
            double distanceX = position.x - other.pose().position().x;
            double distanceZ = position.z - other.pose().position().z;
            double distance = Mth.absMax(distanceX, distanceZ);
            if (distance >= MIN_DISTANCE) {
                double root = Math.sqrt(distance);
                double scale = Math.min(1.0, 1.0 / root) / root * STRENGTH;
                pushX += distanceX * scale;
                pushZ += distanceZ * scale;
            }
        }
        return pushX == 0.0 && pushZ == 0.0 ? Vec3.ZERO : new Vec3(pushX, 0.0, pushZ);
    }

    /** Whether the boxes of {@link MobTraits#box} overlap, without making them. */
    private static boolean touches(MobBody body, MobBody other) {
        Vec3 position = body.pose().position();
        Vec3 otherPosition = other.pose().position();
        double reach = (body.traits().width() + other.traits().width()) / 2.0;
        return Math.abs(position.x - otherPosition.x) < reach && Math.abs(position.z - otherPosition.z) < reach
                && position.y < otherPosition.y + other.traits().height()
                && otherPosition.y < position.y + body.traits().height();
    }
}
