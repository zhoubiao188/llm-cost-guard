package io.costguard.gateway.cost;

import io.costguard.core.ModelPrice;

/**
 * Pre-flight estimate. {@code reserveMicros} is what the gateway holds before
 * calling the upstream, never what the request is ultimately charged.
 */
public record CostEstimate(
        String model,
        long promptTokens,
        int reservedOutputTokens,
        long reserveMicros,
        ModelPrice price,
        boolean knownModel) {
}
