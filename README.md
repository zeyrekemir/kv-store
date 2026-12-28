# KV Store

A small database engine in Java, written from scratch and without external libraries. It stores keys and values on disk and loses nothing even if the program crashes in the middle of a write. The design (log-structured merge tree) is the same one used by RocksDB and Cassandra.

![KV Store at a glance](bilder/ueberblick.png)

The project shows what happens inside a database after you have written `INSERT`.

```java
try (KvStore store = KvStore.open(Path.of("daten"))) {
    store.put(key, value);
    Optional<byte[]> result = store.get(key);
    store.scan(from, to, (k, v) -> ...);
}
```

## How it works

```mermaid
flowchart LR
  W[put / delete] --> L[Log on disk]
  L --> M[Sorted entries in memory]
  M -- when full --> T1[New table]
  T1 --> C[Compaction]
  T2[Older tables] --> C
  C --> T3[One table without leftovers]
  G[get] --> M
  G --> F[Bloom filter] --> T1
```

1. Every change goes into a log first. It only counts as saved once it is really on disk.
2. When the log is large enough, the entries are written as a sorted table. A table is never changed after that.
3. When there are too many tables, all of them are merged into one. Overwritten and deleted values are dropped.
4. When reading, a Bloom filter tells which tables certainly do not contain a key. At most one block is read per table.

## Decisions

**Waiting for the disk together.** Waiting for the disk is the most expensive step. If several threads write at the same time, one of them does the waiting for all (group commit). With 64 threads this allows around 30 times more writes per second than with one.

**Switching several files at once.** A directory file (`MANIFEST`) lists which files are valid, and it is replaced in a single step. After a crash either the old or the new state applies, never a mix.

**Reporting damage instead of guessing.** Every block has a checksum. An incomplete last entry in the log is normal after a crash and is discarded, because it was never confirmed. Damage in the middle of the data leads to an error.

**No more writes after a write error.** If writing to disk fails, the store accepts nothing more until it is opened again. A second attempt could otherwise confirm data that is already lost.

## Tests

- Random sequences of writes, deletes, reads and restarts run against the store and a `TreeMap` at the same time. Both must always match.
- While tables are written and merged, a crash is triggered once at every intermediate step. Everything confirmed must still be there afterwards.
- The log is cut off at every possible position.
- Every byte of a table is changed once. Every change must be detected.
- A real process is killed while writing.

## Measurements

Measured with `bench` on a Windows computer, values of 100 bytes, every change secured individually. The data fits into memory, so the read figures do not show the disk.

| Operation | per second |
|---|---|
| Write, 1 thread | 440 |
| Write, 64 threads | 13,700 |
| Read, 1 thread | 172,000 |
| Read, 8 threads | 128,000 |
| Look up a missing key | 2,350,000 |

Reading does not get faster with several threads. The next step would be a separate cache for blocks.

## Limits

- Compaction does not run in the background. Other operations wait during that time.
- There are no transactions across several keys.
- Nobody can write during a `scan`.
- A learning project, not a replacement for a proven database.

## Getting started

Requires Java 21. Maven is downloaded on the first run.

```
./mvnw package
java -jar target/kv-speicher.jar daten put name Ada
java -jar target/kv-speicher.jar daten get name
java -jar target/kv-speicher.jar messung bench
```

---

Mehmet Emir Zeyrek. Developed with AI assistance.
