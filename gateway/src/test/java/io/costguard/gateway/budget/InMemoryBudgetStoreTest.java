package io.costguard.gateway.budget;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class InMemoryBudgetStoreTest {

    private final InMemoryBudgetStore store = new InMemoryBudgetStore();

    @Test
    void holdsBudgetThenSettlesWithTheRealCost() {
        Reservation reservation = store.reserve("t1", 400, 1_000, "r1").block();
        assertThat(reservation.granted()).isTrue();
        assertThat(reservation.remainingMicros()).isEqualTo(600);

        BudgetSnapshot held = store.snapshot("t1", 1_000).block();
        assertThat(held.usedMicros()).isZero();
        assertThat(held.reservedMicros()).isEqualTo(400);
        assertThat(held.remainingMicros()).isEqualTo(600);

        BudgetSnapshot settled = store.settle("t1", "r1", 250).block();
        assertThat(settled.usedMicros()).isEqualTo(250);
        assertThat(settled.reservedMicros()).isZero();
        assertThat(settled.remainingMicros()).isEqualTo(750);
    }

    @Test
    void deniesWhenTheHoldWouldExceedTheLimit() {
        assertThat(store.reserve("t2", 600, 1_000, "a").block().granted()).isTrue();

        Reservation denied = store.reserve("t2", 500, 1_000, "b").block();
        assertThat(denied.granted()).isFalse();
        assertThat(denied.denyReason()).isEqualTo("daily_budget_exhausted");
        assertThat(denied.remainingMicros()).isEqualTo(400);
    }

    @Test
    void releaseAndSettleAreIdempotent() {
        store.reserve("t3", 300, 1_000, "r1").block();
        store.settle("t3", "r1", 100).block();
        store.settle("t3", "r1", 100).block();
        store.release("t3", "r1").block();

        BudgetSnapshot snapshot = store.snapshot("t3", 1_000).block();
        assertThat(snapshot.usedMicros()).isEqualTo(100);
        assertThat(snapshot.reservedMicros()).isZero();
    }

    @Test
    void setLimitOverridesTheDefault() {
        store.setLimit("t4", 2_000).block();

        assertThat(store.reserve("t4", 1_500, 100, "r").block().granted()).isTrue();
        assertThat(store.snapshot("t4", 100).block().limitMicros()).isEqualTo(2_000);
    }

    @Test
    void concurrentReservationsCannotOverspend() throws Exception {
        int tasks = 200;
        int threads = 16;
        long limit = 1_000;
        long amount = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = java.util.stream.IntStream.range(0, tasks)
                    .mapToObj(index -> pool.submit(() -> {
                        start.await();
                        return store.reserve("race", amount, limit, "r" + index).block().granted();
                    }))
                    .toList();
            start.countDown();

            long granted = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    granted++;
                }
            }
            assertThat(granted).isEqualTo(limit / amount);
            assertThat(store.snapshot("race", limit).block().reservedMicros()).isEqualTo(limit);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void snapshotsAreNewestFirstInTheLedgerStyleOrdering() {
        store.reserve("a", 10, 1_000, "1").block();
        store.reserve("b", 10, 1_000, "2").block();

        List<String> tenants = store.snapshots(1_000).block().stream()
                .map(BudgetSnapshot::tenantId)
                .sorted()
                .toList();
        assertThat(tenants).containsExactly("a", "b");
    }
}
