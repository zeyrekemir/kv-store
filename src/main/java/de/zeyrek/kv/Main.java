package de.zeyrek.kv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Command line access and a small benchmark. */
public final class Main {

    private static final String USAGE = """
            Usage:
              <directory> put <key> <value>
              <directory> get <key>
              <directory> delete <key>
              <directory> scan [<from> [<to>]]
              <empty directory> bench""";

    private static final long KEYS = 64_000;

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        String command = args.length < 2 ? "" : args[1] + " " + (args.length - 2);
        switch (command) {
            case "put 2" -> with(args, store -> store.put(bytes(args[2]), bytes(args[3])));
            case "get 1" -> with(args, store -> System.out.println(store.get(bytes(args[2])).map(Main::text).orElse("(not found)")));
            case "delete 1" -> with(args, store -> store.delete(bytes(args[2])));
            case "scan 0", "scan 1", "scan 2" -> with(args, store -> store.scan(
                    args.length > 2 ? bytes(args[2]) : null,
                    args.length > 3 ? bytes(args[3]) : null,
                    (key, value) -> System.out.println(text(key) + " = " + text(value))));
            case "bench 0" -> benchmark(Path.of(args[0]));
            default -> {
                System.err.println(USAGE);
                System.exit(2);
            }
        }
    }

    private interface Action {
        void run(KvStore store) throws IOException;
    }

    private static void with(String[] args, Action action) throws IOException {
        try (KvStore store = KvStore.open(Path.of(args[0]))) {
            action.run(store);
        }
    }

    private static void benchmark(Path directory) throws Exception {
        if (Files.exists(directory)) {
            System.err.println("The directory must not exist yet: " + directory);
            System.exit(2);
        }
        byte[] value = new byte[100];
        new Random(1).nextBytes(value);
        try (KvStore store = KvStore.open(directory)) {
            measure("Write, 1 thread", 1, 2_000, i -> store.put(key(i), value));
            measure("Write, 64 threads", 64, 1_000, i -> store.put(key(i), value));
            measure("Read, 1 thread", 1, 300_000, i -> store.get(key(i * 7919L % KEYS)));
            measure("Read, 8 threads", 8, 100_000, i -> store.get(key(i * 7919L % KEYS)));
            measure("Read missing key", 1, 300_000, i -> store.get(key(1_000_000 + i)));
        }
    }

    private interface Operation {
        void run(long number) throws IOException;
    }

    private static void measure(String name, int threads, int perThread, Operation operation) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int thread = 0; thread < threads; thread++) {
                long first = (long) thread * perThread;
                tasks.add(() -> {
                    for (int i = 0; i < perThread; i++) {
                        operation.run(first + i);
                    }
                    return null;
                });
            }
            long start = System.nanoTime();
            for (Future<Void> result : pool.invokeAll(tasks)) {
                result.get();
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            System.out.printf("%-20s %,12.0f per second%n", name, threads * perThread / seconds);
        }
    }

    private static byte[] key(long number) {
        return bytes("key-%010d".formatted(number));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
