package de.zeyrek.kv;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Comparator;

/** A key with its value. A missing value marks the key as deleted. */
record Entry(byte[] key, byte[] value) {

    static final Comparator<byte[]> KEY_ORDER = Arrays::compareUnsigned;

    private static final int DELETED = -1;

    boolean isDeleted() {
        return value == null;
    }

    int encodedSize() {
        return 2 * Integer.BYTES + key.length + (value == null ? 0 : value.length);
    }

    void writeTo(ByteBuffer target) {
        target.putInt(key.length).putInt(value == null ? DELETED : value.length).put(key);
        if (value != null) {
            target.put(value);
        }
    }

    static Entry readFrom(ByteBuffer source) {
        byte[] key = new byte[source.getInt()];
        int valueLength = source.getInt();
        source.get(key);
        if (valueLength == DELETED) {
            return new Entry(key, null);
        }
        byte[] value = new byte[valueLength];
        source.get(value);
        return new Entry(key, value);
    }
}
