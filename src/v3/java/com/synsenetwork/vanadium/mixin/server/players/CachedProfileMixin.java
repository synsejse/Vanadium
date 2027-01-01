package com.synsenetwork.vanadium.mixin.server.players;

import com.synsenetwork.vanadium.playerfile.CachedProfile;
import com.synsenetwork.vanadium.playerfile.CachedProfileAccess;
import net.minecraft.server.players.NameAndId;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Date;

/** Lets {@link UserCacheMixin} copy the entries of the user cache. */
@Mixin(targets = "net.minecraft.server.players.CachedUserNameToIdResolver$GameProfileInfo")
public abstract class CachedProfileMixin implements CachedProfileAccess {
    @Shadow
    @Final
    private NameAndId nameAndId;

    @Shadow
    @Final
    private Date expirationDate;

    @Shadow
    private volatile long lastAccess;

    @Override
    public CachedProfile vanadium$copy() {
        return new CachedProfile(this.nameAndId, this.expirationDate.getTime(), this.lastAccess);
    }
}
