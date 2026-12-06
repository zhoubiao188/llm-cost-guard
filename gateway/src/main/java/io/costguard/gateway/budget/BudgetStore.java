package io.costguard.gateway.budget;

import java.util.List;
import reactor.core.publisher.Mono;

/**
 * Budget storage. Implementations must make {@link #reserve} atomic with respect
 * to concurrent callers for the same tenant, otherwise two requests can both
 * pass the "remaining budget" check and overspend.
 */
public interface BudgetStore {

    Mono<Reservation> reserve(String tenantId, long amountMicros, long limitMicros, String reservationId);

    /** Replaces the hold with the real cost. Must be idempotent. */
    Mono<BudgetSnapshot> settle(String tenantId, String reservationId, long actualMicros);

    /** Refunds the hold after a failed or aborted call. Must be idempotent. */
    Mono<BudgetSnapshot> release(String tenantId, String reservationId);

    Mono<BudgetSnapshot> snapshot(String tenantId, long limitMicros);

    Mono<List<BudgetSnapshot>> snapshots(long defaultLimitMicros);

    Mono<BudgetSnapshot> setLimit(String tenantId, long limitMicros);

    default boolean sharedAcrossInstances() {
        return false;
    }
}
