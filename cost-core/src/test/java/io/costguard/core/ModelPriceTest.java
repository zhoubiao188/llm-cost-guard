package io.costguard.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class ModelPriceTest {

    private final ModelPrice gpt4o = ModelPrice.of("gpt-4o", "2.50", "10.00", "1.25");

    @Test
    void computesExactMicroUsdWithoutFloatingPointDrift() {
        long cost = gpt4o.costMicros(Usage.of(1_000, 500));

        // 1000 * 2.50 + 500 * 10.00 = 7500 micro-USD = $0.0075
        assertThat(cost).isEqualTo(7_500);
        assertThat(MicroUsd.format(cost)).isEqualTo("$0.0075");
    }

    @Test
    void appliesCachedInputDiscountOnlyToCachedTokens() {
        long cost = gpt4o.costMicros(new Usage(1_000, 500, 400, false));

        // 600 * 2.50 + 500 * 10.00 + 400 * 1.25 = 7000
        assertThat(cost).isEqualTo(7_000);
    }

    @Test
    void ignoresCachedTokensAboveTheReportedInputCount() {
        long cost = gpt4o.costMicros(new Usage(100, 0, 999, false));

        assertThat(cost).isEqualTo(125);
    }

    @Test
    void unknownModelIsPricedConservativelyInsteadOfFree() {
        PriceCatalog catalog = PriceCatalog.defaults();

        assertThat(catalog.isKnown("gpt-4o-mini")).isTrue();
        assertThat(catalog.isKnown("gpt-4o-minii")).isFalse();
        assertThat(catalog.priceFor("gpt-4o-minii").inputPerMillion())
                .isEqualByComparingTo(new BigDecimal("5.00"));
        assertThat(catalog.priceFor("gpt-4o-minii").outputPerMillion())
                .isEqualByComparingTo(new BigDecimal("20.00"));
    }

    @Test
    void modelNamesAreCaseInsensitive() {
        assertThat(PriceCatalog.defaults().isKnown("  GPT-4O  ")).isTrue();
    }
}
