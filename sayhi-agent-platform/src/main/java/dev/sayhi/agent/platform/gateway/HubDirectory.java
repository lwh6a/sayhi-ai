package dev.sayhi.agent.platform.gateway;

import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess;
import dev.sayhi.agent.platform.access.PlatformAccess;
import dev.sayhi.agent.platform.access.PlatformSettings;
import dev.sayhi.agent.platform.project.Project;
import dev.sayhi.agent.platform.project.ProjectRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/hubs/{port}")
public class HubDirectory {
    private final PlatformSettings settings;
    private final ProjectRegistry registry;
    private final PlatformAccess access;
    private final HubClient hubs;

    public HubDirectory(PlatformSettings settings, ProjectRegistry registry, PlatformAccess access, HubClient hubs) {
        this.settings = settings;
        this.registry = registry;
        this.access = access;
        this.hubs = hubs;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void register(@PathVariable int port, HttpServletRequest request) {
        registry.announce(port, authenticate(port, request));
    }

    @PostMapping("/policy")
    public ExecutionPolicy policy(@PathVariable int port, HttpServletRequest request,
                                  @RequestBody HubAccess.Operation operation) {
        var project = source(port, request);
        var subject = operation.subject();
        if (subject == null || subject.source() == null || subject.id() == null || subject.id().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少操作身份");
        }
        boolean external = subject.source() != HubAccess.Source.USER;
        var user = access.resolve(project.key(), subject.actor(), external);
        if (!user.canSubmit()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无提交权限");
        // 保存外部身份与实际绑定的账户。绑定改变后，旧任务不能继续借用新账户的权限。
        var policy = project.policy(subject.actor(), operation.type(), operation.role());
        return new ExecutionPolicy(policy.actor(), policy.approvalRequired(), policy.tokenLimit(),
                policy.agentSha(), policy.models(), user.name());
    }

    /** 暂停执行的项目仍然允许管理员追溯操作。 */
    @PostMapping("/audit-access")
    public boolean audit(@PathVariable int port, HttpServletRequest request, @RequestBody HubAccess.Subject subject) {
        var project = source(port, request);
        return subject.source() == HubAccess.Source.USER && subject.id() != null
                && access.resolve(project.key(), subject.id(), false).role() == PlatformSettings.Role.ADMIN;
    }

    /** 目标项目显式信任来源项目时，才可换取目标 Hub 的短期非管理员凭据。 */
    @PostMapping("/discover/{target}")
    public HubAccess.Route discover(@PathVariable int port, @PathVariable String target, HttpServletRequest request) {
        var source = source(port, request);
        if (!source.enabled()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "来源项目已停用");
        var user = access.resolve(target, "hub:" + source.key(), true);
        var project = registry.get(target);
        return hubs.grant(project, project.identity(user.name(), user.canSubmit(), false, false));
    }

    private Project source(int port, HttpServletRequest request) {
        var project = registry.get(authenticate(port, request));
        if (project.port() != port) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "项目端口不匹配");
        return project;
    }

    private String authenticate(int port, HttpServletRequest request) {
        String token = settings.hubTokens().getOrDefault(port, "");
        String provided = request.getHeader("Authorization");
        String key = request.getHeader("X-SayHi-Project");
        if (token.length() < 32 || key == null || provided == null || !MessageDigest.isEqual(
                ("Bearer " + token).getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Hub 身份校验失败");
        }
        return key;
    }

    @PostMapping("/development-access")
    public HubAccess.DevelopmentAccess developmentAccess(@PathVariable int port, HttpServletRequest request,
                                                        @RequestBody HubAccess.Subject subject) {
        var project = source(port, request);
        boolean feishu = subject.source() == HubAccess.Source.FEISHU;
        if ((!feishu && subject.source() != HubAccess.Source.USER) || subject.id() == null || subject.id().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要用户身份");
        }
        var user = access.resolve(project.key(), subject.actor(), feishu);
        boolean enabled = project.reviewEnabled();
        return new HubAccess.DevelopmentAccess(user.name(), enabled && user.canSubmit(), enabled && user.canApprove(),
                enabled && !feishu && user.role() == PlatformSettings.Role.ADMIN);
    }
}
