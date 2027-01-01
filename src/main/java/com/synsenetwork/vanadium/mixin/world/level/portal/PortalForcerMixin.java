package com.synsenetwork.vanadium.mixin.world.level.portal;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ArrivalSearches;
import com.synsenetwork.vanadium.chunk.ChunkArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.portal.PortalForcer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * A search for a Nether portal's counterpart names what it needs before it starts ({@link ArrivalSearches}): it would
 * otherwise find out chunk by chunk. Priority above Lithium's default: {@code ai.poi.fast_portals} replaces the search.
 */
@Mixin(value = PortalForcer.class, priority = 1100)
public abstract class PortalForcerMixin {
    /**
     * Most portals are near the exit position; and a new one is built up to 16 blocks away from it, with a frame
     * around.
     */
    @Unique
    private static final ChunkArea VANADIUM$SURROUNDINGS = new ChunkArea(2, ChunkStatus.FULL);

    /** The search asks for the points of interest of every chunk within 16 blocks, which come with the chunk. */
    @Unique
    private static final ChunkArea VANADIUM$NETHER_REACH = new ChunkArea(1, ChunkStatus.EMPTY);

    /** Outside the Nether within 128 blocks. */
    @Unique
    private static final ChunkArea VANADIUM$REACH = new ChunkArea(8, ChunkStatus.EMPTY);

    @Shadow
    @Final
    private ServerLevel level;

    @Inject(method = "findClosestPortalPosition", at = @At("HEAD"))
    private void vanadium$requireReach(BlockPos exit, boolean toNether, WorldBorder border,
                                       CallbackInfoReturnable<Optional<BlockPos>> cir) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.arrivals().require(this.level, ChunkPos.containing(exit), VANADIUM$SURROUNDINGS,
                    toNether ? VANADIUM$NETHER_REACH : VANADIUM$REACH);
        }
    }

    /** Before it scans the surroundings for the best place, which a mere preparation has no use for. */
    @Inject(method = "createPortal", at = @At("HEAD"))
    private void vanadium$beforeCreation(BlockPos origin, Direction.Axis axis,
                                         CallbackInfoReturnable<Optional<BlockUtil.FoundRectangle>> cir) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.arrivals().beforeChange();
        }
    }
}
