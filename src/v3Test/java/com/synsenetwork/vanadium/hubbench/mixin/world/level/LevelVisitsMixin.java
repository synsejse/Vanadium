package com.synsenetwork.vanadium.hubbench.mixin.world.level;

import com.synsenetwork.vanadium.hubbench.EntityVisits;
import com.synsenetwork.vanadium.hubbench.EntityVisitsAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.function.Consumer;

/**
 * Holds the level's {@link EntityVisits} and tells them of each visit, around the tick that the level guards and
 * nothing else. What others do at the method's return, like the player actions of v3's {@code ReceiptPointsMixin}, is
 * never part of a visit, in whichever order the mixins apply. What a tick throws reaches the level's own handler.
 *
 * <p>A redirect calls the tick directly. The {@code Operation} of a {@code @WrapOperation} would take its arguments in
 * an array for each visit.
 */
@Mixin(Level.class)
public abstract class LevelVisitsMixin implements EntityVisitsAccess {
    @Unique
    private @Nullable EntityVisits vanadium$entityVisits;

    @Override
    public @Nullable EntityVisits vanadium$entityVisits() {
        return this.vanadium$entityVisits;
    }

    @Override
    public void vanadium$setEntityVisits(@Nullable EntityVisits visits) {
        this.vanadium$entityVisits = visits;
    }

    @Redirect(method = "guardEntityTick", at = @At(value = "INVOKE",
            target = "Ljava/util/function/Consumer;accept(Ljava/lang/Object;)V"))
    private void vanadium$visit(Consumer<Object> tick, Object entity) {
        EntityVisits visits = this.vanadium$entityVisits;
        if (visits == null) {
            tick.accept(entity);
            return;
        }

        visits.begin(BuiltInRegistries.ENTITY_TYPE.getId(((Entity) entity).getType()));
        tick.accept(entity);
        visits.end();
    }
}
