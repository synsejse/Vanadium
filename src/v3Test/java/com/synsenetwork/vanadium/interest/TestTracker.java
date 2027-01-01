package com.synsenetwork.vanadium.interest;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** A tracked entity without a level, with the test of a pair that vanilla's tracker has. */
final class TestTracker implements TrackedEntityAccess {
    final InterestMember member;
    private final Set<ServerPlayerConnection> seenBy = Collections.newSetFromMap(new IdentityHashMap<>());
    double x;
    double z;

    /** Only selective entities may be. */
    boolean isHidden;

    /** How often it was told of another section. */
    int sectionChanges;

    private TestTracker(int range, double x, double z, boolean isSelective) {
        this.x = x;
        this.z = z;
        this.member = isSelective ? InterestMember.selective(this, range) : InterestMember.shownToAll(this, range);
    }

    static TestTracker shownToAll(int range, double x, double z) {
        return new TestTracker(range, x, z, false);
    }

    static TestTracker selective(int range, double x, double z) {
        return new TestTracker(range, x, z, true);
    }

    int chunkX() {
        return SectionPos.blockToSectionCoord(Mth.floor(this.x));
    }

    int chunkZ() {
        return SectionPos.blockToSectionCoord(Mth.floor(this.z));
    }

    void addTo(InterestIndex index) {
        index.add(this.member, this.chunkX(), this.chunkZ());
    }

    void moveTo(double x, double z) {
        this.x = x;
        this.z = z;
        this.member.moveTo(this.chunkX(), this.chunkZ());
    }

    boolean shouldBeSeenBy(TestViewer viewer) {
        double dx = viewer.x - this.x;
        double dz = viewer.z - this.z;
        double range = Math.min(viewer.scaled(this.member.range()), viewer.viewBlocks);
        return dx * dx + dz * dz <= range * range && !(this.isHidden && viewer.isStranger)
                && viewer.hasChunk(this.chunkX(), this.chunkZ());
    }

    boolean isSeenBy(TestViewer viewer) {
        return this.seenBy.contains(viewer);
    }

    /** What vanilla's {@code updatePlayer} does. */
    void update(TestViewer viewer) {
        if (this.shouldBeSeenBy(viewer)) {
            if (this.seenBy.add(viewer)) {
                this.member.noteSeen(viewer);
            }
        } else if (this.seenBy.remove(viewer)) {
            this.member.noteUnseen(viewer);
        }
    }

    @Override
    public Set<ServerPlayerConnection> vanadium$seenBy() {
        return this.seenBy;
    }

    @Override
    public Entity vanadium$entity() {
        throw new UnsupportedOperationException();
    }

    @Override
    public int vanadium$range() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void vanadium$updatePlayer(ServerPlayer player) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void vanadium$removePlayer(ServerPlayer player) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void vanadium$noteSectionChange() {
        this.sectionChanges++;
    }
}
