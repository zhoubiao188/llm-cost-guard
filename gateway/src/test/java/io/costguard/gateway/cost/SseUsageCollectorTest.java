package io.costguard.gateway.cost;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.costguard.core.Usage;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SseUsageCollectorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void reportsExactUsageFromTheFinalChunk() {
        SseUsageCollector collector = new SseUsageCollector(mapper);
        collector.accept(("""
                data: {"choices":[{"index":0,"delta":{"content":"hello"},"finish_reason":null}]}

                data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":34,"total_tokens":46,"prompt_tokens_details":{"cached_tokens":2}}}

                data: [DONE]

                """).getBytes(StandardCharsets.UTF_8));

        assertThat(collector.result(1)).isEqualTo(new Usage(12, 34, 2, false));
        assertThat(collector.sawDone()).isTrue();
    }

    @Test
    void estimatesOutputWhenTheProviderOmitsUsage() {
        SseUsageCollector collector = new SseUsageCollector(mapper);
        collector.accept(("""
                data: {"choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}

                data: {"choices":[{"index":0,"delta":{"content":"世界"},"finish_reason":"stop"}]}

                data: [DONE]

                """).getBytes(StandardCharsets.UTF_8));

        assertThat(collector.result(7)).isEqualTo(new Usage(7, 4, 0, true));
        assertThat(collector.outputChars()).isEqualTo(4);
    }

    @Test
    void keepsMultiByteCharactersSplitAcrossNetworkChunks() {
        byte[] all = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好\"}}]}\n\n"
                .getBytes(StandardCharsets.UTF_8);
        int split = 0;
        while ((all[split] & 0xC0) != 0xC0) {
            split++;
        }
        // Split in the middle of the three-byte sequence that encodes 你.
        SseUsageCollector collector = new SseUsageCollector(mapper);
        collector.accept(java.util.Arrays.copyOfRange(all, 0, split + 1));
        collector.accept(java.util.Arrays.copyOfRange(all, split + 1, all.length));

        assertThat(collector.outputChars()).isEqualTo(2);
        assertThat(collector.result(0).outputTokens()).isEqualTo(2);
    }

    @Test
    void ignoresCommentsAndMalformedData() {
        SseUsageCollector collector = new SseUsageCollector(mapper);
        collector.accept((": keep-alive\n\ndata: not-json\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8));

        assertThat(collector.result(3)).isEqualTo(new Usage(3, 1, 0, true));
    }
}
