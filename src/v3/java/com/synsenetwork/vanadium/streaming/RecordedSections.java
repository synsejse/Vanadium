package com.synsenetwork.vanadium.streaming;

/**
 * The sections of one chunk as a {@link SectionRecorder} has copied them. Nobody changes the arrays any more, so any
 * thread may encode them.
 */
final class RecordedSections {
    /** All that vanilla wrote except for the longs: counts, bits per entry and palettes. */
    private final byte[] rest;

    /** Where in {@link #rest} the longs with the same index belong, in ascending order. */
    private final int[] offsets;
    private final long[][] longs;

    RecordedSections(byte[] rest, int[] offsets, long[][] longs) {
        this.rest = rest;
        this.offsets = offsets;
        this.longs = longs;
    }

    /** The bytes that vanilla would have written. */
    byte[] encode() {
        int length = this.rest.length;
        for (long[] words : this.longs) {
            length += words.length * Long.BYTES;
        }

        byte[] encoded = new byte[length];
        int read = 0;
        int written = 0;
        for (int i = 0; i < this.longs.length; i++) {
            int before = this.offsets[i] - read;
            System.arraycopy(this.rest, read, encoded, written, before);
            read += before;
            written += before;
            for (long word : this.longs[i]) {
                putLong(encoded, written, word);
                written += Long.BYTES;
            }
        }
        System.arraycopy(this.rest, read, encoded, written, this.rest.length - read);
        return encoded;
    }

    /** The highest byte first, as Netty writes it. */
    private static void putLong(byte[] target, int index, long value) {
        target[index] = (byte) (value >>> 56);
        target[index + 1] = (byte) (value >>> 48);
        target[index + 2] = (byte) (value >>> 40);
        target[index + 3] = (byte) (value >>> 32);
        target[index + 4] = (byte) (value >>> 24);
        target[index + 5] = (byte) (value >>> 16);
        target[index + 6] = (byte) (value >>> 8);
        target[index + 7] = (byte) value;
    }
}
