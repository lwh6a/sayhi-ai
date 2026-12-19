package dev.sayhi.agent.platform.project;

import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** key 绑定一个项目和环境。暂停只阻止新执行，不影响查阅记录和驳回。 */
public record Project(String key, String name, int port, boolean enabled, Mode askMode, Mode reviewMode,
                      long tokenLimit, String agentSha, Map<String, RoleRule> roles) {
    public enum Mode { OPEN, APPROVAL, DISABLED }

    public record RoleRule(boolean enabled, String model) {}

    public boolean roleEnabled(String name) {
        RoleRule rule = roles.get(name);
        return rule != null && rule.enabled();
    }

    public boolean reviewEnabled() {
        return enabled && reviewMode != Mode.DISABLED && List.of("pm", "backend", "qa").stream().allMatch(this::roleEnabled);
    }

    public HubAccess.Identity identity(String name, boolean canSubmit, boolean admin, boolean codeReview) {
        var allowed = new java.util.LinkedHashSet<String>();
        roles.forEach((role, rule) -> {
            if (rule.enabled()) allowed.add(role);
        });
        return new HubAccess.Identity(name, canSubmit && enabled, admin, allowed, askMode.name(),
                reviewEnabled() ? reviewMode.name() : Mode.DISABLED.name(), codeReview);
    }

    public ExecutionPolicy policy(String actor, RunType type, String role) {
        if (type == null || (type == RunType.ASK && (role == null || role.isBlank()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择任务类型和提问角色");
        }
        boolean review = type != RunType.ASK;
        Mode mode = review ? reviewMode : askMode;
        if (!enabled || mode == Mode.DISABLED || (review ? !reviewEnabled() : !roleEnabled(role))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "项目、协作流程或所需角色已停用");
        }
        var models = new LinkedHashMap<String, String>();
        roles.forEach((key, rule) -> {
            if (rule.enabled() && !rule.model().isBlank()) models.put(key, rule.model());
        });
        return new ExecutionPolicy(actor, mode == Mode.APPROVAL, tokenLimit, agentSha, models);
    }
}
