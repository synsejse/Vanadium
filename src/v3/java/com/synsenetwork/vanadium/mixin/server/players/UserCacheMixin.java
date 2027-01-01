package com.synsenetwork.vanadium.mixin.server.players;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.playerfile.CachedProfile;
import com.synsenetwork.vanadium.playerfile.CachedProfileAccess;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.UserCacheAccess;
import net.minecraft.server.players.CachedUserNameToIdResolver;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Vanilla sorts and writes the whole user cache on the server thread whenever a player joins. {@link PlayerFiles} does
 * that in the background.
 */
@Mixin(CachedUserNameToIdResolver.class)
public abstract class UserCacheMixin implements UserCacheAccess {
    @Shadow
    @Final
    private Map<UUID, ?> profilesByUUID;

    @Shadow
    @Final
    private File file;

    /** Null until the server has been created. */
    @Unique
    private volatile @Nullable PlayerFiles vanadium$files;

    @Override
    public void vanadium$saveTo(PlayerFiles files) {
        this.vanadium$files = files;
    }

    @WrapMethod(method = "save")
    private void vanadium$saveInBackground(Operation<Void> original) {
        PlayerFiles files = this.vanadium$files;
        if (files == null) {
            original.call();
            return;
        }
        files.saveUserCache(this.file.toPath(), this::vanadium$copyProfiles);
    }

    /** On the thread that writes. Whoever changes the map meanwhile saves afterwards, and so has it copied again. */
    @Unique
    private List<CachedProfile> vanadium$copyProfiles() {
        List<CachedProfile> profiles = new ArrayList<>();
        for (Object profile : this.profilesByUUID.values()) {
            profiles.add(((CachedProfileAccess) profile).vanadium$copy());
        }
        return profiles;
    }

    /**
     * Vanilla removes whatever is there once it has seen an expired profile. By then another thread may have put a new
     * one in its place for a player who joins, or the player may have one under another name.
     */
    @WrapOperation(method = "get(Ljava/lang/String;)Ljava/util/Optional;", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;"))
    private @Nullable Object vanadium$removeExpired(Map<Object, Object> profiles, Object key,
            Operation<Object> original) {
        long now = System.currentTimeMillis();
        return profiles.computeIfPresent(key, (_, profile) ->
                ((CachedProfileAccess) profile).vanadium$copy().expiresAtMillis() <= now ? null : profile);
    }
}
