package io.costguard.gateway.budget;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

/**
 * Single-instance budget store.
 *
 * <p>All mutations of one tenant go through the same {@link Account} monitor, so
 * the check-and-reserve step is atomic. This is the default so the project runs
 * without any external dependency; use {@link RedisBudgetStore} when the gateway
 * runs with more than one replica.
 */
public class InMemoryBudgetStore implements BudgetStore {

    private final ConcurrentHashMap<String, Account> accounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> limits = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryBudgetStore() {
        this(Clock.systemUTC());
    }

    public InMemoryBudgetStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Mono<Reservation> reserve(String tenantId, long amountMicros, long limitMicros, String reservationId) {
        return Mono.fromSupplier(() -> account(tenantId, limitMicros).reserve(amountMicros, reservationId));
    }

    @Override
    public Mono<BudgetSnapshot> settle(String tenantId, String reservationId, long actualMicros) {
        return Mono.fromSupplier(() -> account(tenantId, 0).settle(reservationId, actualMicros));
    }

    @Override
    public Mono<BudgetSnapshot> release(String tenantId, String reservationId) {
        return Mono.fromSupplier(() -> account(tenantId, 0).release(reservationId));
    }

    @Override
    public Mono<BudgetSnapshot> snapshot(String tenantId, long limitMicros) {
        return Mono.fromSupplier(() -> account(tenantId, limitMicros).snapshot());
    }

    @Override
    public Mono<List<BudgetSnapshot>> snapshots(long defaultLimitMicros) {
        return Mono.fromSupplier(() -> {
            List<BudgetSnapshot> result = new ArrayList<>();
            for (Map.Entry<String, Account> entry : accounts.entrySet()) {
                Account account = entry.getValue();
                synchronized (account) {
                    account.rollover();
                    result.add(account.snapshot());
                }
            }
            return result;
        });
    }

    @Override
    public Mono<BudgetSnapshot> setLimit(String tenantId, long limitMicros) {
        return Mono.fromSupplier(() -> {
            limits.put(tenantId, limitMicros);
            Account account = account(tenantId, limitMicros);
            synchronized (account) {
                account.rollover();
                account.limitMicros = limitMicros;
                return account.snapshot();
            }
        });
    }

    private Account account(String tenantId, long limitMicros) {
        return accounts.computeIfAbsent(tenantId,
                t -> new Account(t, limits.getOrDefault(t, limitMicros), LocalDate.now(clock.withZone(ZoneOffset.UTC))));
    }

    private final class Account {
        private final String tenantId;
        private LocalDate day;
        private long limitMicros;
        private long usedMicros;
        private long reservedMicros;
        private long requestCount;
        private final Map<String, Long> holds = new HashMap<>();

        private Account(String tenantId, long limitMicros, LocalDate day) {
            this.tenantId = tenantId;
            this.limitMicros = limitMicros;
            this.day = day;
        }

        private void rollover() {
            LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
            if (!today.equals(day)) {
                day = today;
                usedMicros = 0;
                reservedMicros = 0;
                requestCount = 0;
                holds.clear();
            }
        }

        private synchronized Reservation reserve(long amountMicros, String reservationId) {
            rollover();
            long remaining = Math.max(0, limitMicros - usedMicros - reservedMicros);
            if (amountMicros > limitMicros) {
                return Reservation.denied(reservationId, tenantId, remaining, "request_reservation_exceeds_daily_limit");
            }
            if (usedMicros + reservedMicros + amountMicros > limitMicros) {
                return Reservation.denied(reservationId, tenantId, remaining, "daily_budget_exhausted");
            }
            reservedMicros += amountMicros;
            requestCount++;
            holds.put(reservationId, amountMicros);
            return Reservation.granted(reservationId, tenantId, amountMicros,
                    Math.max(0, limitMicros - usedMicros - reservedMicros));
        }

        private synchronized BudgetSnapshot settle(String reservationId, long actualMicros) {
            rollover();
            Long hold = holds.remove(reservationId);
            if (hold == null) {
                return snapshot();
            }
            reservedMicros = Math.max(0, reservedMicros - hold);
            usedMicros += Math.max(0, actualMicros);
            return snapshot();
        }

        private synchronized BudgetSnapshot release(String reservationId) {
            rollover();
            Long hold = holds.remove(reservationId);
            if (hold != null) {
                reservedMicros = Math.max(0, reservedMicros - hold);
            }
            return snapshot();
        }

        private synchronized BudgetSnapshot snapshot() {
            return new BudgetSnapshot(tenantId, day, limitMicros, usedMicros, reservedMicros,
                    requestCount, false, Instant.now(clock));
        }
    }
}
