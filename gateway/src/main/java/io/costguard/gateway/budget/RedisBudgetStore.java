package io.costguard.gateway.budget;

import io.costguard.gateway.config.CostGuardProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import reactor.core.publisher.Mono;

/**
 * Multi-instance budget store backed by Redis.
 *
 * <p>Check-and-reserve runs as a single Lua script, so two gateway replicas can
 * never both spend the last cent of a tenant's budget. Keys expire after the
 * reservation TTL; the date in the key provides the daily rollover.
 */
public class RedisBudgetStore implements BudgetStore {

    private static final String RESERVE_LUA = """
            local key = KEYS[1]
            local reservationKey = KEYS[2]
            local tenantsKey = KEYS[3]
            local limit = tonumber(ARGV[1])
            local amount = tonumber(ARGV[2])
            local ttl = tonumber(ARGV[3])

            redis.call('HSETNX', key, 'limit', limit)
            local storedLimit = tonumber(redis.call('HGET', key, 'limit'))
            local used = tonumber(redis.call('HGET', key, 'used') or '0')
            local reserved = tonumber(redis.call('HGET', key, 'reserved') or '0')

            if used + reserved + amount > storedLimit then
              return '0:' .. storedLimit .. ':' .. used .. ':' .. reserved
            end

            redis.call('HINCRBY', key, 'reserved', amount)
            redis.call('HINCRBY', key, 'requests', 1)
            redis.call('HSET', reservationKey, 'amount', amount, 'tenant', ARGV[4])
            redis.call('EXPIRE', key, ttl)
            redis.call('EXPIRE', reservationKey, ttl)
            redis.call('SADD', tenantsKey, ARGV[4])
            redis.call('EXPIRE', tenantsKey, ttl)
            return '1:' .. storedLimit .. ':' .. used .. ':' .. (reserved + amount)
            """;

    private static final String SETTLE_LUA = """
            local hold = redis.call('HGET', KEYS[2], 'amount')
            if not hold then
              return '0'
            end
            redis.call('HINCRBY', KEYS[1], 'reserved', -tonumber(hold))
            redis.call('HINCRBY', KEYS[1], 'used', tonumber(ARGV[1]))
            redis.call('DEL', KEYS[2])
            return '1'
            """;

    private static final String RELEASE_LUA = """
            local hold = redis.call('HGET', KEYS[2], 'amount')
            if not hold then
              return '0'
            end
            redis.call('HINCRBY', KEYS[1], 'reserved', -tonumber(hold))
            redis.call('DEL', KEYS[2])
            return '1'
            """;

    private static final DefaultRedisScript<String> RESERVE_SCRIPT =
            new DefaultRedisScript<>(RESERVE_LUA, String.class);
    private static final DefaultRedisScript<String> SETTLE_SCRIPT =
            new DefaultRedisScript<>(SETTLE_LUA, String.class);
    private static final DefaultRedisScript<String> RELEASE_SCRIPT =
            new DefaultRedisScript<>(RELEASE_LUA, String.class);

    private final ReactiveStringRedisTemplate redis;
    private final CostGuardProperties properties;
    private final Clock clock;

    public RedisBudgetStore(ReactiveStringRedisTemplate redis, CostGuardProperties properties) {
        this(redis, properties, Clock.systemUTC());
    }

    public RedisBudgetStore(ReactiveStringRedisTemplate redis, CostGuardProperties properties, Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public Mono<Reservation> reserve(String tenantId, long amountMicros, long limitMicros, String reservationId) {
        List<String> keys = List.of(budgetKey(tenantId), reservationKey(reservationId), tenantsKey());
        List<String> args = List.of(
                Long.toString(limitMicros),
                Long.toString(amountMicros),
                Long.toString(properties.getReservationTtlSeconds()),
                tenantId);

        return redis.execute(RESERVE_SCRIPT, keys, args)
                .next()
                .map(raw -> parseReservation(raw, tenantId, reservationId, amountMicros));
    }

    @Override
    public Mono<BudgetSnapshot> settle(String tenantId, String reservationId, long actualMicros) {
        List<String> keys = List.of(budgetKey(tenantId), reservationKey(reservationId));
        return redis.execute(SETTLE_SCRIPT, keys, List.of(Long.toString(Math.max(0, actualMicros))))
                .next()
                .then(snapshot(tenantId, 0));
    }

    @Override
    public Mono<BudgetSnapshot> release(String tenantId, String reservationId) {
        List<String> keys = List.of(budgetKey(tenantId), reservationKey(reservationId));
        return redis.execute(RELEASE_SCRIPT, keys, List.of())
                .next()
                .then(snapshot(tenantId, 0));
    }

    @Override
    public Mono<BudgetSnapshot> snapshot(String tenantId, long limitMicros) {
        String key = budgetKey(tenantId);
        return redis.<String, String>opsForHash()
                .entries(key)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(values -> toSnapshot(tenantId, values, limitMicros));
    }

    @Override
    public Mono<List<BudgetSnapshot>> snapshots(long defaultLimitMicros) {
        return redis.opsForSet()
                .members(tenantsKey())
                .flatMap(tenant -> snapshot(tenant, defaultLimitMicros))
                .collectList()
                .map(list -> {
                    List<BudgetSnapshot> sorted = new ArrayList<>(list);
                    sorted.sort((a, b) -> a.tenantId().compareTo(b.tenantId()));
                    return sorted;
                });
    }

    @Override
    public Mono<BudgetSnapshot> setLimit(String tenantId, long limitMicros) {
        String key = budgetKey(tenantId);
        return redis.opsForHash().put(key, "limit", Long.toString(limitMicros))
                .then(redis.opsForSet().add(tenantsKey(), tenantId))
                .then(redis.expire(key, java.time.Duration.ofSeconds(properties.getReservationTtlSeconds())))
                .then(snapshot(tenantId, limitMicros));
    }

    @Override
    public boolean sharedAcrossInstances() {
        return true;
    }

    private Reservation parseReservation(String raw, String tenantId, String reservationId, long amountMicros) {
        String[] parts = raw.split(":");
        if (parts.length != 4) {
            return Reservation.denied(reservationId, tenantId, 0, "budget_store_invalid_response");
        }
        boolean granted = "1".equals(parts[0]);
        long limit = Long.parseLong(parts[1]);
        long used = Long.parseLong(parts[2]);
        long reserved = Long.parseLong(parts[3]);
        long remaining = Math.max(0, limit - used - reserved);
        if (granted) {
            return Reservation.granted(reservationId, tenantId, amountMicros, remaining);
        }
        return Reservation.denied(reservationId, tenantId, remaining, "daily_budget_exhausted");
    }

    private BudgetSnapshot toSnapshot(String tenantId, Map<String, String> values, long fallbackLimit) {
        long limit = parse(values.get("limit"), fallbackLimit);
        long used = parse(values.get("used"), 0);
        long reserved = parse(values.get("reserved"), 0);
        long requests = parse(values.get("requests"), 0);
        return new BudgetSnapshot(tenantId, day(), limit, used, reserved, requests, true,
                Instant.now(clock));
    }

    private long parse(String value, long fallback) {
        return value == null ? fallback : Long.parseLong(value);
    }

    private String budgetKey(String tenantId) {
        return properties.getKeyPrefix() + "budget:" + tenantId + ":" + day();
    }

    private String reservationKey(String reservationId) {
        return properties.getKeyPrefix() + "reservation:" + reservationId;
    }

    private String tenantsKey() {
        return properties.getKeyPrefix() + "tenants";
    }

    private LocalDate day() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC));
    }
}
