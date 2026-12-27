package de.zeyrek.kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A key-value store on disk, built as a log-structured merge tree.
 *
 * <p>Once {@link #put} or {@link #delete} returns, the change survives a crash.
 * All methods may be called from several threads. A directory can be open only
 * once at a time.
 */
public final class KvStore implements AutoCloseable {

    /**
     * @param memoryBytes size of the log at which the entries in memory move to a table
     * @param maxTables number of tables above which all are merged into one
     */
    public record Options(long memoryBytes, int maxTables) {

        public static final Options DEFAULT = new Options(8L << 20, 6);

        public Options {
            if (memoryBytes < 1 || maxTables < 1) {
                throw new IllegalArgumentException("Options must be positive");
            }
        }
    }

    public static final int MAX_KEY_BYTES = 64 << 10;
    public static final int MAX_VALUE_BYTES = 64 << 20;

    private final Path directory;
    private final Options options;
    private final Consumer<String> steps;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private final FileChannel lockFile;
    private WriteAheadLog log;
    private Manifest manifest;
    private TreeMap<byte[], Entry> memory = new TreeMap<>(Entry.KEY_ORDER);
    private List<Table> tables = new ArrayList<>(); // newest first
    private long nextNumber;
    private Throwable failure;
    private boolean closed;

    private KvStore(Path directory, Options options, Consumer<String> steps) throws IOException {
        this.directory = directory;
        this.options = options;
        this.steps = steps;
        Files.createDirectories(directory);
        this.lockFile = lock(directory);
        try {
            recover();
        } catch (IOException | RuntimeException e) {
            release();
            throw e;
        }
    }

    public static KvStore open(Path directory) throws IOException {
        return open(directory, Options.DEFAULT);
    }

    public static KvStore open(Path directory, Options options) throws IOException {
        return open(directory, options, step -> { });
    }

    /** Tests use the consumer to stop at every step, as a crash would. */
    static KvStore open(Path directory, Options options, Consumer<String> steps) throws IOException {
        return new KvStore(directory, options, steps);
    }

    private static FileChannel lock(Path directory) throws IOException {
        FileChannel channel = FileChannel.open(directory.resolve("LOCK"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = null;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            // Open in this process already. Handled below.
        }
        if (lock == null) {
            channel.close();
            throw new IOException(directory + " is already open");
        }
        return channel;
    }

    private void recover() throws IOException {
        if (!Manifest.exists(directory)) {
            log = WriteAheadLog.create(Manifest.logFile(directory, 1));
            manifest = new Manifest(1, List.of());
            manifest.write(directory);
            nextNumber = 2;
            return;
        }
        manifest = Manifest.read(directory);
        nextNumber = manifest.highestNumber() + 1;
        deleteUnlistedFiles();
        for (long number : manifest.tables()) {
            tables.add(Table.open(Manifest.tableFile(directory, number), number));
        }
        log = WriteAheadLog.recover(Manifest.logFile(directory, manifest.log()), entry -> memory.put(entry.key(), entry));
    }

    /** A crash can leave files that were not in use yet, or not any more. */
    private void deleteUnlistedFiles() throws IOException {
        List<Path> listed = new ArrayList<>();
        listed.add(Manifest.logFile(directory, manifest.log()));
        manifest.tables().forEach(number -> listed.add(Manifest.tableFile(directory, number)));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, KvStore::isOwnFile)) {
            for (Path file : files) {
                if (!listed.contains(file)) {
                    Files.delete(file);
                }
            }
        }
    }

    private static boolean isOwnFile(Path file) {
        return file.getFileName().toString().matches("\\d+\\.(log|table)|MANIFEST\\.tmp");
    }

    public void put(byte[] key, byte[] value) throws IOException {
        if (value.length > MAX_VALUE_BYTES) {
            throw new IllegalArgumentException("Value is larger than 64 MB");
        }
        write(new Entry(checkKey(key).clone(), value.clone()));
    }

    public void delete(byte[] key) throws IOException {
        write(new Entry(checkKey(key).clone(), null));
    }

    private static byte[] checkKey(byte[] key) {
        if (key.length > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("Key is larger than 64 KB");
        }
        return key;
    }

    private void write(Entry entry) throws IOException {
        if (lock.getReadHoldCount() > 0) {
            throw new IllegalStateException("A scan must not change the store");
        }
        WriteAheadLog usedLog;
        long position;
        lock.writeLock().lock();
        try {
            checkUsable();
            try {
                usedLog = log;
                position = log.append(entry);
                memory.put(entry.key(), entry);
                if (log.size() >= options.memoryBytes()) {
                    flushMemory();
                    if (tables.size() > options.maxTables()) {
                        mergeTables();
                    }
                }
            } catch (IOException | RuntimeException | Error e) {
                // Files and memory may disagree now. Opening again repairs that.
                failure = e;
                throw e;
            }
        } finally {
            lock.writeLock().unlock();
        }
        // Outside the lock, so that several writers can share one sync.
        try {
            usedLog.sync(position);
        } catch (IOException e) {
            fail(e);
            throw e;
        }
    }

    /** After a failed sync the system may have dropped the data, so trying again would prove nothing. */
    private void fail(IOException e) {
        lock.writeLock().lock();
        try {
            failure = e;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Optional<byte[]> get(byte[] key) throws IOException {
        Objects.requireNonNull(key);
        lock.readLock().lock();
        try {
            checkUsable();
            Entry entry = memory.get(key);
            for (int i = 0; entry == null && i < tables.size(); i++) {
                entry = tables.get(i).get(key);
            }
            return entry == null || entry.isDeleted() ? Optional.empty() : Optional.of(entry.value().clone());
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Passes all entries with from &lt;= key &lt; to in order to the consumer. A null
     * limit leaves that side open. Writers wait until the scan is done.
     */
    public void scan(byte[] from, byte[] to, BiConsumer<byte[], byte[]> consumer) throws IOException {
        lock.readLock().lock();
        try {
            checkUsable();
            Collection<Entry> recent = (from == null ? memory : memory.tailMap(from, true)).values();
            List<Iterator<Entry>> sources = new ArrayList<>();
            sources.add(recent.iterator());
            tables.forEach(table -> sources.add(table.iterator(from)));
            MergeIterator entries = new MergeIterator(sources);
            while (entries.hasNext()) {
                Entry entry = entries.next();
                if (to != null && Entry.KEY_ORDER.compare(entry.key(), to) >= 0) {
                    return;
                }
                if (!entry.isDeleted()) {
                    consumer.accept(entry.key().clone(), entry.value().clone());
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Moves the entries from memory to a new table and starts an empty log. */
    private void flushMemory() throws IOException {
        long tableNumber = nextNumber++;
        long logNumber = nextNumber++;
        Table.write(Manifest.tableFile(directory, tableNumber), memory.values().iterator());
        steps.accept("table written");
        WriteAheadLog newLog = WriteAheadLog.create(Manifest.logFile(directory, logNumber));
        steps.accept("log created");

        List<Long> numbers = new ArrayList<>(manifest.tables());
        numbers.addFirst(tableNumber);
        long oldLogNumber = manifest.log();
        manifest = new Manifest(logNumber, numbers);
        manifest.write(directory);
        steps.accept("manifest replaced");

        tables.addFirst(Table.open(Manifest.tableFile(directory, tableNumber), tableNumber));
        memory = new TreeMap<>(Entry.KEY_ORDER);
        log.retire();
        log = newLog;
        Files.delete(Manifest.logFile(directory, oldLogNumber));
        steps.accept("old log deleted");
    }

    /**
     * Joins all tables into one. Replaced values disappear, and so do deletions,
     * because no older table is left in which the key could still exist.
     */
    private void mergeTables() throws IOException {
        long number = nextNumber++;
        List<Iterator<Entry>> sources = tables.stream().map(table -> table.iterator(null)).toList();
        try {
            Table.write(Manifest.tableFile(directory, number), withoutDeleted(new MergeIterator(sources)));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        steps.accept("merged table written");
        manifest = new Manifest(manifest.log(), List.of(number));
        manifest.write(directory);
        steps.accept("manifest replaced after merge");

        List<Table> old = tables;
        tables = new ArrayList<>(List.of(Table.open(Manifest.tableFile(directory, number), number)));
        for (Table table : old) {
            table.close();
            Files.delete(Manifest.tableFile(directory, table.number()));
            steps.accept("old table deleted");
        }
    }

    private static Iterator<Entry> withoutDeleted(Iterator<Entry> entries) {
        return new Iterator<>() {
            private Entry next = advance();

            private Entry advance() {
                while (entries.hasNext()) {
                    Entry entry = entries.next();
                    if (!entry.isDeleted()) {
                        return entry;
                    }
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Entry next() {
                Entry result = next;
                next = advance();
                return result;
            }
        };
    }

    private void checkUsable() throws IOException {
        if (closed) {
            throw new IllegalStateException("The store is closed");
        }
        if (failure != null) {
            throw new IOException("An earlier write failed. Open the store again.", failure);
        }
    }

    /** Nothing needs to be saved here, because every confirmed change is in the log already. */
    @Override
    public void close() throws IOException {
        lock.writeLock().lock();
        try {
            if (!closed) {
                closed = true;
                release();
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void release() throws IOException {
        try {
            if (log != null) {
                log.close();
            }
            for (Table table : tables) {
                table.close();
            }
        } finally {
            lockFile.close();
        }
    }
}
