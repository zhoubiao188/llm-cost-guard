package io.costguard.gateway.cost;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.costguard.core.ChatMessage;
import java.util.List;

/** The subset of the OpenAI chat-completions request the guard needs to meter. */
public record ChatRequest(
        String model,
        Boolean stream,
        @JsonProperty("max_tokens") Integer maxTokens,
        List<ChatMessage> messages) {

    public boolean streaming() {
        return Boolean.TRUE.equals(stream);
    }

    public List<ChatMessage> safeMessages() {
        return messages == null ? List.of() : messages;
    }
}
