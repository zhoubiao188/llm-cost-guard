package io.costguard.gateway.web;

import io.costguard.core.MicroUsd;
import io.costguard.gateway.budget.BudgetSnapshot;
import io.costguard.gateway.budget.BudgetStore;
import io.costguard.gateway.config.CostGuardProperties;
import io.costguard.gateway.cost.CostEstimator;
import io.costguard.gateway.ledger.LedgerStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/admin")
public class AdminController {

    private final CostGuardProperties properties;
    private final BudgetStore budgetStore;
    private final LedgerStore ledgerStore;
    private final CostEstimator estimator;

    public AdminController(CostGuardProperties properties, BudgetStore budgetStore,
                           LedgerStore ledgerStore, CostEstimator estimator) {
        this.properties = properties;
        this.budgetStore = budgetStore;
        this.ledgerStore = ledgerStore;
        this.estimator = estimator;
    }

    @GetMapping("/overview")
    public Mono<OverviewResponse> overview(@RequestParam(defaultValue = "50") int ledgerLimit) {
        int limit = Math.max(1, Math.min(ledgerLimit, 500));
        long defaultLimit = properties.tenantDailyBudgetMicros(properties.getDefaultTenant());

        return budgetStore.snapshots(defaultLimit)
                .flatMap(existing -> mergeConfiguredTenants(existing))
                .map(budgets -> new OverviewResponse(
                        Instant.now(),
                        ledgerStore.stats(),
                        budgets,
                        ledgerStore.recent(limit),
                        prices(),
                        new OverviewResponse.Settings(
                                properties.getStore(),
                                budgetStore.sharedAcrossInstances(),
                                properties.getDefaultTenant(),
                                properties.getDefaultDailyBudgetUsd(),
                                properties.getPerRequestMaxUsd(),
                                properties.getReserveOutputTokens(),
                                properties.getMaxReserveOutputTokens(),
                                properties.getPaths())));
    }

    @GetMapping("/budgets")
    public Mono<List<BudgetSnapshot>> budgets() {
        return budgetStore.snapshots(properties.tenantDailyBudgetMicros(properties.getDefaultTenant()))
                .flatMap(this::mergeConfiguredTenants);
    }

    @PutMapping("/budgets/{tenantId}")
    public Mono<BudgetSnapshot> updateBudget(@PathVariable String tenantId,
                                             @RequestBody BudgetUpdate update) {
        if (update == null || update.dailyLimitUsd() == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "dailyLimitUsd is required"));
        }
        if (update.dailyLimitUsd().signum() < 0) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "dailyLimitUsd must be >= 0"));
        }
        return budgetStore.setLimit(tenantId, MicroUsd.parse(update.dailyLimitUsd()));
    }

    @PostMapping("/ledger/clear")
    public Mono<Map<String, Object>> clearLedger() {
        ledgerStore.clear();
        return Mono.just(Map.of("cleared", true));
    }

    private Mono<List<BudgetSnapshot>> mergeConfiguredTenants(List<BudgetSnapshot> existing) {
        Map<String, BudgetSnapshot> byTenant = new LinkedHashMap<>();
        existing.forEach(snapshot -> byTenant.put(snapshot.tenantId(), snapshot));

        Set<String> tenants = new TreeSet<>(properties.getTenants().keySet());
        tenants.add(properties.getDefaultTenant());
        tenants.addAll(byTenant.keySet());

        return Flux.fromIterable(tenants)
                .concatMap(tenant -> {
                    BudgetSnapshot snapshot = byTenant.get(tenant);
                    if (snapshot != null) {
                        return Mono.just(snapshot);
                    }
                    return budgetStore.snapshot(tenant, properties.tenantDailyBudgetMicros(tenant));
                })
                .collectList()
                .map(list -> {
                    List<BudgetSnapshot> sorted = new ArrayList<>(list);
                    sorted.sort(Comparator.comparing(BudgetSnapshot::tenantId));
                    return sorted;
                });
    }

    private List<OverviewResponse.PriceView> prices() {
        List<OverviewResponse.PriceView> prices = new ArrayList<>();
        estimator.catalog().asMap().values().stream()
                .sorted(Comparator.comparing(price -> price.model().toLowerCase()))
                .map(OverviewResponse.PriceView::from)
                .forEach(prices::add);
        prices.add(OverviewResponse.PriceView.from(estimator.catalog().fallback()));
        return prices;
    }

    public record BudgetUpdate(BigDecimal dailyLimitUsd) {
    }
}
