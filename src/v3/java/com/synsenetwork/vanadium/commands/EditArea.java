package com.synsenetwork.vanadium.commands;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

/** The boxes that a command still has to change and to copy. Decides which commands have to keep their order. */
public final class EditArea {
    private record Box(ResourceKey<Level> dimension, BoundingBox region) {
        boolean intersects(Box other) {
            return this.dimension.equals(other.dimension) && this.region.intersects(other.region);
        }
    }

    private final Box written;

    /** With the blocks beside {@link #written}, whose shape depends on it. */
    private final Box affected;

    /** Null if it copies nothing. */
    private final @Nullable Box read;

    private EditArea(Box written, @Nullable Box read) {
        this.written = written;
        this.affected = new Box(written.dimension, written.region.inflatedBy(1));
        this.read = read;
    }

    public static EditArea writing(ResourceKey<Level> dimension, BoundingBox region) {
        return new EditArea(new Box(dimension, region), null);
    }

    public static EditArea copying(ResourceKey<Level> from, BoundingBox source,
                                   ResourceKey<Level> to, BoundingBox destination) {
        return new EditArea(new Box(to, destination), new Box(from, source));
    }

    /** Whether the order of the two matters. It doesn't if both only copy the blocks that they share. */
    public boolean conflictsWith(EditArea other) {
        return this.affected.intersects(other.written)
                || other.read != null && this.affected.intersects(other.read)
                || this.read != null && other.affected.intersects(this.read);
    }
}
