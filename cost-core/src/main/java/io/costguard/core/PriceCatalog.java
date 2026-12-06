package io.costguard.core;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Model price book.
 *
 * <p>An unknown model is never treated as free: it falls back to a deliberately
 * conservative "unknown" price so that a typo in a model name cannot silently
 * bypass budget enforcement.
 */
public final class PriceCatalog {

    public static final ModelPrice UNKNOWN_FALLBACK = ModelPrice.of("__unknown__", "5.00", "20.00", "2.50");

    private final Map<String, ModelPrice> prices;
    private final ModelPrice fallback;

    public PriceCatalog(Map<String, ModelPrice> prices) {
        this(prices, UNKNOWN_FALLBACK);
    }

    public PriceCatalog(Map<String, ModelPrice> prices, ModelPrice fallback) {
        Map<String, ModelPrice> normalized = new LinkedHashMap<>();
        prices.forEach((key, value) -> normalized.put(normalize(key), value));
        this.prices = Map.copyOf(normalized);
        this.fallback = fallback;
    }

    /** Default price book. Values are USD per 1M tokens and only used for the demo. */
    public static PriceCatalog defaults() {
        return new PriceCatalog(Map.of(
                "gpt-4o", ModelPrice.of("gpt-4o", "2.50", "10.00", "1.25"),
                "gpt-4o-mini", ModelPrice.of("gpt-4o-mini", "0.15", "0.60", "0.075"),
                "gpt-4.1", ModelPrice.of("gpt-4.1", "2.00", "8.00", "1.00"),
                "gpt-4.1-mini", ModelPrice.of("gpt-4.1-mini", "0.40", "1.60", "0.20"),
                "claude-sonnet-4", ModelPrice.of("claude-sonnet-4", "3.00", "15.00", "0.30"),
                "claude-haiku-4", ModelPrice.of("claude-haiku-4", "1.00", "5.00", "0.10"),
                "deepseek-chat", ModelPrice.of("deepseek-chat", "0.27", "1.10", "0.07"),
                "qwen-plus", ModelPrice.of("qwen-plus", "0.40", "1.20", "0.08"),
                "mock-gpt", ModelPrice.of("mock-gpt", "1.00", "2.00", "0.10")
        ));
    }

    public Optional<ModelPrice> find(String model) {
        if (model == null || model.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(prices.get(normalize(model)));
    }

    /** Returns the configured price or the conservative fallback for unknown models. */
    public ModelPrice priceFor(String model) {
        return find(model).orElse(fallback);
    }

    public boolean isKnown(String model) {
        return find(model).isPresent();
    }

    public ModelPrice fallback() {
        return fallback;
    }

    public Map<String, ModelPrice> asMap() {
        return prices;
    }

    private static String normalize(String model) {
        return model.trim().toLowerCase(Locale.ROOT);
    }
}
