package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.structures;

import com.synsenetwork.vanadium.structure.PieceWeightAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Cloned, because the library and the portal room of a stronghold are subclasses with a rule of their own. */
@Mixin(targets = {
        "net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces$PieceWeight",
        "net.minecraft.world.level.levelgen.structure.structures.NetherFortressPieces$PieceWeight"})
public abstract class PieceWeightMixin implements PieceWeightAccess, Cloneable {
    @Shadow(remap = false)
    @Final
    public int weight;

    @Shadow(remap = false)
    @Final
    public int maxPlaceCount;

    @Shadow(remap = false)
    public int placeCount;

    @Override
    public PieceWeightAccess vanadium$copy() {
        try {
            PieceWeightMixin copy = (PieceWeightMixin) super.clone();
            copy.placeCount = 0;
            return copy;
        } catch (CloneNotSupportedException e) {
            throw new AssertionError("a piece weight is Cloneable", e);
        }
    }

    @Override
    public int vanadium$weight() {
        return this.weight;
    }

    @Override
    public boolean vanadium$isBelowLimit() {
        return this.maxPlaceCount > 0 && this.placeCount < this.maxPlaceCount;
    }
}
