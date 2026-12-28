package de.zeyrek.kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * A sorted file that never changes after it was written.
 *
 * <pre>
 * block 1 | checksum | block 2 | checksum | ... | index | filter | footer
 * </pre>
 *
 * The index holds the first key and the place of every block. Index and filter
 * stay in memory, so looking up a key reads at most one block.
 */
final class Table implements AutoCloseable {

    private static final int BLOCK_SIZE = 4096;
    private static final long MAGIC = 0x4b5653544f524531L; // "KVSTORE1"
    private static final int FOOTER = Long.BYTES + 3 * Integer.BYTES + Long.BYTES;

    private record Block(byte[] firstKey, long offset, int length) {
    }

    private final long number;
    private final FileChannel channel;
    private final List<Block> blocks;
    private final BloomFilter filter;

    private Table(long number, FileChannel channel, List<Block> blocks, BloomFilter filter) {
        this.number = number;
        this.channel = channel;
        this.blocks = blocks;
        this.filter = filter;
    }

    long number() {
        return number;
    }

    /** Writes entries, which must be sorted by key, and syncs the file. */
    static void write(Path file, Iterator<Entry> entries) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            List<Block> blocks = new ArrayList<>();
            List<Entry> pending = new ArrayList<>();
            int pendingSize = 0;
            long[] hashes = new long[1024];
            int count = 0;

            while (entries.hasNext()) {
                Entry entry = entries.next();
                if (count == hashes.length) {
                    hashes = Arrays.copyOf(hashes, count * 2);
                }
                hashes[count++] = BloomFilter.hash(entry.key());
                pending.add(entry);
                pendingSize += entry.encodedSize();
                if (pendingSize >= BLOCK_SIZE) {
                    blocks.add(writeBlock(channel, pending, pendingSize));
                    pending.clear();
                    pendingSize = 0;
                }
            }
            if (!pending.isEmpty()) {
                blocks.add(writeBlock(channel, pending, pendingSize));
            }
            writeEnd(channel, blocks, BloomFilter.of(hashes, count));
            channel.force(true);
        }
        Disk.syncDirectory(file.getParent());
    }

    private static Block writeBlock(FileChannel channel, List<Entry> entries, int size) throws IOException {
        long offset = channel.position();
        ByteBuffer buffer = ByteBuffer.allocate(size + Integer.BYTES);
        entries.forEach(entry -> entry.writeTo(buffer));
        buffer.putInt(Disk.checksum(buffer.slice(0, size))).flip();
        Disk.writeFully(channel, buffer);
        return new Block(entries.getFirst().key(), offset, size);
    }

    private static void writeEnd(FileChannel channel, List<Block> blocks, BloomFilter filter) throws IOException {
        long offset = channel.position();
        int indexSize = blocks.stream()
                .mapToInt(block -> Integer.BYTES + block.firstKey().length + Long.BYTES + Integer.BYTES)
                .reduce(0, Math::addExact);
        int filterSize = filter.encodedSize();
        ByteBuffer end = ByteBuffer.allocate(Math.addExact(indexSize, filterSize) + FOOTER);
        for (Block block : blocks) {
            end.putInt(block.firstKey().length).put(block.firstKey()).putLong(block.offset()).putInt(block.length());
        }
        filter.writeTo(end);
        int checksum = Disk.checksum(end.slice(0, end.position()));
        end.putLong(offset).putInt(indexSize).putInt(filterSize).putInt(checksum).putLong(MAGIC).flip();
        Disk.writeFully(channel, end);
    }

    static Table open(Path file, long number) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            long size = channel.size();
            if (size < FOOTER) {
                throw new CorruptionException(file + " is too short");
            }
            ByteBuffer footer = Disk.read(channel, size - FOOTER, FOOTER);
            long offset = footer.getLong();
            int indexSize = footer.getInt();
            int filterSize = footer.getInt();
            int checksum = footer.getInt();
            if (footer.getLong() != MAGIC || indexSize < 0 || filterSize < 0
                    || offset < 0 || offset + indexSize + filterSize != size - FOOTER) {
                throw new CorruptionException(file + " has no valid footer");
            }
            ByteBuffer end = Disk.read(channel, offset, indexSize + filterSize);
            if (Disk.checksum(end) != checksum) {
                throw new CorruptionException(file + " has a damaged index");
            }
            ByteBuffer index = end.slice(0, indexSize);
            List<Block> blocks = new ArrayList<>();
            while (index.hasRemaining()) {
                byte[] firstKey = new byte[index.getInt()];
                index.get(firstKey);
                blocks.add(new Block(firstKey, index.getLong(), index.getInt()));
            }
            return new Table(number, channel, blocks, BloomFilter.readFrom(end.slice(indexSize, filterSize)));
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /** Returns the entry, which may be a deletion, or null if the key is not in this table. */
    Entry get(byte[] key) throws IOException {
        if (!filter.mightContain(key)) {
            return null;
        }
        int block = blockFor(key);
        if (block < 0) {
            return null;
        }
        ByteBuffer data = read(blocks.get(block));
        while (data.hasRemaining()) {
            Entry entry = Entry.readFrom(data);
            int order = Entry.KEY_ORDER.compare(entry.key(), key);
            if (order == 0) {
                return entry;
            }
            if (order > 0) {
                return null;
            }
        }
        return null;
    }

    /** Index of the last block whose first key is not greater than the key, or -1. */
    private int blockFor(byte[] key) {
        int low = 0;
        int high = blocks.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (Entry.KEY_ORDER.compare(blocks.get(middle).firstKey(), key) <= 0) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return high;
    }

    private ByteBuffer read(Block block) throws IOException {
        ByteBuffer data = Disk.read(channel, block.offset(), block.length() + Integer.BYTES);
        ByteBuffer content = data.slice(0, block.length());
        if (Disk.checksum(content) != data.getInt(block.length())) {
            throw new CorruptionException("Table " + number + " is damaged at position " + block.offset());
        }
        return content;
    }

    /** All entries from the given key on, sorted. A null key means from the start. */
    Iterator<Entry> iterator(byte[] from) {
        return new Iterator<>() {
            private int nextBlock = from == null ? 0 : Math.max(0, blockFor(from));
            private ByteBuffer data = ByteBuffer.allocate(0);
            private Entry next = advance();

            private Entry advance() {
                while (true) {
                    while (data.hasRemaining()) {
                        Entry entry = Entry.readFrom(data);
                        if (from == null || Entry.KEY_ORDER.compare(entry.key(), from) >= 0) {
                            return entry;
                        }
                    }
                    if (nextBlock == blocks.size()) {
                        return null;
                    }
                    try {
                        data = read(blocks.get(nextBlock++));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Entry next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Entry result = next;
                next = advance();
                return result;
            }
        };
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
