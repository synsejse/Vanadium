package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.synsenetwork.vanadium.structure.StrongholdStartAccess;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Vanilla chooses the pieces of a stronghold by static fields, which every attempt on any thread resets. Here it asks
 * the start piece for them. The choice itself stays vanilla's, and with it the layout that follows from a seed.
 *
 * <p>The static list is filled once, while the class is initialized, and is then what each start copies.
 */
@Mixin(StrongholdPieces.class)
public abstract class StrongholdPiecesMixin {
    @Shadow
    private static List<?> currentPieces;

    @Shadow
    public static void resetPieces() {
        throw new AssertionError("the mixin is not applied");
    }

    @Inject(method = "<clinit>", at = @At("RETURN"))
    private static void vanadium$listWeights(CallbackInfo ci) {
        resetPieces();
    }

    /** A new start has fresh choices already. */
    @Inject(method = "resetPieces", at = @At("HEAD"), cancellable = true)
    private static void vanadium$keepWeights(CallbackInfo ci) {
        if (currentPieces != null) {
            ci.cancel();
        }
    }

    @Redirect(method = "generatePieceFromSmallDoor", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces;updatePieceWeight()Z"))
    private static boolean vanadium$weigh(StrongholdPieces.StartPiece start) {
        return ((StrongholdStartAccess) start).vanadium$choices().weigh();
    }

    @Redirect(method = "generatePieceFromSmallDoor", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces;totalWeight:I",
            opcode = Opcodes.GETSTATIC))
    private static int vanadium$readTotalWeight(StrongholdPieces.StartPiece start) {
        return ((StrongholdStartAccess) start).vanadium$choices().totalWeight();
    }

    @Redirect(method = "generatePieceFromSmallDoor", require = 2, at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces;"
                    + "currentPieces:Ljava/util/List;",
            opcode = Opcodes.GETSTATIC))
    private static List<?> vanadium$readAvailable(StrongholdPieces.StartPiece start) {
        return ((StrongholdStartAccess) start).vanadium$choices().available();
    }

    @Redirect(method = "generatePieceFromSmallDoor", require = 2, at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces;"
                    + "imposedPiece:Ljava/lang/Class;",
            opcode = Opcodes.GETSTATIC))
    private static @Nullable Class<?> vanadium$readImposed(StrongholdPieces.StartPiece start) {
        return ((StrongholdStartAccess) start).vanadium$choices().imposed();
    }

    @Redirect(method = "generatePieceFromSmallDoor", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/structure/structures/StrongholdPieces;"
                    + "imposedPiece:Ljava/lang/Class;",
            opcode = Opcodes.PUTSTATIC))
    private static void vanadium$clearImposed(@Nullable Class<?> none, StrongholdPieces.StartPiece start) {
        ((StrongholdStartAccess) start).vanadium$choices().impose(none);
    }
}
