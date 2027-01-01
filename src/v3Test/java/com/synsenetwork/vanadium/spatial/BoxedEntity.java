package com.synsenetwork.vanadium.spatial;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.stream.Stream;

/** An entity that has nothing but an ID and a box, which it writes as {@code EntityCrowdMixin} does. */
class BoxedEntity implements EntityAccess, CrowdMemberAccess {
    private final int id;
    private AABB box;
    private CrowdGrid.@Nullable Member<?> crowdMember;

    BoxedEntity(int id, AABB box) {
        this.id = id;
        this.box = box;
    }

    void setBoundingBox(AABB box) {
        this.box = box;
        if (this.crowdMember != null) {
            this.crowdMember.moveTo(box);
        }
    }

    @Override
    public CrowdGrid.@Nullable Member<?> vanadium$crowdMember() {
        return this.crowdMember;
    }

    @Override
    public void vanadium$setCrowdMember(CrowdGrid.@Nullable Member<?> member) {
        this.crowdMember = member;
    }

    @Override
    public int getId() {
        return this.id;
    }

    @Override
    public UUID getUUID() {
        return new UUID(0, this.id);
    }

    @Override
    public BlockPos blockPosition() {
        return BlockPos.containing(this.box.getCenter());
    }

    @Override
    public AABB getBoundingBox() {
        return this.box;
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

    @Override
    public String toString() {
        return this.getClass().getSimpleName() + " " + this.id;
    }
}
