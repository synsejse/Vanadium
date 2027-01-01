package com.synsenetwork.vanadium.tracking;

/** What {@link EntityMotion} asks of vanilla's {@code ServerEntity}. Server thread. */
public interface ServerEntityAccess {
    /** Sends all viewers the entity's absolute position, which the next relative move then counts from. */
    void vanadium$resync();
}
