package io.github.tcpprobe.web.controller;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/** Lightweight liveness/readiness endpoints plus build information. */
@RestController
public class SystemController {

    private final ObjectProvider<BuildProperties> buildProperties;
    private final Clock clock;

    public SystemController(ObjectProvider<BuildProperties> buildProperties, Clock clock) {
        this.buildProperties = buildProperties;
        this.clock = clock;
    }

    @GetMapping("/healthz")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "timestamp", clock.instant().toString());
    }

    @GetMapping("/readyz")
    public Map<String, Object> readiness() {
        // The service is stateless for probing; readiness equals liveness today.
        // Kubernetes deployments can additionally use /actuator/health/readiness.
        return Map.of("status", "UP");
    }

    @GetMapping("/api/v1/version")
    public Map<String, Object> version() {
        Map<String, Object> body = new LinkedHashMap<>();
        BuildProperties build = buildProperties.getIfAvailable();
        body.put("version", build == null ? "dev" : build.getVersion());
        if (build != null) {
            body.put("artifact", build.getArtifact());
            body.put("buildTime", build.getTime() == null ? null : build.getTime().toString());
        }
        body.put("javaVersion", System.getProperty("java.version"));
        return body;
    }
}
