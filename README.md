# KV-Speicher

Eine kleine Datenbank-Engine in Java, von Grund auf geschrieben und ohne fremde Bibliotheken. Sie speichert Schlüssel und Werte auf der Festplatte und verliert auch dann nichts, wenn das Programm mitten im Schreiben abstürzt. Der Aufbau (Log-Structured Merge Tree) ist derselbe, den auch RocksDB und Cassandra verwenden.

![Weg eines Schreibvorgangs und gemessene Geschwindigkeit](bilder/ueberblick.png)

Das Projekt zeigt, was in einer Datenbank passiert, nachdem man `INSERT` geschrieben hat.

```java
try (KvStore store = KvStore.open(Path.of("daten"))) {
    store.put(key, value);
    Optional<byte[]> result = store.get(key);
    store.scan(from, to, (k, v) -> ...);
}
```

## So funktioniert es

```mermaid
flowchart LR
  W[put / delete] --> L[Protokoll auf der Festplatte]
  L --> M[Sortierte Einträge im Speicher]
  M -- wenn voll --> T1[Neue Tabelle]
  T1 --> C[Zusammenführen]
  T2[Ältere Tabellen] --> C
  C --> T3[Eine Tabelle ohne Altlasten]
  G[get] --> M
  G --> F[Bloom-Filter] --> T1
```

1. Jede Änderung kommt zuerst in ein Protokoll. Erst wenn sie wirklich auf der Festplatte liegt, gilt sie als gespeichert.
2. Ist das Protokoll groß genug, werden die Einträge sortiert als Tabelle geschrieben. Eine Tabelle wird danach nie mehr verändert.
3. Bei zu vielen Tabellen werden alle zu einer zusammengeführt. Überschriebene und gelöschte Werte fallen dabei weg.
4. Beim Lesen sagt ein Bloom-Filter, in welchen Tabellen ein Schlüssel sicher nicht steht. Pro Tabelle wird höchstens ein Block gelesen.

## Entscheidungen

**Gemeinsam auf die Festplatte warten.** Das Warten auf die Festplatte ist der teuerste Schritt. Schreiben mehrere Threads gleichzeitig, erledigt einer das Warten für alle (Group Commit). Mit 64 Threads sind so rund 30-mal mehr Schreibvorgänge pro Sekunde möglich als mit einem.

**Mehrere Dateien auf einmal wechseln.** Welche Dateien gültig sind, steht in einem Verzeichnis (`MANIFEST`), das in einem Schritt ersetzt wird. Nach einem Absturz gilt entweder der alte oder der neue Stand, nie eine Mischung.

**Schäden melden statt raten.** Jeder Block hat eine Prüfsumme. Ein unvollständiger letzter Eintrag im Protokoll ist nach einem Absturz normal und wird verworfen, denn er wurde nie bestätigt. Ein Schaden mitten in den Daten führt zu einem Fehler.

**Nach einem Schreibfehler ist Schluss.** Schlägt das Schreiben auf die Festplatte fehl, nimmt der Speicher nichts mehr an, bis er neu geöffnet wird. Ein zweiter Versuch könnte sonst Daten bestätigen, die schon verloren sind.

## Tests

- Zufällige Folgen von Schreiben, Löschen, Lesen und Neustarten laufen gleichzeitig gegen den Speicher und eine `TreeMap`. Beide müssen immer übereinstimmen.
- Beim Schreiben und Zusammenführen der Tabellen wird an jedem Zwischenschritt einmal ein Absturz ausgelöst. Danach muss alles Bestätigte noch da sein.
- Das Protokoll wird an jeder möglichen Stelle abgeschnitten.
- In einer Tabelle wird jedes Byte einmal verändert. Jede Änderung muss auffallen.
- Ein echter Prozess wird beim Schreiben hart beendet.

## Messwerte

Gemessen mit `bench` auf einem Windows-Rechner, Werte von 100 Byte, jede Änderung einzeln abgesichert. Die Daten passen in den Arbeitsspeicher, die Lesewerte zeigen also nicht die Festplatte.

| Vorgang | pro Sekunde |
|---|---|
| Schreiben, 1 Thread | 440 |
| Schreiben, 64 Threads | 13.700 |
| Lesen, 1 Thread | 172.000 |
| Lesen, 8 Threads | 128.000 |
| Fehlenden Schlüssel suchen | 2.350.000 |

Lesen wird mit mehreren Threads nicht schneller. Der nächste Schritt wäre ein eigener Zwischenspeicher für Blöcke.

## Grenzen

- Das Zusammenführen läuft nicht im Hintergrund. Währenddessen warten andere Zugriffe.
- Es gibt keine Transaktionen über mehrere Schlüssel.
- Während eines `scan` kann niemand schreiben.
- Ein Lernprojekt, kein Ersatz für eine erprobte Datenbank.

## Starten

Benötigt Java 21. Maven wird beim ersten Aufruf geladen.

```
./mvnw package
java -jar target/kv-speicher.jar daten put name Ada
java -jar target/kv-speicher.jar daten get name
java -jar target/kv-speicher.jar messung bench
```

---

Mehmet Emir Zeyrek. Entwickelt mit Unterstützung von KI.
