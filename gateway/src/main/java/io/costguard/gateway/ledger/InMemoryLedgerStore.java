package io.costguard.gateway.ledger;

import io.costguard.core.LedgerEntry;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded in-memory ledger for the demo dashboard.
 *
 * <p>Production deployments should write the same {@link LedgerEntry} to a
 * durable store (Kafka / ClickHouse / PostgreSQL); the interface is intentionally
 * tiny so that swap stays local.
 */
public class InMemoryLedgerStore implements LedgerStore {

    private final int capacity;
    private final Deque<LedgerEntry> entries = new ConcurrentLinkedDeque<>();
    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong settled = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong costMicros = new AtomicLong();
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();

    public InMemoryLedgerStore(int capacity) {
        this.capacity = capacity;
    }

    @Override
    public void add(LedgerEntry entry) {
        entries.addFirst(entry);
        while (entries.size() > capacity) {
            entries.pollLast();
        }
        requests.incrementAndGet();
        if (entry.status() == LedgerEntry.Status.SETTLED) {
            settled.incrementAndGet();
        } else {
            failed.incrementAndGet();
        }
        costMicros.addAndGet(entry.costMicros());
        inputTokens.addAndGet(entry.inputTokens());
        outputTokens.addAndGet(entry.outputTokens());
    }

    @Override
    public List<LedgerEntry> recent(int limit) {
        List<LedgerEntry> result = new ArrayList<>(Math.min(limit, entries.size()));
        for (LedgerEntry entry : entries) {
            if (result.size() >= limit) {
                break;
            }
            result.add(entry);
        }
        return result;
    }

    @Override
    public LedgerStats stats() {
        return new LedgerStats(requests.get(), settled.get(), failed.get(), costMicros.get(),
                inputTokens.get(), outputTokens.get());
    }

    @Override
    public void clear() {
        entries.clear();
        requests.set(0);
        settled.set(0);
        failed.set(0);
        costMicros.set(0);
        inputTokens.set(0);
        outputTokens.set(0);
    }
}
