package de.zeyrek.kv;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class KvStoreTest {

    /** Small enough that tables are written and merged all the time. */
    private static final KvStore.Options SMALL = new KvStore.Options(2_000, 3);

    @TempDir
    Path directory;

    @Test
    void keepsTheLatestValue() throws IOException {
        try (KvStore store = KvStore.open(directory)) {
            store.put(bytes("a"), bytes("1"));
            store.put(bytes("a"), bytes("2"));
            store.put(bytes("b"), bytes(""));
            store.delete(bytes("c"));
            assertEquals("2", get(store, "a"));
            assertEquals("", get(store, "b"));
            assertEquals(null, get(store, "c"));
        }
    }

    @Test
    void sortsKeysAsUnsignedBytes() throws IOException {
        try (KvStore store = KvStore.open(directory)) {
            store.put(new byte[] {(byte) 0x80}, bytes("high"));
            store.put(new byte[] {0x7f}, bytes("low"));
            List<String> values = new ArrayList<>();
            store.scan(null, null, (key, value) -> values.add(text(value)));
            assertEquals(List.of("low", "high"), values);
        }
    }

    /** Runs random operations against the store and a TreeMap. Both must always agree. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5})
    void behavesLikeATreeMap(long seed) throws IOException {
        Random random = new Random(seed);
        TreeMap<String, String> model = new TreeMap<>();
        KvStore store = KvStore.open(directory, SMALL);
        try {
            for (int i = 0; i < 3_000; i++) {
                String key = "k" + random.nextInt(300);
                switch (random.nextInt(20)) {
                    case 0, 1, 2, 3 -> {
                        store.delete(bytes(key));
                        model.remove(key);
                    }
                    case 4, 5, 6, 7 -> assertEquals(model.get(key), get(store, key));
                    case 8 -> {
                        String to = "k" + random.nextInt(300);
                        if (key.compareTo(to) <= 0) {
                            assertEquals(model.subMap(key, to), scan(store, key, to));
                        }
                    }
                    case 9 -> {
                        if (random.nextInt(10) == 0) {
                            store.close();
                            store = KvStore.open(directory, SMALL);
                        }
                    }
                    default -> {
                        String value = "v" + i + "x".repeat(random.nextInt(60));
                        store.put(bytes(key), bytes(value));
                        model.put(key, value);
                    }
                }
            }
            assertEquals(model, scan(store, null, null));
        } finally {
            store.close();
        }
    }

    @Test
    void mergingRemovesOldValuesAndDeletions() throws IOException {
        try (KvStore store = KvStore.open(directory, SMALL)) {
            for (int i = 0; i < 1_500; i++) {
                store.put(bytes("key" + i % 10), bytes("value" + i));
                store.delete(bytes("gone" + i % 10));
            }
            assertEquals(10, scan(store, null, null).size());
        }
        try (var files = Files.list(directory)) {
            long size = files.mapToLong(file -> file.toFile().length()).sum();
            assertTrue(size < 10_000, "but was " + size);
        }
    }

    @Test
    void severalThreadsCanWriteAndRead() throws Exception {
        try (KvStore store = KvStore.open(directory, new KvStore.Options(20_000, 3));
                ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> results = new ArrayList<>();
            for (int thread = 0; thread < 8; thread++) {
                String prefix = "t" + thread + "-";
                results.add(pool.submit(() -> {
                    for (int i = 0; i < 500; i++) {
                        store.put(bytes(prefix + i), bytes("" + i));
                        assertEquals("" + i, get(store, prefix + i));
                    }
                    return null;
                }));
            }
            for (Future<?> result : results) {
                result.get();
            }
            assertEquals(4_000, scan(store, null, null).size());
        }
    }

    @Test
    void refusesWrongUse() throws IOException {
        KvStore store = KvStore.open(directory);
        assertThrows(IOException.class, () -> KvStore.open(directory));
        assertThrows(IllegalArgumentException.class, () -> store.put(new byte[KvStore.MAX_KEY_BYTES + 1], bytes("")));
        store.put(bytes("a"), bytes("1"));
        assertThrows(IllegalStateException.class, () -> store.scan(null, null, (key, value) -> {
            try {
                store.delete(key);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }));
        store.close();
        assertThrows(IllegalStateException.class, () -> store.get(bytes("a")));
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static String get(KvStore store, String key) throws IOException {
        return store.get(bytes(key)).map(KvStoreTest::text).orElse(null);
    }

    static SortedMap<String, String> scan(KvStore store, String from, String to) throws IOException {
        SortedMap<String, String> result = new TreeMap<>();
        store.scan(from == null ? null : bytes(from), to == null ? null : bytes(to),
                (key, value) -> assertEquals(null, result.put(text(key), text(value))));
        return result;
    }

    static void assertContent(Map<String, String> expected, KvStore store) throws IOException {
        assertEquals(expected, scan(store, null, null));
    }
}
