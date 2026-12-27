package de.zeyrek.kv;

import static de.zeyrek.kv.KvStoreTest.assertContent;
import static de.zeyrek.kv.KvStoreTest.bytes;
import static de.zeyrek.kv.KvStoreTest.get;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CrashTest {

    private static final KvStore.Options SMALL = new KvStore.Options(500, 2);

    @TempDir
    Path directory;

    private static final class Crash extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** Stops before every single file operation of flushing and merging, one after the other. */
    @Test
    void survivesACrashAtEveryStep() throws IOException {
        int crashes = 0;
        for (int stopAt = 1; ; stopAt++) {
            Path folder = directory.resolve("" + stopAt);
            Map<String, String> confirmed = new TreeMap<>();
            String unconfirmed = writeUntilCrash(folder, stopAt, confirmed);
            if (unconfirmed == null) {
                break;
            }
            crashes++;
            try (KvStore store = KvStore.open(folder, SMALL)) {
                // The change during which it crashed may be there or not. All others must be.
                String value = get(store, unconfirmed);
                if (value != null && !value.equals(confirmed.get(unconfirmed))) {
                    confirmed.put(unconfirmed, value);
                }
                assertContent(confirmed, store);
                store.put(bytes("after"), bytes("crash"));
                assertEquals("crash", get(store, "after"));
            }
        }
        assertTrue(crashes > 20, "only " + crashes + " crashes");
    }

    /** Returns the key that was being written, or null if no crash happened. */
    private static String writeUntilCrash(Path folder, int stopAt, Map<String, String> confirmed) throws IOException {
        int[] step = {0};
        try (KvStore store = KvStore.open(folder, SMALL, name -> {
            if (++step[0] == stopAt) {
                throw new Crash();
            }
        })) {
            for (int i = 0; i < 150; i++) {
                String key = "key" + i % 40;
                try {
                    store.put(bytes(key), bytes("value" + i));
                } catch (Crash e) {
                    assertThrows(IOException.class, () -> store.put(bytes("x"), bytes("y")));
                    return key;
                }
                confirmed.put(key, "value" + i);
            }
            return null;
        }
    }

    /** Cuts the log at every byte. What remains must be exactly the complete records. */
    @Test
    void acceptsALogThatEndsAnywhere() throws IOException {
        Path original = directory.resolve("original");
        int[] ends = new int[11];
        Path log = Manifest.logFile(original, 1);
        try (KvStore store = KvStore.open(original)) {
            for (int i = 1; i <= 10; i++) {
                store.put(bytes("key" + i), bytes("value" + i));
                ends[i] = (int) Files.size(log);
            }
        }
        byte[] complete = Files.readAllBytes(log);
        for (int length = 0; length <= complete.length; length++) {
            Files.write(log, Arrays.copyOf(complete, length));
            int limit = length;
            Map<String, String> expected = new TreeMap<>();
            for (int i = 1; i <= 10 && ends[i] <= limit; i++) {
                expected.put("key" + i, "value" + i);
            }
            try (KvStore store = KvStore.open(original)) {
                assertContent(expected, store);
            }
        }
    }

    @Test
    void ignoresZerosAtTheEndOfTheLog() throws IOException {
        Path log = Manifest.logFile(directory, 1);
        try (KvStore store = KvStore.open(directory)) {
            store.put(bytes("a"), bytes("1"));
        }
        byte[] content = Files.readAllBytes(log);
        Files.write(log, Arrays.copyOf(content, content.length + 10_000));
        try (KvStore store = KvStore.open(directory)) {
            assertContent(Map.of("a", "1"), store);
        }
    }

    @Test
    void reportsDamageInsteadOfReturningWrongData() throws IOException {
        Path log = Manifest.logFile(directory, 1);
        try (KvStore store = KvStore.open(directory)) {
            store.put(bytes("a"), bytes("1"));
            store.put(bytes("b"), bytes("2"));
        }
        flipByte(log, 10);
        assertThrows(CorruptionException.class, () -> KvStore.open(directory));
    }

    /** Changes every byte of a table once. Each time the store must notice. */
    @Test
    void noticesEveryChangedByteInATable() throws IOException {
        Path file = directory.resolve("1.table");
        Table.write(file, java.util.List.of(new Entry(bytes("a"), bytes("1")), new Entry(bytes("b"), null)).iterator());
        long size = Files.size(file);
        for (int i = 0; i < size; i++) {
            flipByte(file, i);
            assertThrows(CorruptionException.class, () -> {
                try (Table table = Table.open(file, 1)) {
                    table.get(bytes("a"));
                }
            }, "byte " + i);
            flipByte(file, i);
        }
    }

    private static void flipByte(Path file, int position) throws IOException {
        byte[] content = Files.readAllBytes(file);
        content[position] ^= 1;
        Files.write(file, content);
    }

    /** Kills a real process while it writes. Every change it had confirmed must be there. */
    @Test
    void survivesAKilledProcess() throws Exception {
        Path data = directory.resolve("data");
        for (int round = 0; round < 3; round++) {
            Path output = directory.resolve("output" + round);
            Process process = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), Writer.class.getName(), data.toString(), "" + round)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(output.toFile()).start();
            while (process.isAlive() && confirmed(output) < 300) {
                Thread.sleep(5);
            }
            process.destroyForcibly().waitFor();

            int confirmed = confirmed(output);
            assertTrue(confirmed >= 300);
            try (KvStore store = KvStore.open(data, SMALL)) {
                for (int i = 0; i < confirmed; i++) {
                    assertEquals("" + i, get(store, "round" + round + "-" + i));
                }
            }
        }
    }

    /** The process writes one line per confirmed change. */
    private static int confirmed(Path output) throws IOException {
        return (int) Files.readString(output).chars().filter(c -> c == '\n').count();
    }

    static final class Writer {
        public static void main(String[] args) throws IOException {
            try (KvStore store = KvStore.open(Path.of(args[0]), SMALL)) {
                for (int i = 0; i < 1_000_000; i++) {
                    store.put(bytes("round" + args[1] + "-" + i), bytes("" + i));
                    System.out.println(i);
                }
            }
        }
    }
}
