package io.github.tcpprobe.web;

import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.task.TaskStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keeps {@code static/openapi.yaml} honest: every {@code /api/**} controller mapping
 * must be documented (and no stale path may remain), and public enums/error codes must
 * appear in the contract.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OpenApiContractTest {

    private static final Set<String> HTTP_METHODS =
            Set.of("get", "post", "put", "patch", "delete", "head", "options", "trace");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private TestRestTemplate rest;

    @Test
    void everyApiMappingIsDocumented() {
        Map<String, Set<String>> actual = actualMappings();
        Map<String, Set<String>> documented = documentedMappings();

        assertThat(documented.keySet()).containsExactlyInAnyOrderElementsOf(actual.keySet());
        actual.forEach((path, methods) ->
                assertThat(documented.get(path)).as(path).containsExactlyInAnyOrderElementsOf(methods));
    }

    @Test
    void specDocumentsEveryStatusAndErrorCode() throws Exception {
        String spec = readSpec();
        for (ProbeStatus status : ProbeStatus.values()) {
            assertThat(spec).as(status.name()).contains(status.name());
        }
        for (TaskStatus status : TaskStatus.values()) {
            assertThat(spec).as(status.name()).contains(status.name());
        }
        for (ErrorCode code : ErrorCode.values()) {
            assertThat(spec).as(code.name()).contains(code.name());
        }
        assertThat(spec).contains("application/problem+json");
    }

    @Test
    void specIsServedAsAStaticResource() {
        ResponseEntity<String> response = rest.getForEntity("/openapi.yaml", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("openapi: 3.0.3");
    }

    private Map<String, Set<String>> actualMappings() {
        Map<String, Set<String>> actual = new TreeMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith("/api/")) {
                    continue;
                }
                Set<String> names = actual.computeIfAbsent(pattern, ignored -> new TreeSet<>());
                methods.forEach(method -> names.add(method.name().toLowerCase(Locale.ROOT)));
            }
        }
        return actual;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Set<String>> documentedMappings() {
        Map<String, Object> spec = loadSpec();
        Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
        assertThat(paths).as("openapi.yaml must contain paths").isNotNull();

        Map<String, Set<String>> documented = new TreeMap<>();
        paths.forEach((path, value) -> {
            Set<String> methods = new TreeSet<>();
            ((Map<String, Object>) value).keySet().stream()
                    .map(key -> key.toLowerCase(Locale.ROOT))
                    .filter(HTTP_METHODS::contains)
                    .forEach(methods::add);
            documented.put(path, methods);
        });
        documented.keySet().removeIf(path -> !path.startsWith("/api/"));
        return documented;
    }

    private String readSpec() throws Exception {
        try (InputStream in = openSpec()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadSpec() {
        try (InputStream in = openSpec()) {
            return (Map<String, Object>) new Yaml().load(in);
        } catch (Exception e) {
            throw new AssertionError("failed to load openapi.yaml", e);
        }
    }

    private InputStream openSpec() {
        InputStream in = getClass().getResourceAsStream("/static/openapi.yaml");
        assertThat(in).as("openapi.yaml must exist on the classpath").isNotNull();
        return in;
    }
}
