package de.zeyrek.kv;

import static de.zeyrek.kv.KvStoreTest.bytes;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteAheadLogTest {

    /** The first failed sync took the entry with it. A second one must not confirm it. */
    @Test
    void neverConfirmsAfterAFailure(@TempDir Path directory) throws IOException {
        WriteAheadLog log = WriteAheadLog.create(directory.resolve("1.log"));
        long position = log.append(new Entry(bytes("a"), bytes("1")));
        log.close();
        assertThrows(IOException.class, () -> log.sync(position));
        assertThrows(IOException.class, () -> log.sync(position));
    }
}
