package io.costguard.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class TokenEstimatorTest {

    @Test
    void cjkCostsAboutOneTokenPerCharacter() {
        assertThat(TokenEstimator.estimate("你好，世界")).isEqualTo(5);
    }

    @Test
    void latinTextCostsAboutOneTokenPerFourCharacters() {
        assertThat(TokenEstimator.estimate("hello world! this is a prompt")).isEqualTo(8);
    }

    @Test
    void addsPerMessageFramingOverhead() {
        long tokens = TokenEstimator.estimateMessages(List.of(
                new ChatMessage("system", "You are a helpful assistant."),
                new ChatMessage("user", "Explain SSE.")));

        // priming 3 + system(4+1+7) + user(4+1+3) = 23
        assertThat(tokens).isEqualTo(23);
    }

    @Test
    void emptyInputStillCostsTheReplyPriming() {
        assertThat(TokenEstimator.estimateMessages(List.of())).isEqualTo(3);
        assertThat(TokenEstimator.estimate("")).isZero();
    }
}
