package io.costguard.gateway.cost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.costguard.core.TokenEstimator;
import io.costguard.core.Usage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Incremental SSE parser for usage accounting.
 *
 * <p>Data lines may be split across network buffers, so bytes are accumulated
 * until a full line is available. Lines are decoded only when complete, which
 * avoids corrupting a multi-byte UTF-8 character split across two chunks.
 */
public final class SseUsageCollector {

    private final ObjectMapper mapper;
    private final ByteArrayOutputStream carry = new ByteArrayOutputStream();
    private final StringBuilder output = new StringBuilder();
    private Usage reportedUsage;
    private boolean sawDone;

    public SseUsageCollector(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public void accept(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        carry.write(bytes, 0, bytes.length);
        byte[] buffered = carry.toByteArray();
        int start = 0;
        for (int index = 0; index < buffered.length; index++) {
            if (buffered[index] == '\n') {
                acceptLine(new String(buffered, start, index - start, StandardCharsets.UTF_8));
                start = index + 1;
            }
        }
        carry.reset();
        carry.write(buffered, start, buffered.length - start);
    }

    public void acceptLine(String line) {
        if (line == null) {
            return;
        }
        String trimmed = line.strip();
        if (!trimmed.startsWith("data:")) {
            return;
        }
        String data = trimmed.substring("data:".length()).strip();
        if (data.isEmpty()) {
            return;
        }
        if ("[DONE]".equals(data)) {
            sawDone = true;
            return;
        }
        try {
            JsonNode node = mapper.readTree(data);
            UsageExtractor.extract(node).ifPresent(usage -> reportedUsage = usage);
            output.append(UsageExtractor.extractDeltaText(node));
        } catch (Exception ignored) {
            // A malformed chunk must not break the client stream; fallback
            // estimation will still produce a conservative charge.
        }
    }

    /**
     * @param promptTokens provider-reported prompt tokens, or our pre-flight estimate
     */
    public Usage result(long promptTokens) {
        if (reportedUsage != null) {
            return reportedUsage;
        }
        long outputTokens = TokenEstimator.estimate(output.toString());
        return new Usage(promptTokens, outputTokens, 0, true);
    }

    public boolean sawDone() {
        return sawDone;
    }

    public int outputChars() {
        return output.length();
    }
}
