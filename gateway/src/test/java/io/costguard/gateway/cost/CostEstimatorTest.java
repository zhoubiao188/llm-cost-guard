package io.costguard.gateway.cost;

import static org.assertj.core.api.Assertions.assertThat;

import io.costguard.core.ChatMessage;
import io.costguard.gateway.config.CostGuardProperties;
import java.util.List;
import org.junit.jupiter.api.Test;

class CostEstimatorTest {

    private final CostGuardProperties properties = new CostGuardProperties();
    private final CostEstimator estimator = new CostEstimator(properties);

    @Test
    void reservesTheRequestedOutputTokensAtTheModelPrice() {
        CostEstimate estimate = estimator.estimate(new ChatRequest(
                "gpt-4o", false, null, List.of(new ChatMessage("user", "hello"))));

        // prompt: priming 3 + framing 4 + role 1 + ceil(5 * 0.25) = 10 tokens
        assertThat(estimate.promptTokens()).isEqualTo(10);
        assertThat(estimate.reservedOutputTokens()).isEqualTo(1024);
        assertThat(estimate.reserveMicros()).isEqualTo(25 + 10_240);
        assertThat(estimate.knownModel()).isTrue();
    }

    @Test
    void capsReservedOutputTokens() {
        CostEstimate estimate = estimator.estimate(new ChatRequest(
                "gpt-4o", false, 100_000, List.of(new ChatMessage("user", "hello"))));

        assertThat(estimate.reservedOutputTokens()).isEqualTo(properties.getMaxReserveOutputTokens());
    }

    @Test
    void unknownModelsUseTheConservativeFallbackPrice() {
        CostEstimate estimate = estimator.estimate(new ChatRequest(
                "gpt-4o-typo", false, 100, List.of(new ChatMessage("user", "hello"))));

        assertThat(estimate.knownModel()).isFalse();
        assertThat(estimate.price().inputPerMillion()).isEqualByComparingTo("5.00");
        assertThat(estimate.price().outputPerMillion()).isEqualByComparingTo("20.00");
    }
}
