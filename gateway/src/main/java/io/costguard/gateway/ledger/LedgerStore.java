package io.costguard.gateway.ledger;

import io.costguard.core.LedgerEntry;
import java.util.List;

public interface LedgerStore {

    void add(LedgerEntry entry);

    /** Newest first. */
    List<LedgerEntry> recent(int limit);

    LedgerStats stats();

    void clear();
}
