package io.github.tcpprobe.web;

import io.github.tcpprobe.task.ProbeTask;
import io.github.tcpprobe.task.TaskService;
import io.github.tcpprobe.web.dto.ProbeRequest;
import io.github.tcpprobe.web.dto.TaskView;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/** Asynchronous probing: submit a batch, poll the task until it reaches a terminal state. */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final ProbeRequestNormalizer normalizer;
    private final TaskService taskService;

    public TaskController(ProbeRequestNormalizer normalizer, TaskService taskService) {
        this.normalizer = normalizer;
        this.taskService = taskService;
    }

    @PostMapping
    public ResponseEntity<TaskView> submit(@Valid @RequestBody ProbeRequest request) {
        ProbeRequestNormalizer.Normalized normalized = normalizer.normalize(request);
        ProbeTask task = taskService.submit(normalized.targets(), normalized.timeoutMs());
        URI location = URI.create("/api/v1/tasks/" + task.id());
        return ResponseEntity.accepted()
                .location(location)
                .body(TaskView.from(task, location.toString()));
    }

    @GetMapping("/{id}")
    public TaskView get(@PathVariable String id) {
        ProbeTask task = taskService.find(id);
        return TaskView.from(task, "/api/v1/tasks/" + task.id());
    }
}
