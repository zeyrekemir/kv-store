package de.zeyrek.kv;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Says which files belong to the store. It is replaced in one step, so a change
 * to several files either happens completely or not at all.
 *
 * @param log number of the current log
 * @param tables numbers of the tables, newest first
 */
record Manifest(long log, List<Long> tables) {

    private static final String NAME = "MANIFEST";

    Manifest {
        tables = List.copyOf(tables);
    }

    static boolean exists(Path directory) {
        return Files.exists(directory.resolve(NAME));
    }

    static Manifest read(Path directory) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(directory.resolve(NAME)));
        int length = data.remaining() - Integer.BYTES;
        if (length < Long.BYTES || length % Long.BYTES != 0
                || Disk.checksum(data.slice(0, length)) != data.getInt(length)) {
            throw new CorruptionException("The manifest is damaged");
        }
        long log = data.getLong();
        List<Long> tables = new ArrayList<>();
        while (data.remaining() > Integer.BYTES) {
            tables.add(data.getLong());
        }
        return new Manifest(log, tables);
    }

    void write(Path directory) throws IOException {
        ByteBuffer data = ByteBuffer.allocate((1 + tables.size()) * Long.BYTES + Integer.BYTES);
        data.putLong(log);
        tables.forEach(data::putLong);
        data.putInt(Disk.checksum(data.slice(0, data.position())));
        Disk.replaceAtomically(directory.resolve(NAME), data.array());
    }

    long highestNumber() {
        return tables.stream().mapToLong(Long::longValue).reduce(log, Math::max);
    }

    static Path logFile(Path directory, long number) {
        return directory.resolve(number + ".log");
    }

    static Path tableFile(Path directory, long number) {
        return directory.resolve(number + ".table");
    }
}
