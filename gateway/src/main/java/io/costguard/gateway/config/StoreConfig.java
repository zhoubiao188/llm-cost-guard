package io.costguard.gateway.config;

import io.costguard.gateway.budget.BudgetStore;
import io.costguard.gateway.budget.InMemoryBudgetStore;
import io.costguard.gateway.budget.RedisBudgetStore;
import io.costguard.gateway.ledger.InMemoryLedgerStore;
import io.costguard.gateway.ledger.LedgerStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

@Configuration
public class StoreConfig {

    @Bean
    @ConditionalOnProperty(prefix = "costguard", name = "store", havingValue = "redis")
    public BudgetStore redisBudgetStore(ReactiveStringRedisTemplate redis, CostGuardProperties properties) {
        return new RedisBudgetStore(redis, properties);
    }

    @Bean
    @ConditionalOnProperty(prefix = "costguard", name = "store", havingValue = "memory", matchIfMissing = true)
    public BudgetStore inMemoryBudgetStore() {
        return new InMemoryBudgetStore();
    }

    @Bean
    public LedgerStore ledgerStore() {
        return new InMemoryLedgerStore(500);
    }
}
