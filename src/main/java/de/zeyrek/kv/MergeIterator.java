package de.zeyrek.kv;

import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/** Joins sorted sources into one. If a key occurs several times, only the newest entry is returned. */
final class MergeIterator implements Iterator<Entry> {

    private static final class Source {
        private final int age;
        private final Iterator<Entry> entries;
        private Entry head;

        private Source(int age, Iterator<Entry> entries) {
            this.age = age;
            this.entries = entries;
            this.head = entries.next();
        }
    }

    private final PriorityQueue<Source> queue = new PriorityQueue<>(
            Comparator.comparing((Source source) -> source.head.key(), Entry.KEY_ORDER)
                    .thenComparingInt(source -> source.age));

    /** The sources must be ordered from newest to oldest. */
    MergeIterator(List<Iterator<Entry>> newestFirst) {
        for (int age = 0; age < newestFirst.size(); age++) {
            if (newestFirst.get(age).hasNext()) {
                queue.add(new Source(age, newestFirst.get(age)));
            }
        }
    }

    @Override
    public boolean hasNext() {
        return !queue.isEmpty();
    }

    @Override
    public Entry next() {
        if (queue.isEmpty()) {
            throw new NoSuchElementException();
        }
        Entry result = takeHead();
        while (!queue.isEmpty() && Entry.KEY_ORDER.compare(queue.peek().head.key(), result.key()) == 0) {
            takeHead();
        }
        return result;
    }

    private Entry takeHead() {
        Source source = queue.poll();
        Entry head = source.head;
        if (source.entries.hasNext()) {
            source.head = source.entries.next();
            queue.add(source);
        }
        return head;
    }
}
