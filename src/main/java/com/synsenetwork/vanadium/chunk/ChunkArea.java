package com.synsenetwork.vanadium.chunk;

import net.minecraft.world.level.chunk.status.ChunkStatus;

/** The chunks within {@code radius} chunks of a place, which must have reached {@code status}. */
public record ChunkArea(int radius, ChunkStatus status) {
}
