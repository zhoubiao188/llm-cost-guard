package io.costguard.gateway.cost;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.costguard.core.Usage;
import org.junit.jupiter.api.Test;

class UsageExtractorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void readsOpenAiStyleUsageIncludingCachedTokens() throws Exception {
        var json = mapper.readTree("""
                {"usage":{"prompt_tokens":120,"completion_tokens":80,
                "prompt_tokens_details":{"cached_tokens":20}}}
                """);

        assertThat(UsageExtractor.extract(json))
                .contains(new Usage(120, 80, 20, false));
    }

    @Test
    void readsAnthropicStyleUsage() throws Exception {
        var json = mapper.readTree("""
                {"usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":4}}
                """);

        assertThat(UsageExtractor.extract(json)).contains(new Usage(10, 5, 4, false));
    }

    @Test
    void returnsEmptyWhenUsageHasNoTokenFields() throws Exception {
        assertThat(UsageExtractor.extract(mapper.readTree("{\"usage\":{}}"))).isEmpty();
        assertThat(UsageExtractor.extract(mapper.readTree("{}"))).isEmpty();
    }

    @Test
    void readsTextDeltaAndMultimodalContentArrays() throws Exception {
        var delta = mapper.readTree("""
                {"choices":[{"delta":{"content":"hello"}}]}
                """);
        var array = mapper.readTree("""
                {"choices":[{"message":{"content":[{"type":"text","text":"a"},
                {"type":"text","text":"b"}]}}]}
                """);

        assertThat(UsageExtractor.extractDeltaText(delta)).isEqualTo("hello");
        assertThat(UsageExtractor.extractMessageText(array)).isEqualTo("ab");
    }
}
