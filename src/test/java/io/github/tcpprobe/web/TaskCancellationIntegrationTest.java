package io.github.tcpprobe.web;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.engine.TcpProber;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end cancellation over real HTTP. A slow primary prober makes the RUNNING window
 * deterministic without relying on external network conditions.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "ratelimit.enabled=false",
                // Keep this context free of the primary SingleFlightProber bean so the
                // slow @Primary test prober is unambiguous, even if the shell exports it.
                "probe.single-flight-enabled=false"
        })
@Import(TaskCancellationIntegrationTest.SlowProberConfig.class)
class TaskCancellationIntegrationTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void cancelsRunningTaskAndReportsAbortedResults() throws InterruptedException {
        Map<String, Object> body = Map.of(
                "targets", List.of(Map.of("host", "127.0.0.1", "port", 12345)),
                "timeoutMs", 5000);

        ResponseEntity<JsonNode> submitted = rest.postForEntity("/api/v1/tasks", body, JsonNode.class);
        assertThat(submitted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String taskId = submitted.getBody().path("taskId").asText();

        JsonNode running = awaitStatus(taskId, "RUNNING");
        assertThat(running.path("status").asText()).isEqualTo("RUNNING");
        assertThat(running.path("cancelRequested").asBoolean()).isFalse();

        ResponseEntity<JsonNode> cancel = rest.exchange(
                "/api/v1/tasks/" + taskId, HttpMethod.DELETE, null, JsonNode.class);

        assertThat(cancel.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(cancel.getBody().path("cancelRequested").asBoolean()).isTrue();

        JsonNode task = awaitStatus(taskId, "CANCELLED");
        assertThat(task.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(task.path("cancelRequested").asBoolean()).isTrue();
        assertThat(task.path("results").size()).isEqualTo(1);
        assertThat(task.path("results").get(0).path("status").asText()).isEqualTo("ABORTED");
        assertThat(task.path("results").get(0).path("message").asText()).contains("cancelled");
    }

    private JsonNode awaitStatus(String taskId, String expected) throws InterruptedException {
        JsonNode task = null;
        for (int attempt = 0; attempt < 100; attempt++) {
            task = rest.getForObject("/api/v1/tasks/" + taskId, JsonNode.class);
            if (task != null && expected.equals(task.path("status").asText())) {
                return task;
            }
            Thread.sleep(20);
        }
        return task;
    }

    @TestConfiguration
    static class SlowProberConfig {

        @Bean
        @Primary
        TcpProber slowProber() {
            return (target, options) -> {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ProbeResult.success(target, "127.0.0.1", 0.1, 1000.0, 1000.0);
            };
        }
    }
}
