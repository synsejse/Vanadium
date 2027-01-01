package com.synsenetwork.vanadium.savefailures;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Stands for a registered biome in a chunk, and holds whoever encodes a copy of the chunk until the checks say how that
 * ends. The server thread always gets the biome's name at once.
 */
final class HeldBiome extends Holder.Reference<Biome> {
    /** So that checks that fail don't keep a background thread. */
    private static final long LIMIT_SECONDS = 60;

    private final Holder.Reference<Biome> registered;
    private final Thread serverThread;
    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicInteger attempts = new AtomicInteger();
    private volatile boolean isFailing = true;

    /** Server thread. */
    HeldBiome(Registry<Biome> biomes, Holder.Reference<Biome> registered) {
        super(Type.STAND_ALONE, biomes, registered.key(), registered.value());
        this.registered = registered;
        this.serverThread = Thread.currentThread();
    }

    /** How often an encoder has asked so far. One copy can ask several times. */
    int attempts() {
        return this.attempts.get();
    }

    /** Lets go of the encoder that is held. It fails, and so do later ones until {@link #succeed}. */
    void fail() {
        this.released.countDown();
    }

    /** From now on all encoders succeed, also one that is held. */
    void succeed() {
        this.isFailing = false;
        this.released.countDown();
    }

    @Override
    public ResourceKey<Biome> key() {
        if (Thread.currentThread() == this.serverThread) {
            return this.registered.key();
        }

        this.attempts.incrementAndGet();
        try {
            if (!this.released.await(LIMIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the checks never let go of this encoder");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (this.isFailing) {
            throw new IllegalStateException("the checks fail this encoder");
        }
        return this.registered.key();
    }

    @Override
    public boolean is(TagKey<Biome> tag) {
        return this.registered.is(tag);
    }

    @Override
    public Stream<TagKey<Biome>> tags() {
        return this.registered.tags();
    }

    @Override
    public boolean areComponentsBound() {
        return this.registered.areComponentsBound();
    }

    @Override
    public DataComponentMap components() {
        return this.registered.components();
    }
}
