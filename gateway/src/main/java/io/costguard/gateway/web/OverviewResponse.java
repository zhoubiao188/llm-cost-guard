package io.costguard.gateway.web;

import io.costguard.core.LedgerEntry;
import io.costguard.core.ModelPrice;
import io.costguard.gateway.budget.BudgetSnapshot;
import io.costguard.gateway.ledger.LedgerStats;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record OverviewResponse(
        Instant generatedAt,
        LedgerStats totals,
        List<BudgetSnapshot> budgets,
        List<LedgerEntry> recent,
        List<PriceView> prices,
        Settings settings) {

    public record PriceView(
            String model,
            BigDecimal inputPerMillion,
            BigDecimal outputPerMillion,
            BigDecimal cachedInputPerMillion) {

        public static PriceView from(ModelPrice price) {
            return new PriceView(price.model(), price.inputPerMillion(), price.outputPerMillion(),
                    price.cachedInputPerMillion());
        }
    }

    public record Settings(
            String store,
            boolean sharedAcrossInstances,
            String defaultTenant,
            BigDecimal defaultDailyBudgetUsd,
            BigDecimal perRequestMaxUsd,
            int reserveOutputTokens,
            int maxReserveOutputTokens,
            List<String> meteredPaths) {
    }
}
