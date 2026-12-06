package io.costguard.core;

/** Minimal chat message used by the estimator and the mock upstream. */
public record ChatMessage(String role, String content) {

    public ChatMessage {
        role = role == null ? "user" : role;
        content = content == null ? "" : content;
    }
}
