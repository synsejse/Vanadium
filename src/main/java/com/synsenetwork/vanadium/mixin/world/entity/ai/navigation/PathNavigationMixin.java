package com.synsenetwork.vanadium.mixin.world.entity.ai.navigation;

import com.synsenetwork.vanadium.navigation.BlockChanges;
import com.synsenetwork.vanadium.navigation.BlockChangesAccess;
import com.synsenetwork.vanadium.navigation.PathNavigationAccess;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** A mob looks by itself for block changes near its path ({@link BlockChanges}). */
@Mixin(PathNavigation.class)
public abstract class PathNavigationMixin implements PathNavigationAccess {
    @Shadow
    @Final
    protected Mob mob;

    @Shadow
    @Final
    protected Level level;

    @Shadow
    protected @Nullable Path path;

    @Shadow
    protected boolean hasDelayedRecomputation;

    /** The {@link BlockChanges#latest() publication} this navigation looked at last, -1 before the first look. */
    @Unique
    private int vanadium$seen = -1;

    @Shadow
    public abstract void recomputePath();

    /**
     * Vanilla's {@code shouldRecomputePath}, asked by the mob for all changes at once instead of by each change. A mob
     * that did not tick for a while looks at all it missed.
     */
    @Override
    public void vanadium$lookForBlockChanges() {
        if (!(this.level instanceof BlockChangesAccess access)) {
            return;
        }

        BlockChanges changes = access.vanadium$blockChanges();
        int latest = changes.latest();
        int seen = this.vanadium$seen;
        this.vanadium$seen = latest;
        // A new mob's path is as new as the mob.
        if (seen == latest || seen == -1) {
            return;
        }

        Path path = this.path;
        if (this.hasDelayedRecomputation || path == null || path.isDone() || path.getNodeCount() == 0) {
            return;
        }

        Node end = path.getEndNode();
        if (changes.nearSince(seen, (end.x + this.mob.getX()) / 2.0, (end.y + this.mob.getY()) / 2.0,
                (end.z + this.mob.getZ()) / 2.0, path.getNodeCount() - path.getNextNodeIndex())) {
            this.recomputePath();
        }
    }
}
