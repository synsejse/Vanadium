package com.synsenetwork.vanadium.mixin.world.level;

import com.synsenetwork.vanadium.spawning.SpawnStateAccess;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Several chunks spawn mobs at a time, all with the same state. */
@Mixin(NaturalSpawner.SpawnState.class)
public abstract class NaturalSpawnerSpawnStateMixin implements SpawnStateAccess {
    @Shadow
    @Final
    private PotentialCalculator spawnPotential;

    @Unique
    private NaturalSpawner.SpawnPredicate vanadium$canSpawnPredicate;

    @Unique
    private NaturalSpawner.AfterSpawnCallback vanadium$afterSpawnCallback;

    @Shadow
    private boolean canSpawnForCategoryLocal(MobCategory category, ChunkPos pos) {
        throw new AssertionError();
    }

    @Shadow
    private void afterSpawn(Mob mob, ChunkAccess chunk) {
        throw new AssertionError();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$makeCallbacks(CallbackInfo ci) {
        this.vanadium$canSpawnPredicate = this::canSpawn;
        this.vanadium$afterSpawnCallback = this::afterSpawn;
    }

    @Override
    public boolean vanadium$canSpawnForCategoryLocal(MobCategory category, ChunkPos pos) {
        return this.canSpawnForCategoryLocal(category, pos);
    }

    @Override
    public NaturalSpawner.SpawnPredicate vanadium$canSpawnPredicate() {
        return this.vanadium$canSpawnPredicate;
    }

    @Override
    public NaturalSpawner.AfterSpawnCallback vanadium$afterSpawnCallback() {
        return this.vanadium$afterSpawnCallback;
    }

    /**
     * @author Vanadium
     * @reason Vanilla notes in the state what it checks and its charge, for {@code afterSpawn}: another worker's check
     *         would replace that. Without a note {@code afterSpawn} looks the charge up again.
     */
    @Overwrite
    private boolean canSpawn(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk) {
        MobSpawnSettings.MobSpawnCost cost = level.environmentAttributes()
                .getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos)
                .getMobSpawnCost(type);
        return cost == null
                || this.spawnPotential.getPotentialEnergyChange(pos, cost.charge()) <= cost.energyBudget();
    }

    /** Nobody reads these counts during the wave: the caps for all chunks together are checked before it. */
    @Redirect(method = "afterSpawn", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;addTo(Ljava/lang/Object;I)I",
            remap = false))
    private int vanadium$countSpawned(Object2IntOpenHashMap<MobCategory> counts, Object category, int spawned) {
        synchronized (counts) {
            return counts.addTo((MobCategory) category, spawned);
        }
    }
}
