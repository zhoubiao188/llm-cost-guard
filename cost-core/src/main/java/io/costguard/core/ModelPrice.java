package io.costguard.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Price of a model, expressed in USD per one million tokens.
 *
 * <p>Keeping prices "per million" makes the cost arithmetic exact in micro-USD:
 * {@code costMicros = tokens * pricePerMillion}, because
 * {@code tokens / 1_000_000 * price * 1_000_000 = tokens * price}.
 */
public record ModelPrice(
        String model,
        BigDecimal inputPerMillion,
        BigDecimal outputPerMillion,
        BigDecimal cachedInputPerMillion) {

    public ModelPrice {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(inputPerMillion, "inputPerMillion");
        Objects.requireNonNull(outputPerMillion, "outputPerMillion");
        Objects.requireNonNull(cachedInputPerMillion, "cachedInputPerMillion");
        if (inputPerMillion.signum() < 0 || outputPerMillion.signum() < 0 || cachedInputPerMillion.signum() < 0) {
            throw new IllegalArgumentException("price must not be negative: " + model);
        }
    }

    public static ModelPrice of(String model, String input, String output) {
        return of(model, input, output, "0");
    }

    public static ModelPrice of(String model, String input, String output, String cachedInput) {
        return new ModelPrice(model, new BigDecimal(input), new BigDecimal(output), new BigDecimal(cachedInput));
    }

    /**
     * Exact cost in micro-USD (1 USD = 1_000_000 micro-USD).
     *
     * <p>Cached prompt tokens are billed at the cached-input price; the remaining
     * prompt tokens are billed at the normal input price.
     */
    public long costMicros(Usage usage) {
        long cached = Math.min(usage.cachedInputTokens(), usage.inputTokens());
        long uncached = usage.inputTokens() - cached;
        BigDecimal cost = inputPerMillion.multiply(BigDecimal.valueOf(uncached))
                .add(outputPerMillion.multiply(BigDecimal.valueOf(usage.outputTokens())))
                .add(cachedInputPerMillion.multiply(BigDecimal.valueOf(cached)));
        return cost.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }
}
