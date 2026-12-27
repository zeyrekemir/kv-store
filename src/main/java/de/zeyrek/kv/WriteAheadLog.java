package de.zeyrek.kv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/**
 * Every change is appended here before it counts. After a crash the log is
 * replayed.
 *
 * <p>Record: checksum (4 bytes), length (4 bytes), entry.
 */
final class WriteAheadLog implements AutoCloseable {

    private static final int HEADER = 2 * Integer.BYTES;

    private final FileChannel channel;
    private final Object monitor = new Object();

    // All guarded by the monitor.
    private ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private long appended;
    private long synced;
    private boolean syncing;
    private IOException failure;

    private WriteAheadLog(FileChannel channel, long length) {
        this.channel = channel;
        this.appended = length;
        this.synced = length;
    }

    static WriteAheadLog create(Path file) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.READ, StandardOpenOption.WRITE);
        channel.force(true);
        Disk.syncDirectory(file.getParent());
        return new WriteAheadLog(channel, 0);
    }

    /** Opens an existing log and passes its entries to the consumer, oldest first. */
    static WriteAheadLog recover(Path file, Consumer<Entry> consumer) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            long end = replay(channel, consumer);
            channel.truncate(end);
            channel.force(true);
            channel.position(end);
            return new WriteAheadLog(channel, end);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Returns the position after the last complete record. An unfinished record
     * at the end is normal after a crash: it was never confirmed. A damaged
     * record with more data behind it is not, so that is reported.
     */
    private static long replay(FileChannel channel, Consumer<Entry> consumer) throws IOException {
        long size = channel.size();
        long position = 0;
        while (size - position >= HEADER) {
            ByteBuffer header = Disk.read(channel, position, HEADER);
            int checksum = header.getInt();
            int length = header.getInt();
            long next = position + HEADER + length;
            if (length > 0 && next > size) {
                return position;
            }
            ByteBuffer payload = length > 0 ? Disk.read(channel, position + HEADER, length) : null;
            if (payload == null || Disk.checksum(payload) != checksum) {
                if (next == size || onlyZeros(channel, position, size)) {
                    return position;
                }
                throw new CorruptionException("Log is damaged at position " + position);
            }
            consumer.accept(Entry.readFrom(payload));
            position = next;
        }
        return position;
    }

    /** After a power failure a file can be longer than the data that reached it. */
    private static boolean onlyZeros(FileChannel channel, long position, long size) throws IOException {
        for (long at = position; at < size; at += 8192) {
            ByteBuffer part = Disk.read(channel, at, (int) Math.min(8192, size - at));
            while (part.hasRemaining()) {
                if (part.get() != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Adds an entry in memory and returns the position to pass to {@link #sync}.
     * The entry is safe only after that call.
     */
    long append(Entry entry) {
        int length = entry.encodedSize();
        ByteBuffer record = ByteBuffer.allocate(HEADER + length);
        record.position(HEADER);
        entry.writeTo(record);
        record.putInt(0, Disk.checksum(record.slice(HEADER, length))).putInt(Integer.BYTES, length);
        synchronized (monitor) {
            pending.write(record.array(), 0, record.capacity());
            appended += record.capacity();
            return appended;
        }
    }

    /**
     * Waits until the log is on disk up to the position. One thread writes for
     * all that are waiting, while others already add entries for the next round
     * (group commit). A single sync can so confirm many changes.
     */
    void sync(long position) throws IOException {
        ByteArrayOutputStream batch;
        long target;
        synchronized (monitor) {
            waitForSync(position);
            if (synced >= position) {
                return;
            }
            if (failure != null) {
                throw new IOException("The log could not be written", failure);
            }
            syncing = true;
            batch = pending;
            target = appended;
            pending = new ByteArrayOutputStream();
        }
        IOException problem = null;
        try {
            Disk.writeFully(channel, ByteBuffer.wrap(batch.toByteArray()));
            channel.force(false);
        } catch (IOException e) {
            problem = e;
        }
        synchronized (monitor) {
            syncing = false;
            if (problem == null) {
                synced = target;
            } else {
                failure = problem;
            }
            monitor.notifyAll();
        }
        if (problem != null) {
            throw problem;
        }
    }

    /**
     * Waits until the log is synced up to the position or nobody is syncing.
     * An interruption is passed on afterwards.
     */
    private void waitForSync(long position) {
        boolean interrupted = false;
        while (syncing && synced < position) {
            try {
                monitor.wait();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    long size() {
        synchronized (monitor) {
            return appended;
        }
    }

    /** Called once all entries are safe elsewhere, so nobody has to wait for this log any more. */
    void retire() throws IOException {
        synchronized (monitor) {
            waitForSync(Long.MAX_VALUE);
            synced = Long.MAX_VALUE;
        }
        channel.close();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
