package io.costguard.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.costguard.core.ChatMessage;
import io.costguard.core.TokenEstimator;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Deterministic, OpenAI-compatible upstream used by the demo.
 *
 * <p>It supports both JSON and SSE responses, reports a real {@code usage}
 * block, and can deliberately omit it ({@code X-Mock-No-Usage: true}) to exercise
 * the gateway's estimation fallback.
 */
@RestController
public class MockChatController {

    private final ObjectMapper mapper;
    private final DefaultDataBufferFactory buffers = DefaultDataBufferFactory.sharedInstance;

    public MockChatController(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @PostMapping(path = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Flux<DataBuffer>>> chat(@RequestBody JsonNode request,
                                                       @RequestHeader HttpHeaders headers) {
        String model = request.path("model").asText("mock-gpt");
        boolean stream = request.path("stream").asBoolean(false);
        boolean includeUsage = request.path("stream_options").path("include_usage").asBoolean(false);
        List<ChatMessage> messages = messages(request.path("messages"));
        String lastUser = messages.stream()
                .filter(message -> "user".equals(message.role()))
                .reduce((first, second) -> second)
                .map(ChatMessage::content)
                .orElse("");

        if (lastUser.contains("MOCK_FAIL")) {
            return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Flux.just(jsonBuffer(Map.of("error", Map.of(
                            "message", "mock upstream failure triggered by MOCK_FAIL",
                            "type", "mock_error"))))));
        }

        long promptTokens = TokenEstimator.estimateMessages(messages);
        boolean cacheHit = "hit".equalsIgnoreCase(headers.getFirst("X-Mock-Cache"));
        long cachedTokens = cacheHit ? promptTokens / 2 : 0;
        String output = generateOutput(lastUser, request.path("max_tokens").asInt(160));
        long completionTokens = TokenEstimator.estimate(output);
        boolean omitUsage = "true".equalsIgnoreCase(headers.getFirst("X-Mock-No-Usage"));
        String id = "chatcmpl-mock-" + UUID.randomUUID().toString().substring(0, 12);
        long created = Instant.now().getEpochSecond();

        if (!stream) {
            ObjectNode payload = completion(id, created, model, output);
            if (!omitUsage) {
                payload.set("usage", usage(promptTokens, completionTokens, cachedTokens));
            }
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Flux.just(jsonBuffer(payload))));
        }

        List<String> pieces = split(output, 12);
        Flux<String> events = Flux.fromIterable(pieces)
                .delayElements(Duration.ofMillis(10))
                .map(piece -> sse(chunk(id, created, model, piece, null)))
                .concatWith(Mono.just(sse(chunk(id, created, model, "", "stop"))))
                .concatWith(includeUsage && !omitUsage
                        ? Mono.just(sse(usageChunk(id, created, model,
                                usage(promptTokens, completionTokens, cachedTokens))))
                        : Mono.empty())
                .concatWith(Mono.just("data: [DONE]\n\n"));

        return Mono.just(ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(events.map(event -> buffers.wrap(event.getBytes(StandardCharsets.UTF_8)))));
    }

    @GetMapping("/v1/models")
    public Map<String, Object> models() {
        return Map.of("object", "list", "data", List.of(
                Map.of("id", "gpt-4o", "object", "model", "owned_by", "mock"),
                Map.of("id", "gpt-4o-mini", "object", "model", "owned_by", "mock"),
                Map.of("id", "mock-gpt", "object", "model", "owned_by", "mock")));
    }

    private ObjectNode completion(String id, long created, String model, String output) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", id);
        root.put("object", "chat.completion");
        root.put("created", created);
        root.put("model", model);
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", output);
        choice.put("finish_reason", "stop");
        return root;
    }

    private ObjectNode chunk(String id, long created, String model, String content, String finishReason) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", created);
        root.put("model", model);
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        ObjectNode delta = choice.putObject("delta");
        if (!content.isEmpty()) {
            delta.put("content", content);
        }
        if (finishReason != null) {
            choice.put("finish_reason", finishReason);
        } else {
            choice.putNull("finish_reason");
        }
        return root;
    }

    private ObjectNode usageChunk(String id, long created, String model, ObjectNode usage) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", created);
        root.put("model", model);
        root.putArray("choices");
        root.set("usage", usage);
        return root;
    }

    private ObjectNode usage(long promptTokens, long completionTokens, long cachedTokens) {
        ObjectNode usage = mapper.createObjectNode();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", promptTokens + completionTokens);
        usage.putObject("prompt_tokens_details").put("cached_tokens", cachedTokens);
        return usage;
    }

    private String sse(ObjectNode payload) {
        try {
            return "data: " + mapper.writeValueAsString(payload) + "\n\n";
        } catch (Exception error) {
            return "data: {}\n\n";
        }
    }

    private DataBuffer jsonBuffer(Object payload) {
        try {
            return buffers.wrap(mapper.writeValueAsBytes(payload));
        } catch (Exception error) {
            return buffers.wrap("{}".getBytes(StandardCharsets.UTF_8));
        }
    }

    private List<ChatMessage> messages(JsonNode array) {
        List<ChatMessage> messages = new ArrayList<>();
        if (array.isArray()) {
            for (JsonNode node : array) {
                messages.add(new ChatMessage(node.path("role").asText("user"),
                        node.path("content").asText("")));
            }
        }
        return messages;
    }

    private String generateOutput(String lastUser, int maxTokens) {
        int target = Math.min(Math.max(maxTokens, 40), 1200);
        String paragraph = "成本守卫在请求前预扣预算，在响应结束后按真实 usage 结算；"
                + "这样即使 Agent 进入重试循环，也不会在一天内烧掉整月预算。"
                + "当前回答由 mock-llm 确定性生成，用于验证流式与非流式两条链路。";
        StringBuilder output = new StringBuilder();
        while (output.length() < target) {
            output.append(paragraph);
        }
        return output.substring(0, target);
    }

    private List<String> split(String text, int size) {
        List<String> pieces = new ArrayList<>();
        for (int index = 0; index < text.length(); index += size) {
            pieces.add(text.substring(index, Math.min(text.length(), index + size)));
        }
        return pieces;
    }
}
