package io.costguard.gateway.budget;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Point-in-time view of one tenant's daily budget.
 *
 * <p>{@code used + reserved} is the amount that cannot be spent by new requests.
 */
public record BudgetSnapshot(
        String tenantId,
        LocalDate day,
        long limitMicros,
        long usedMicros,
        long reservedMicros,
        long requestCount,
        boolean sharedAcrossInstances,
        Instant updatedAt) {

    public long remainingMicros() {
        return Math.max(0, limitMicros - usedMicros - reservedMicros);
    }

    public double utilization() {
        return limitMicros <= 0 ? 1.0 : Math.min(1.0, (usedMicros + reservedMicros) / (double) limitMicros);
    }
}
