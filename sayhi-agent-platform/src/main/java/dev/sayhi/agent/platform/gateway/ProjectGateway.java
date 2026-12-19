package dev.sayhi.agent.platform.gateway;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.control.ApprovalDecision;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess;
import dev.sayhi.agent.platform.access.PlatformAccess;
import dev.sayhi.agent.platform.access.PlatformSettings;
import dev.sayhi.agent.platform.project.Project;
import dev.sayhi.agent.platform.project.ProjectRegistry;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Platform 只下发 Hub 地址、短期访问凭据和审批决定。 */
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

    @PostMapping("/access")
    public HubAccess.Route connect(@PathVariable String key) {
        var user = access.project(key);
        var project = registry.get(key);
        var identity = project.identity(user.name(), user.canSubmit(),
                user.role() == PlatformSettings.Role.ADMIN, user.canApprove());
        return hubs.grant(project, identity);
    }

    public record Decision(Boolean approve, String note) {}

    @PostMapping("/api/v1/runs/{id}/decision")
    public RunAccepted decide(@PathVariable String key, @PathVariable UUID id, @RequestBody Decision decision) {
        var user = access.project(key);
        if (!user.canApprove()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要审批权限");
        if (decision.approve() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择审批结果");
        Project project = registry.get(key);
        var client = hubs.forProject(project);
        ExecutionPolicy policy;
        if (decision.approve()) {
            var scope = client.get().uri("/control/runs/{id}/scope", id).retrieve().body(HubAccess.Scope.class);
            policy = project.policy(user.name(), scope.type(), scope.role());
        } else {
            policy = new ExecutionPolicy(user.name(), false, 0, "", Map.of());
        }
        var command = new ApprovalDecision(decision.approve(), decision.note(), policy);
        return client.post().uri("/control/runs/{id}/decision", id)
                .body(command).retrieve().body(RunAccepted.class);
    }
}
