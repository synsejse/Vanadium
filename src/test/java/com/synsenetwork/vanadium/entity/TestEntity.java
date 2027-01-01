package com.synsenetwork.vanadium.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.stream.Stream;

/** An entity that has nothing but its box, which it writes as {@code EntityMixin.vanadium$moveInCells} does. */
class TestEntity implements EntityAccess, CrowdMemberAccess {
    /** Written by the entity's owner and read by every query, without a lock. */
    AABB box;
    private volatile CrowdGrid.@Nullable Member<?> crowd;

    TestEntity(AABB box) {
        this.box = box;
    }

    void move(AABB next) {
        CrowdGrid.Member<?> member = this.crowd;
        if (member == null || !member.beginMove(next)) {
            this.box = next;
            return;
        }

        try {
            this.box = next;
        } finally {
            member.endMove();
        }
    }

    @Override
    public CrowdGrid.@Nullable Member<?> vanadium$crowdMember() {
        return this.crowd;
    }

    @Override
    public void vanadium$setCrowdMember(CrowdGrid.@Nullable Member<?> member) {
        this.crowd = member;
    }

    @Override
    public AABB getBoundingBox() {
        return this.box;
    }

    @Override
    public int getId() {
        return 0;
    }

    @Override
    public UUID getUUID() {
        return new UUID(0, 0);
    }

    @Override
    public BlockPos blockPosition() {
        return BlockPos.containing(this.box.getCenter());
    }

    @Override
    public void setLevelCallback(EntityInLevelCallback callback) {
    }

    @Override
    public Stream<? extends EntityAccess> getSelfAndPassengers() {
        return Stream.of(this);
    }

    @Override
    public Stream<? extends EntityAccess> getPassengersAndSelf() {
        return Stream.of(this);
    }

    @Override
    public void setRemoved(Entity.RemovalReason reason) {
    }

    @Override
    public boolean isRemoved() {
        return false;
    }

    @Override
    public boolean shouldBeSaved() {
        return false;
    }

    @Override
    public boolean isAlwaysTicking() {
        return false;
    }
}
