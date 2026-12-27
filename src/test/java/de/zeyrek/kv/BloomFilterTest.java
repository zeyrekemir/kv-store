package de.zeyrek.kv;

import static de.zeyrek.kv.KvStoreTest.bytes;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class BloomFilterTest {

    @Test
    void neverMissesAKeyAndRarelyGuessesWrong() {
        int count = 10_000;
        long[] hashes = new long[count];
        for (int i = 0; i < count; i++) {
            hashes[i] = BloomFilter.hash(bytes("key" + i));
        }
        BloomFilter written = BloomFilter.of(hashes, count);
        ByteBuffer buffer = ByteBuffer.allocate(written.encodedSize());
        written.writeTo(buffer);
        BloomFilter filter = BloomFilter.readFrom(buffer.flip());

        int wrong = 0;
        for (int i = 0; i < count; i++) {
            assertTrue(filter.mightContain(bytes("key" + i)));
            if (filter.mightContain(bytes("other" + i))) {
                wrong++;
            }
        }
        assertTrue(wrong < count * 0.02, wrong + " wrong answers");
    }
}
