package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.commands.LocateCommand;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

/** Answers in Minecraft's words. Server thread. */
final class LiveLocateHost implements LocateHost {
    enum Kind {
        STRUCTURE("commands.locate.structure", false),
        BIOME("commands.locate.biome", true),
        POI("commands.locate.poi", false);

        private final String key;

        /** Whether the distance and the coordinates have a height. */
        private final boolean includesY;

        Kind(String key, boolean includesY) {
            this.key = key;
            this.includesY = includesY;
        }
    }

    /** Minecraft has one method for each kind of argument. */
    @FunctionalInterface
    private interface Success {
        void show(Pair<BlockPos, ? extends Holder<?>> found, Duration taken);
    }

    private final Kind kind;
    private final CommandSourceStack source;

    private final String target;
    private final Success success;
    private final long startNanos = System.nanoTime();

    /** Each reload makes another one. */
    private final ResourceManager resources;

    /** Outlives the player's entity, which a respawn replaces. Null if no player has sent the command. */
    private final @Nullable ServerGamePacketListenerImpl connection;

    LiveLocateHost(Kind kind, CommandSourceStack source, ResourceOrTagArgument.Result<?> target, BlockPos origin) {
        this(kind, source, target.asPrintable(), (found, taken) -> LocateCommand.showLocateResult(source, target,
                origin, found, kind.key + ".success", kind.includesY, taken));
    }

    LiveLocateHost(Kind kind, CommandSourceStack source, ResourceOrTagKeyArgument.Result<?> target,
                   BlockPos origin) {
        this(kind, source, target.asPrintable(), (found, taken) -> LocateCommand.showLocateResult(source, target,
                origin, found, kind.key + ".success", kind.includesY, taken));
    }

    /** @param target as it was entered */
    private LiveLocateHost(Kind kind, CommandSourceStack source, String target, Success success) {
        this.kind = kind;
        this.source = source;
        this.target = target;
        this.success = success;
        this.resources = source.getServer().getResourceManager();
        ServerPlayer player = source.getPlayer();
        this.connection = player == null ? null : player.connection;
    }

    @Override
    public boolean hasLeft() {
        return this.connection != null && !this.connection.isAcceptingMessages();
    }

    @Override
    public @Nullable String staleReason() {
        ServerLevel level = this.source.getLevel();
        if (this.source.getServer().getLevel(level.dimension()) != level) {
            return "its dimension was unloaded";
        }
        boolean isReloaded = this.source.getServer().getResourceManager() != this.resources;
        return isReloaded ? "the server has reloaded its data" : null;
    }

    @Override
    public void reportFound(Pair<BlockPos, ? extends Holder<?>> found) {
        this.success.show(found, Duration.ofNanos(System.nanoTime() - this.startNanos));
    }

    @Override
    public void reportMissing() {
        this.source.sendFailure(Component.translatableEscape(this.kind.key + ".not_found", this.target));
    }

    @Override
    public void reportFailed() {
        this.source.sendFailure(Component.translatable("command.failed"));
    }

    @Override
    public void reportCancelled(String reason) {
        this.source.sendFailure(Component.literal("/locate ended early: " + reason));
    }
}
