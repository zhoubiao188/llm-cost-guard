package io.costguard.gateway.budget;

import static org.assertj.core.api.Assertions.assertThat;

import io.costguard.gateway.config.CostGuardProperties;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

/**
 * Requires a local Redis. Run with:
 * {@code REDIS_IT=true mvn -pl gateway test -Dtest=RedisBudgetStoreTest}
 */
@EnabledIfEnvironmentVariable(named = "REDIS_IT", matches = "true")
class RedisBudgetStoreTest {

    private static LettuceConnectionFactory factory;
    private static ReactiveStringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", 6379);
        factory.afterPropertiesSet();
        factory.start();
        redis = new ReactiveStringRedisTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    void reserveSettleAndReleaseShareStateAcrossTwoGatewayReplicas() {
        String prefix = "costguard-it:" + UUID.randomUUID() + ":";
        CostGuardProperties properties = new CostGuardProperties();
        properties.setKeyPrefix(prefix);
        RedisBudgetStore replicaA = new RedisBudgetStore(redis, properties);
        RedisBudgetStore replicaB = new RedisBudgetStore(redis, properties);
        String tenant = "redis-tenant";

        replicaA.setLimit(tenant, 1_000).block();

        assertThat(replicaA.reserve(tenant, 400, 1_000, "r1").block().granted()).isTrue();
        assertThat(replicaB.reserve(tenant, 700, 1_000, "r2").block().granted()).isFalse();

        BudgetSnapshot afterSettle = replicaB.settle(tenant, "r1", 250).block(Duration.ofSeconds(2));
        assertThat(afterSettle.usedMicros()).isEqualTo(250);
        assertThat(afterSettle.reservedMicros()).isZero();
        assertThat(afterSettle.sharedAcrossInstances()).isTrue();

        assertThat(replicaA.release(tenant, "r2").block().usedMicros()).isEqualTo(250);

        List<BudgetSnapshot> snapshots = replicaA.snapshots(1_000).block(Duration.ofSeconds(2));
        assertThat(snapshots).extracting(BudgetSnapshot::tenantId).contains(tenant);
    }

    @Test
    void twoReplicasCannotOverspendTheSameBudget() throws Exception {
        String prefix = "costguard-it:" + UUID.randomUUID() + ":";
        CostGuardProperties properties = new CostGuardProperties();
        properties.setKeyPrefix(prefix);
        RedisBudgetStore replicaA = new RedisBudgetStore(redis, properties);
        RedisBudgetStore replicaB = new RedisBudgetStore(redis, properties);
        String tenant = "race-tenant";
        replicaA.setLimit(tenant, 1_000).block();

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = java.util.stream.IntStream.range(0, 200)
                    .mapToObj(index -> pool.submit(() -> {
                        start.await();
                        RedisBudgetStore replica = index % 2 == 0 ? replicaA : replicaB;
                        return replica.reserve(tenant, 10, 1_000, "r" + index).block().granted();
                    }))
                    .toList();
            start.countDown();

            long granted = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    granted++;
                }
            }
            assertThat(granted).isEqualTo(100);
            BudgetSnapshot snapshot = replicaA.snapshot(tenant, 1_000).block(Duration.ofSeconds(2));
            assertThat(snapshot.reservedMicros()).isEqualTo(1_000);
        } finally {
            pool.shutdownNow();
        }
    }
}
