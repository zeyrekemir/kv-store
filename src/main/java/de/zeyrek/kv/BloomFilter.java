package de.zeyrek.kv;

import java.nio.ByteBuffer;

/**
 * Tells quickly that a key is certainly not in a table, which saves reading
 * from disk. About 1 % of the time it says "maybe" for a missing key.
 */
final class BloomFilter {

    private static final int BITS_PER_KEY = 10;
    private static final int PROBES = 7;

    private final long[] words;

    private BloomFilter(long[] words) {
        this.words = words;
    }

    static BloomFilter of(long[] hashes, int count) {
        long bits = Math.max(64, (long) count * BITS_PER_KEY);
        BloomFilter filter = new BloomFilter(new long[Math.toIntExact((bits + 63) / 64)]);
        for (int i = 0; i < count; i++) {
            for (int probe = 0; probe < PROBES; probe++) {
                long bit = filter.bit(hashes[i], probe);
                filter.words[(int) (bit >>> 6)] |= 1L << bit;
            }
        }
        return filter;
    }

    boolean mightContain(byte[] key) {
        long hash = hash(key);
        for (int probe = 0; probe < PROBES; probe++) {
            long bit = bit(hash, probe);
            if ((words[(int) (bit >>> 6)] & 1L << bit) == 0) {
                return false;
            }
        }
        return true;
    }

    /** All probes come from one hash: start + probe * step. */
    private long bit(long hash, int probe) {
        long step = Long.rotateLeft(hash, 32) | 1;
        return Long.remainderUnsigned(hash + probe * step, words.length * 64L);
    }

    /** FNV-1a, followed by a mixing step that spreads the upper bits. */
    static long hash(byte[] key) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : key) {
            hash = (hash ^ (b & 0xff)) * 0x100000001b3L;
        }
        hash = (hash ^ hash >>> 33) * 0xff51afd7ed558ccdL;
        hash = (hash ^ hash >>> 33) * 0xc4ceb9fe1a85ec53L;
        return hash ^ hash >>> 33;
    }

    int encodedSize() {
        return words.length * Long.BYTES;
    }

    void writeTo(ByteBuffer target) {
        for (long word : words) {
            target.putLong(word);
        }
    }

    static BloomFilter readFrom(ByteBuffer source) {
        long[] words = new long[source.remaining() / Long.BYTES];
        source.asLongBuffer().get(words);
        return new BloomFilter(words);
    }
}
