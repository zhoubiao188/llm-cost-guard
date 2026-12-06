package io.costguard.gateway.cost;

import io.costguard.core.PriceCatalog;
import io.costguard.core.TokenEstimator;
import io.costguard.core.Usage;
import io.costguard.gateway.config.CostGuardProperties;
import org.springframework.stereotype.Component;

@Component
public class CostEstimator {

    private final CostGuardProperties properties;
    private final PriceCatalog catalog;

    public CostEstimator(CostGuardProperties properties) {
        this.properties = properties;
        this.catalog = properties.buildCatalog();
    }

    public CostEstimate estimate(ChatRequest request) {
        var price = catalog.priceFor(request.model());
        long promptTokens = TokenEstimator.estimateMessages(request.safeMessages());

        int requested = request.maxTokens() == null || request.maxTokens() <= 0
                ? properties.getReserveOutputTokens()
                : request.maxTokens();
        int reservedOutput = Math.min(requested, properties.getMaxReserveOutputTokens());

        long reserveMicros = price.costMicros(new Usage(promptTokens, reservedOutput, 0, true));
        return new CostEstimate(request.model(), promptTokens, reservedOutput, reserveMicros,
                price, catalog.isKnown(request.model()));
    }

    public PriceCatalog catalog() {
        return catalog;
    }
}
