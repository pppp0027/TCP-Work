package io.github.tcpprobe.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the shipped deny list and configuration binding work end to end.
 * The default mode is OFF; this context explicitly enables DENY.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "ratelimit.enabled=false",
                "probe.target-policy.mode=DENY"
        })
class TargetPolicyIntegrationTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void blocksLoopbackTargetWithoutConnecting() {
        ResponseEntity<JsonNode> response = rest.postForEntity(
                "/api/v1/probes",
                Map.of("targets", List.of(Map.of("host", "127.0.0.1", "port", 1))),
                JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body.path("failed").asInt()).isEqualTo(1);

        JsonNode result = body.path("results").get(0);
        assertThat(result.path("status").asText()).isEqualTo("BLOCKED");
        assertThat(result.path("reachable").asBoolean()).isFalse();
        assertThat(result.path("message").asText()).contains("blocked");
    }
}
