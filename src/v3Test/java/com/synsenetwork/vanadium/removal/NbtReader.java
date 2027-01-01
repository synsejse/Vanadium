package com.synsenetwork.vanadium.removal;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads Minecraft's binary tags without Minecraft. A compound is a {@code Map}, a list a {@code List}, and everything
 * else the Java value or array of its type.
 */
final class NbtReader {
    private static final int COMPOUND = 10;

    private final DataInputStream input;

    private NbtReader(DataInputStream input) {
        this.input = input;
    }

    /** A whole file or chunk, decompressed. The caller closes the stream. */
    static Map<String, Object> read(InputStream input) throws IOException {
        NbtReader reader = new NbtReader(new DataInputStream(input));
        int type = reader.input.readUnsignedByte();
        if (type != COMPOUND) {
            throw new IOException("the data begins with a tag of the type " + type);
        }
        // The root has a name, which is empty.
        reader.input.readUTF();
        return reader.readCompound();
    }

    private Map<String, Object> readCompound() throws IOException {
        Map<String, Object> compound = new LinkedHashMap<>();
        for (int type = this.input.readUnsignedByte(); type != 0; type = this.input.readUnsignedByte()) {
            String name = this.input.readUTF();
            compound.put(name, this.readValue(type));
        }
        return compound;
    }

    private Object readValue(int type) throws IOException {
        return switch (type) {
            case 1 -> this.input.readByte();
            case 2 -> this.input.readShort();
            case 3 -> this.input.readInt();
            case 4 -> this.input.readLong();
            case 5 -> this.input.readFloat();
            case 6 -> this.input.readDouble();
            case 7 -> this.readBytes();
            case 8 -> this.input.readUTF();
            case 9 -> this.readList();
            case COMPOUND -> this.readCompound();
            case 11 -> this.readInts();
            case 12 -> this.readLongs();
            default -> throw new IOException("there is no tag of the type " + type);
        };
    }

    private byte[] readBytes() throws IOException {
        byte[] bytes = new byte[this.input.readInt()];
        this.input.readFully(bytes);
        return bytes;
    }

    private int[] readInts() throws IOException {
        int[] ints = new int[this.input.readInt()];
        for (int i = 0; i < ints.length; i++) {
            ints[i] = this.input.readInt();
        }
        return ints;
    }

    private long[] readLongs() throws IOException {
        long[] longs = new long[this.input.readInt()];
        for (int i = 0; i < longs.length; i++) {
            longs[i] = this.input.readLong();
        }
        return longs;
    }

    private List<Object> readList() throws IOException {
        int type = this.input.readUnsignedByte();
        int size = this.input.readInt();
        List<Object> list = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            list.add(this.readValue(type));
        }
        return list;
    }
}
