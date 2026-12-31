package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.HashCommon;

/**
 * Bijective 64-bit key mixing for packed chunk and section positions. Raw packed chunk keys hash to {@code x ^ z} under
 * {@code Long.hashCode}, and raw packed section keys keep {@code x} in bits 42..63 above the low bits used by
 * {@code NonBlockingHashMapLong.hash}. Passing keys through Murmur3's bijective finalizer spreads all coordinate bits
 * uniformly while allowing views to recover the original key.
 */
final class PackedPositionKeys {
    /** The finalizer's two factors. */
    private static final long C1 = 0xff51afd7ed558ccdL;
    private static final long C2 = 0xc4ceb9fe1a85ec53L;
    private static final long C1_INVERSE = inverse(C1);
    private static final long C2_INVERSE = inverse(C2);

    private PackedPositionKeys() {
    }

    static long mix(long key) {
        return HashCommon.murmurHash3(key);
    }

    /** Each step inverts itself (xor-shift by at least 32) or multiplies by the modular inverse. */
    static long unmix(long key) {
        long unmixed = key;
        unmixed ^= unmixed >>> 33;
        unmixed *= C2_INVERSE;
        unmixed ^= unmixed >>> 33;
        unmixed *= C1_INVERSE;
        return unmixed ^ (unmixed >>> 33);
    }

    /** Multiplicative inverse modulo 2^64 of an odd constant (Newton iteration). */
    private static long inverse(long odd) {
        long inverse = odd;
        for (int i = 0; i < 6; i++) {
            inverse *= 2 - odd * inverse;
        }
        return inverse;
    }
}
