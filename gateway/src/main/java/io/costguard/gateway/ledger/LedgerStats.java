package io.costguard.gateway.ledger;

import io.costguard.core.LedgerEntry;

/** Aggregated counters derived from settled model calls. */
public record LedgerStats(
        long requests,
        long settled,
        long failed,
        long costMicros,
        long inputTokens,
        long outputTokens) {

    public static LedgerStats empty() {
        return new LedgerStats(0, 0, 0, 0, 0, 0);
    }
}
