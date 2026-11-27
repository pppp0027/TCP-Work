package io.github.tcpprobe.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "ratelimit.enabled=true",
                "ratelimit.capacity=3",
                "ratelimit.refill-tokens=1",
                "ratelimit.refill-period=PT1H"
        })
class RateLimitIntegrationTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void returns429WithRetryAfterOnceBucketIsEmpty() {
        Map<String, Object> body = Map.of("targets", List.of(Map.of("host", "127.0.0.1", "port", 1)));

        for (int i = 0; i < 3; i++) {
            assertThat(rest.postForEntity("/api/v1/probes", body, JsonNode.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<JsonNode> limited = rest.postForEntity("/api/v1/probes", body, JsonNode.class);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(limited.getBody().path("code").asText()).isEqualTo("RATE_LIMITED");

        // Non-API endpoints are outside the limiter.
        assertThat(rest.getForEntity("/healthz", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void isolatesBucketsByApiKey() {
        Map<String, Object> body = Map.of("targets", List.of(Map.of("host", "127.0.0.1", "port", 1)));

        for (int i = 0; i < 3; i++) {
            assertThat(postWithKey(body, "client-a").getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(postWithKey(body, "client-a").getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        // A different key has its own bucket and must not be affected by client-a.
        assertThat(postWithKey(body, "client-b").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<JsonNode> postWithKey(Map<String, Object> body, String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        return rest.exchange("/api/v1/probes", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
    }
}
