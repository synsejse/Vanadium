package com.synsenetwork.vanadium.io;

import java.util.concurrent.CompletableFuture;

/**
 * What {@code PrepareSpawnTask} waits for while the files of a player who joins are read ahead.
 *
 * @param files {@link AsyncPlayerIo#preload}
 * @param start how the task goes on once they are there
 */
public record PlayerPreload(CompletableFuture<Void> files, Runnable start) {
}
