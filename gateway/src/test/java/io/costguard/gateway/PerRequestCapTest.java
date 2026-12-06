package io.costguard.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "costguard.per-request-max-usd=0.001",
                "costguard.tenants.capped=5.00"
        })
@AutoConfigureWebTestClient
class PerRequestCapTest {

    @Autowired
    private WebTestClient client;

    @Test
    void rejectsARequestWhoseReservationExceedsTheSingleRequestCap() {
        client.post().uri("/v1/chat/completions")
                .header("X-Tenant-Id", "capped")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {"model":"gpt-4o","max_tokens":4096,
                         "messages":[{"role":"user","content":"hello"}]}
                        """)
                .exchange()
                .expectStatus().isEqualTo(402)
                .expectBody()
                .jsonPath("$.code").isEqualTo("request_exceeds_single_request_cap");
    }
}
