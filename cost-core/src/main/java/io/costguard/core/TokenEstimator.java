package io.costguard.core;

import java.util.List;

/**
 * Dependency-free token estimator.
 *
 * <p>This is intentionally a heuristic, not a tokenizer: the gateway needs a
 * cheap upper-bound estimate *before* the request is sent. The exact number is
 * reconciled later from the provider's {@code usage} block. CJK characters cost
 * roughly one token per character in current BPE vocabularies, while Latin text
 * costs roughly one token per four characters.
 */
public final class TokenEstimator {

    /** OpenAI-style per-message framing overhead. */
    public static final int MESSAGE_OVERHEAD = 4;
    /** Chat roles are short and fixed; charge one token each, like real tokenizers do. */
    public static final int ROLE_TOKENS = 1;
    /** Assistant reply priming overhead. */
    public static final int REPLY_PRIMING = 3;

    private TokenEstimator() {
    }

    public static long estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double tokens = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HIRAGANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.KATAKANA
                    || Character.UnicodeScript.of(c) == Character.UnicodeScript.HANGUL) {
                tokens += 1.0;
            } else if (c <= 0x7F) {
                tokens += 0.25;
            } else {
                tokens += 0.5;
            }
        }
        return Math.max(1, (long) Math.ceil(tokens));
    }

    public static long estimateMessages(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return REPLY_PRIMING;
        }
        long tokens = REPLY_PRIMING;
        for (ChatMessage message : messages) {
            tokens += MESSAGE_OVERHEAD;
            tokens += ROLE_TOKENS;
            tokens += estimate(message.content());
        }
        return tokens;
    }
}
