package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.synsenetwork.vanadium.structure.StrongholdChoices;
import com.synsenetwork.vanadium.structure.StrongholdStartAccess;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Objects;

/** Vanilla makes a start piece for each attempt, so this is where what belongs to one attempt goes. */
@Mixin(StrongholdPieces.StartPiece.class)
public abstract class StrongholdStartPieceMixin implements StrongholdStartAccess {
    /** Null for a start that was loaded. */
    @Unique
    private @Nullable StrongholdChoices vanadium$choices;

    @Inject(method = "<init>(Lnet/minecraft/util/RandomSource;II)V", at = @At("RETURN"))
    private void vanadium$createChoices(RandomSource random, int west, int north, CallbackInfo ci) {
        this.vanadium$choices = new StrongholdChoices(StrongholdPiecesAccessor.vanadium$weights());
    }

    @Override
    public StrongholdChoices vanadium$choices() {
        return Objects.requireNonNull(this.vanadium$choices, "a loaded stronghold gets no more pieces");
    }
}
