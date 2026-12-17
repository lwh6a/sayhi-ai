package dev.sayhi.agent.platform.gateway;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.api.control.ApprovalDecision;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.ManagedSubmission;
import dev.sayhi.agent.api.control.HubInfo;
import dev.sayhi.agent.platform.access.PlatformAccess;
import dev.sayhi.agent.platform.project.Project;
import dev.sayhi.agent.platform.project.ProjectRegistry;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/** 保留 Starter 和工作页原有的 /api/v1 协议，只开放列明的业务接口。 */
@RestController
@RequestMapping("/projects/{key}")
public class ProjectGateway {
    private final PlatformAccess access;
    private final ProjectRegistry registry;
    private final HubClient hubs;

    public ProjectGateway(PlatformAccess access, ProjectRegistry registry, HubClient hubs) {
        this.access = access;
        this.registry = registry;
        this.hubs = hubs;
    }

    @GetMapping(produces = MediaType.TEXT_HTML_VALUE)
    public ClassPathResource workspace() {
        return new ClassPathResource("static/index.html");
    }

    private RestClient reader(String key) {
        access.project(key);
        return hubs.forProject(registry.get(key));
    }

    public record Workspace(String projectId, String environment, List<String> roles, boolean canSubmit,
                            boolean allowReview, Project.Mode askMode, Project.Mode reviewMode) {}

    @GetMapping("/api/v1/project")
    public Workspace project(@PathVariable String key) {
        var user = access.project(key);
        Project project = registry.get(key);
        var info = hubs.forProject(project).get().uri("/control/info").retrieve().body(HubInfo.class);
        var roles = info.roles().stream().map(HubInfo.Role::name).filter(project::roleEnabled).toList();
        return new Workspace(info.projectId(), info.environment(), roles, user.canSubmit() && project.enabled(),
                project.reviewEnabled(), project.askMode(), project.reviewMode());
    }

    @GetMapping("/api/v1/roles")
    public List<String> roles(@PathVariable String key) {
        return project(key).roles();
    }

    @PostMapping(value = "/api/v1/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RunAccepted> submit(@PathVariable String key, @RequestBody SubmitRunRequest request) {
        return send(key, request, List.of());
    }

    @PostMapping(value = "/api/v1/runs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<RunAccepted> upload(@PathVariable String key, @RequestPart("request") SubmitRunRequest request,
                                             @RequestPart("files") List<MultipartFile> files) {
        return send(key, request, files);
    }

    private ResponseEntity<RunAccepted> send(String key, SubmitRunRequest request, List<MultipartFile> files) {
        var user = access.submitter(key);
        var project = registry.get(key);
        var policy = project.policy(user.name(), request.type(), request.role());
        var submission = new ManagedSubmission(request, policy);
        var post = hubs.forProject(project).post().uri("/control/runs");
        if (files.isEmpty()) {
            post.body(submission);
        } else {
            var parts = new LinkedMultiValueMap<String, Object>();
            parts.add("request", submission);
            for (var file : files) parts.add("files", file.getResource());
            post.contentType(MediaType.MULTIPART_FORM_DATA).body(parts);
        }
        var result = routed(key, post.retrieve().body(RunAccepted.class));
        return ResponseEntity.accepted().location(URI.create(result.statusUrl())).body(result);
    }

    private RunAccepted routed(String key, RunAccepted run) {
        return new RunAccepted(run.runId(), run.threadId(), run.status(), "/projects/" + key + "/api/v1/runs/" + run.runId());
    }

    public record Decision(Boolean approve, String note) {}

    @PostMapping("/api/v1/runs/{id}/decision")
    public RunAccepted decide(@PathVariable String key, @PathVariable UUID id, @RequestBody Decision decision) {
        var user = access.project(key);
        if (!user.canApprove()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要审批权限");
        if (decision.approve() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择审批结果");
        var project = registry.get(key);
        var client = hubs.forProject(project);
        ExecutionPolicy policy;
        if (decision.approve()) {
            var run = client.get().uri("/runs/{id}", id).retrieve().body(RunDetail.class);
            policy = project.policy(user.name(), run.type(), run.role());
        } else {
            policy = new ExecutionPolicy(user.name(), false, 0, "", Map.of());
        }
        var command = new ApprovalDecision(decision.approve(), decision.note(), policy);
        return routed(key, client.post().uri("/control/runs/{id}/decision", id)
                .body(command).retrieve().body(RunAccepted.class));
    }

    @PostMapping(value = "/api/v1/attachments/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = "text/plain;charset=UTF-8")
    public String preview(@PathVariable String key, @RequestPart("file") MultipartFile file) {
        access.submitter(key);
        var parts = new LinkedMultiValueMap<String, Object>();
        parts.add("file", file.getResource());
        return hubs.forProject(registry.get(key)).post().uri("/attachments/preview")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).retrieve().body(String.class);
    }

    @GetMapping("/api/v1/runs/{id}")
    public RunDetail run(@PathVariable String key, @PathVariable UUID id) {
        return reader(key).get().uri("/runs/{id}", id).retrieve().body(RunDetail.class);
    }

    @GetMapping(value = "/api/v1/runs/{id}/attachments/{fileNo}", produces = "text/plain;charset=UTF-8")
    public String attachment(@PathVariable String key, @PathVariable UUID id, @PathVariable int fileNo) {
        return reader(key).get().uri("/runs/{id}/attachments/{fileNo}", id, fileNo).retrieve().body(String.class);
    }

    @GetMapping("/api/v1/threads")
    public List<ThreadSummary> threads(@PathVariable String key) {
        return reader(key).get().uri("/threads").retrieve().body(new ParameterizedTypeReference<>() {});
    }

    @GetMapping("/api/v1/threads/{id}")
    public ThreadDetail thread(@PathVariable String key, @PathVariable UUID id) {
        return reader(key).get().uri("/threads/{id}", id).retrieve().body(ThreadDetail.class);
    }

    @PostMapping("/api/v1/threads/{id}/close")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void close(@PathVariable String key, @PathVariable UUID id) {
        access.submitter(key);
        hubs.forProject(registry.get(key)).post().uri("/threads/{id}/close", id).retrieve().toBodilessEntity();
    }

    @GetMapping("/api/v1/threads/{id}/dialogue")
    public ResponseEntity<String> dialogue(@PathVariable String key, @PathVariable UUID id) {
        String text = reader(key).get().uri("/threads/{id}/dialogue", id).retrieve().body(String.class);
        return markdown("conversation-" + id, text);
    }

    @GetMapping("/api/v1/runs/{id}/report")
    public ResponseEntity<String> report(@PathVariable String key, @PathVariable UUID id) {
        String text = reader(key).get().uri("/runs/{id}/report", id).retrieve().body(String.class);
        return markdown("review-" + id, text);
    }

    private ResponseEntity<String> markdown(String name, String text) {
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=" + name + ".md")
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8")).body(text);
    }

    @GetMapping(value = "/api/v1/runs/{id}/report.html", produces = "text/html;charset=UTF-8")
    public ResponseEntity<String> html(@PathVariable String key, @PathVariable UUID id) {
        String html = reader(key).get().uri("/runs/{id}/report.html", id).retrieve().body(String.class);
        return ResponseEntity.ok().header("Content-Security-Policy",
                "sandbox allow-scripts; default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'").body(html);
    }
}
