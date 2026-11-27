package io.github.tcpprobe.web.controller;

import io.github.tcpprobe.probe.ProbeBatchRunner;
import io.github.tcpprobe.web.ProbeRequestNormalizer;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.web.dto.BatchProbeResponse;
import io.github.tcpprobe.web.dto.ProbeRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Synchronous probing: the response is returned once every target finished. */
@RestController
@RequestMapping("/api/v1/probes")
public class ProbeController {

    private final ProbeRequestNormalizer normalizer;
    private final ProbeBatchRunner batchRunner;

    public ProbeController(ProbeRequestNormalizer normalizer, ProbeBatchRunner batchRunner) {
        this.normalizer = normalizer;
        this.batchRunner = batchRunner;
    }

    @PostMapping
    public BatchProbeResponse probe(@Valid @RequestBody ProbeRequest request) {
        ProbeRequestNormalizer.Normalized normalized = normalizer.normalize(request);
        long startedAt = System.nanoTime();
        List<ProbeResult> results = batchRunner.run(normalized.targets(), normalized.timeoutMs(), null);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        return BatchProbeResponse.of(results, elapsedMs);
    }
}
