package io.costguard.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.costguard.core.LedgerEntry;
import io.costguard.gateway.budget.BudgetSnapshot;
import io.costguard.gateway.web.OverviewResponse;
import java.io.IOException;
import java.time.Duration;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
class CostGuardIntegrationTest {

    private static final MockWebServer UPSTREAM = new MockWebServer();

    static {
        try {
            UPSTREAM.start();
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @DynamicPropertySource
    static void gatewayProperties(DynamicPropertyRegistry registry) {
        registry.add("UPSTREAM_URI", () -> UPSTREAM.url("/").toString());
        registry.add("costguard.tenants.it-nonstream", () -> "5.00");
        registry.add("costguard.tenants.it-stream", () -> "5.00");
        registry.add("costguard.tenants.it-fail", () -> "5.00");
        registry.add("costguard.tenants.it-estimate", () -> "5.00");
    }

    @AfterAll
    static void stopUpstream() throws IOException {
        UPSTREAM.shutdown();
    }

    @Autowired
    private WebTestClient client;

    @Test
    void settlesAUnaryCallWithProviderUsage() {
        UPSTREAM.enqueue(json("""
                {"id":"chatcmpl-1","object":"chat.completion","model":"gpt-4o",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":120,"completion_tokens":80,"total_tokens":200,
                          "prompt_tokens_details":{"cached_tokens":20}}}
                """));

        client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "it-nonstream")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(chatBody(false, 128))
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Cost-Micros", "1075")
                .expectHeader().valueEquals("X-Usage-Estimated", "false")
                .expectHeader().valueEquals("X-Cached-Input-Tokens", "20")
                .expectBody()
                .jsonPath("$.choices[0].message.content").isEqualTo("ok");

        BudgetSnapshot budget = budgetFor("it-nonstream");
        assertThat(budget.usedMicros()).isEqualTo(1075);
        assertThat(budget.reservedMicros()).isZero();
    }

    @Test
    void rejectsWithoutCallingUpstreamWhenBudgetIsExhausted() {
        client.put().uri("/admin/budgets/it-broke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"dailyLimitUsd\":0.002}")
                .exchange()
                .expectStatus().isOk();

        UPSTREAM.enqueue(json("""
                {"id":"chatcmpl-b","object":"chat.completion","model":"gpt-4o",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":120,"completion_tokens":80,"total_tokens":200}}
                """));
        client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "it-broke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(chatBody(false, 100))
                .exchange()
                .expectStatus().isOk();

        int requestsBefore = UPSTREAM.getRequestCount();

        client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "it-broke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(chatBody(false, 100))
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectBody()
                .jsonPath("$.code").isEqualTo("daily_budget_exhausted");

        assertThat(UPSTREAM.getRequestCount()).isEqualTo(requestsBefore);
    }

    @Test
    void releasesTheHoldWhenUpstreamFails() {
        UPSTREAM.enqueue(new MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"boom\"}}"));

        client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "it-fail")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(chatBody(false, 128))
                .exchange()
                .expectStatus().isEqualTo(500)
                .expectHeader().valueEquals("X-Cost-Micros", "0");

        BudgetSnapshot budget = budgetFor("it-fail");
        assertThat(budget.usedMicros()).isZero();
        assertThat(budget.reservedMicros()).isZero();
    }

    @Test
    void settlesStreamingCallsFromTheFinalUsageChunk() {
        String sse = """
                data: {"id":"chatcmpl-s","object":"chat.completion.chunk","model":"gpt-4o","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}

                data: {"id":"chatcmpl-s","object":"chat.completion.chunk","model":"gpt-4o","choices":[],"usage":{"prompt_tokens":100,"completion_tokens":50,"total_tokens":150}}

                data: [DONE]

                """;
        UPSTREAM.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse));

        String body = client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "it-stream")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(chatBody(true, 64))
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body).contains("data: [DONE]");
        assertThat(body).contains("cost_micros=750");

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            LedgerEntry entry = ledgerFor("it-stream");
            assertThat(entry.costMicros()).isEqualTo(750);
            assertThat(entry.estimated()).isFalse();
            assertThat(entry.stream()).isTrue();
        });
        BudgetSnapshot budget = budgetFor("it-stream");
        assertThat(budget.usedMicros()).isEqualTo(750);
        assertThat(budget.reservedMicros()).isZero();
    }

    @Test
    void fallsBackToEstimatedOutputWhenProviderOmitsUsage() {
        UPSTREAM.enqueue(json("""
                {"id":"chatcmpl-2","object":"chat.completion","model":"gpt-4o",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"你好世界"},"finish_reason":"stop"}]}
                """));

        client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "it-estimate")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(chatBody(false, 64))
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Usage-Estimated", "true")
                .expectHeader().valueEquals("X-Cost-Micros", "65");
    }

    private BudgetSnapshot budgetFor(String tenant) {
        OverviewResponse overview = client.get().uri("/admin/overview")
                .exchange()
                .expectStatus().isOk()
                .expectBody(OverviewResponse.class)
                .returnResult()
                .getResponseBody();
        assertThat(overview).isNotNull();
        return overview.budgets().stream()
                .filter(budget -> budget.tenantId().equals(tenant))
                .findFirst()
                .orElseThrow();
    }

    private LedgerEntry ledgerFor(String tenant) {
        OverviewResponse overview = client.get().uri("/admin/overview")
                .exchange()
                .expectStatus().isOk()
                .expectBody(OverviewResponse.class)
                .returnResult()
                .getResponseBody();
        assertThat(overview).isNotNull();
        return overview.recent().stream()
                .filter(entry -> entry.tenantId().equals(tenant))
                .findFirst()
                .orElseThrow();
    }

    private static MockResponse json(String body) {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }

    private static String chatBody(boolean stream, int maxTokens) {
        return """
                {"model":"gpt-4o","stream":%s,"max_tokens":%d,
                 "messages":[{"role":"user","content":"hello"}]}
                """.formatted(stream, maxTokens);
    }
}
