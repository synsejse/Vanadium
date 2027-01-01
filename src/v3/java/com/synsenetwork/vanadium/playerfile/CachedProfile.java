package com.synsenetwork.vanadium.playerfile;

import net.minecraft.server.players.NameAndId;

/**
 * A copy of one entry of Minecraft's user cache. Each lookup changes the entry itself, which must not happen while
 * entries are sorted.
 *
 * @param expiresAtMillis since 1970
 * @param lastAccess      the number of the lookup that used the entry last. A higher one is more recent
 */
public record CachedProfile(NameAndId player, long expiresAtMillis, long lastAccess) {
}
