package io.github.tcpprobe.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end tests over real HTTP. Rate limiting is disabled here so functional
 * assertions are not coupled to request volume; it is covered separately.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "ratelimit.enabled=false")
class ProbeApiIntegrationTest {

    private static ServerSocket listener;

    @Autowired
    private TestRestTemplate rest;

    @BeforeAll
    static void openListener() throws IOException {
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    @AfterAll
    static void closeListener() throws IOException {
        listener.close();
    }

    @Test
    void healthAndVersionEndpointsRespond() {
        assertThat(rest.getForEntity("/healthz", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity("/readyz", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> version = rest.getForEntity("/api/v1/version", JsonNode.class);
        assertThat(version.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(version.getBody().path("version").asText()).isNotBlank();
    }

    @Test
    void synchronousProbeReportsSuccess() {
        ResponseEntity<JsonNode> response = rest.postForEntity(
                "/api/v1/probes", body("127.0.0.1", listener.getLocalPort(), null), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body.path("total").asInt()).isEqualTo(1);
        assertThat(body.path("success").asInt()).isEqualTo(1);
        assertThat(body.path("results").get(0).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(body.path("results").get(0).path("reachable").asBoolean()).isTrue();
    }

    @Test
    void synchronousProbeReportsRefusedPort() throws IOException {
        int closedPort;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = server.getLocalPort();
        }

        ResponseEntity<JsonNode> response = rest.postForEntity(
                "/api/v1/probes", body("127.0.0.1", closedPort, null), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("failed").asInt()).isEqualTo(1);
        assertThat(response.getBody().path("results").get(0).path("status").asText()).isEqualTo("REFUSED");
    }

    @Test
    void rejectsInvalidRequestsWithProblemDetails() {
        ResponseEntity<JsonNode> empty = rest.postForEntity(
                "/api/v1/probes", Map.of("targets", List.of()), JsonNode.class);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(empty.getHeaders().getContentType()).isNotNull();
        assertThat(empty.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        assertThat(empty.getBody().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(empty.getHeaders().getFirst("X-Request-Id")).isNotBlank();

        assertThat(rest.postForEntity("/api/v1/probes", body("bad_host", 80, null), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.postForEntity("/api/v1/probes", body("127.0.0.1", 70000, null), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<JsonNode> tooSmallTimeout = rest.postForEntity(
                "/api/v1/probes", body("127.0.0.1", 80, 99), JsonNode.class);
        assertThat(tooSmallTimeout.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(tooSmallTimeout.getBody().path("errors").path("timeoutMs").asText()).isNotBlank();
    }

    @Test
    void rejectsMalformedJson() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/probes", HttpMethod.POST,
                new HttpEntity<>("{\"targets\":[", headers), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(response.getHeaders().getContentType())
                .isNotNull()
                .matches(mediaType -> mediaType.isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void rejectsBatchesAboveConfiguredMaximum() {
        List<Map<String, Object>> targets = java.util.stream.IntStream.range(0, 201)
                .mapToObj(i -> Map.<String, Object>of("host", "example.com", "port", 443))
                .toList();

        ResponseEntity<JsonNode> response = rest.postForEntity(
                "/api/v1/probes", Map.of("targets", targets), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().path("detail").asText()).contains("too many targets");
    }

    @Test
    void asynchronousTaskCompletesAndCanBePolled() throws InterruptedException {
        ResponseEntity<JsonNode> submitted = rest.postForEntity(
                "/api/v1/tasks", body("127.0.0.1", listener.getLocalPort(), null), JsonNode.class);

        assertThat(submitted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(submitted.getHeaders().getLocation()).isNotNull();
        String taskId = submitted.getBody().path("taskId").asText();
        assertThat(taskId).isNotBlank();

        JsonNode task = pollUntilTerminal(taskId);
        assertThat(task.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(task.path("results").size()).isEqualTo(1);
        assertThat(task.path("results").get(0).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(task.path("pollUrl").asText()).isEqualTo("/api/v1/tasks/" + taskId);
    }

    @Test
    void unknownTaskReturns404() {
        ResponseEntity<JsonNode> response = rest.getForEntity("/api/v1/tasks/does-not-exist", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().path("code").asText()).isEqualTo("TASK_NOT_FOUND");
    }

    @Test
    void deletingTerminalTaskIsIdempotent() throws InterruptedException {
        ResponseEntity<JsonNode> submitted = rest.postForEntity(
                "/api/v1/tasks", body("127.0.0.1", listener.getLocalPort(), null), JsonNode.class);
        String taskId = submitted.getBody().path("taskId").asText();
        JsonNode terminal = pollUntilTerminal(taskId);
        assertThat(terminal.path("status").asText()).isEqualTo("COMPLETED");

        ResponseEntity<JsonNode> response = rest.exchange(
                "/api/v1/tasks/" + taskId, HttpMethod.DELETE, null, JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("status").asText()).isEqualTo("COMPLETED");
        assertThat(response.getBody().path("cancelRequested").asBoolean()).isFalse();
    }

    @Test
    void deletingUnknownTaskReturns404() {
        ResponseEntity<JsonNode> response = rest.exchange(
                "/api/v1/tasks/does-not-exist", HttpMethod.DELETE, null, JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().path("code").asText()).isEqualTo("TASK_NOT_FOUND");
    }

    private Map<String, Object> body(String host, int port, Integer timeoutMs) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("targets", List.of(Map.of("host", host, "port", port)));
        if (timeoutMs != null) {
            request.put("timeoutMs", timeoutMs);
        }
        return request;
    }

    private JsonNode pollUntilTerminal(String taskId) throws InterruptedException {
        JsonNode task = null;
        Set<String> terminal = Set.of("COMPLETED", "PARTIAL", "FAILED");
        for (int attempt = 0; attempt < 100; attempt++) {
            task = rest.getForObject("/api/v1/tasks/" + taskId, JsonNode.class);
            if (task != null && terminal.contains(task.path("status").asText())) {
                return task;
            }
            Thread.sleep(50);
        }
        return task;
    }
}
