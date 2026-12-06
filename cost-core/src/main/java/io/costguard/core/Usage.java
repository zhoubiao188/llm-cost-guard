package io.costguard.core;

/**
 * Token usage of a single model call.
 *
 * @param inputTokens       prompt tokens reported by the provider (or estimated)
 * @param outputTokens      completion tokens reported by the provider (or estimated)
 * @param cachedInputTokens prompt tokens served from the provider prompt cache
 * @param estimated         true when the numbers come from our tokenizer fallback
 */
public record Usage(long inputTokens, long outputTokens, long cachedInputTokens, boolean estimated) {

    public Usage {
        if (inputTokens < 0 || outputTokens < 0 || cachedInputTokens < 0) {
            throw new IllegalArgumentException("token counts must not be negative");
        }
    }

    public static Usage of(long inputTokens, long outputTokens) {
        return new Usage(inputTokens, outputTokens, 0, false);
    }

    public long totalTokens() {
        return inputTokens + outputTokens;
    }
}
