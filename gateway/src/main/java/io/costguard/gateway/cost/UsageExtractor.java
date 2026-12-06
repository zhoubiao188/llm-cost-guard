package io.costguard.gateway.cost;

import com.fasterxml.jackson.databind.JsonNode;
import io.costguard.core.Usage;
import java.util.Optional;

/** Extracts usage and text from OpenAI-compatible JSON payloads. */
public final class UsageExtractor {

    private UsageExtractor() {
    }

    public static Optional<Usage> extract(JsonNode root) {
        if (root == null) {
            return Optional.empty();
        }
        JsonNode usage = root.path("usage");
        if (!usage.isObject()) {
            return Optional.empty();
        }
        boolean present = usage.has("prompt_tokens") || usage.has("completion_tokens")
                || usage.has("input_tokens") || usage.has("output_tokens");
        if (!present) {
            return Optional.empty();
        }
        long input = firstNumber(usage, "prompt_tokens", "input_tokens");
        long output = firstNumber(usage, "completion_tokens", "output_tokens");
        long cached = usage.path("prompt_tokens_details").path("cached_tokens").asLong(0);
        if (cached == 0) {
            cached = usage.path("cache_read_input_tokens").asLong(0);
        }
        return Optional.of(new Usage(Math.max(0, input), Math.max(0, output), Math.max(0, cached), false));
    }

    /** Full assistant message text, used when a provider omits the usage block. */
    public static String extractMessageText(JsonNode root) {
        if (root == null) {
            return "";
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return "";
        }
        return textOf(choices.get(0).path("message").path("content"));
    }

    /** One streamed delta. */
    public static String extractDeltaText(JsonNode root) {
        if (root == null) {
            return "";
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return "";
        }
        return textOf(choices.get(0).path("delta").path("content"));
    }

    private static String textOf(JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        if (content.isArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode part : content) {
                if (part.path("text").isTextual()) {
                    text.append(part.path("text").asText());
                }
            }
            return text.toString();
        }
        return "";
    }

    private static long firstNumber(JsonNode node, String... fields) {
        for (String field : fields) {
            if (node.path(field).isNumber()) {
                return node.path(field).asLong();
            }
        }
        return 0;
    }
}
