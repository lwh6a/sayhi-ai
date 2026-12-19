package dev.sayhi.agent.hub.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubInfo;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 执行约束在所属 Hub 内复核，平台不能指定本机未授权的模型。 */
@Service
public class RunPolicies {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final HubInfo info;

    public RunPolicies(JdbcTemplate db, ObjectMapper json, ProjectProperties settings, WorkspaceProvider workspace,
                       @Value("${sayhi.hub.allowed-models:}") List<String> allowedModels) {
        this.db = db;
        this.json = json;
        var models = new LinkedHashSet<String>();
        for (String model : allowedModels) {
            if (!model.isBlank()) models.add(model.strip());
        }
        var roles = settings.roles().entrySet().stream().map(entry -> {
            var role = entry.getValue();
            String model = role.model() == null ? "" : role.model();
            if (!model.isBlank()) models.add(model);
            return new HubInfo.Role(entry.getKey(), role.directory(), model);
        }).toList();
        var version = workspace.revision();
        this.info = new HubInfo(settings.projectId(), settings.environment(), version.codeSha(), version.agentSha(),
                version.configHash(), version.piVersion(), roles, models, settings.discussionReplyLimit(), settings.mode());
    }

    public HubInfo info() {
        return info;
    }

    public void check(ExecutionPolicy policy) {
        if (policy == null || policy.actor() == null || policy.actor().isBlank() || policy.actor().length() > 100
                || policy.models() == null || policy.tokenLimit() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的任务策略或提交身份");
        }
        if (policy.agentSha() != null && !policy.agentSha().isBlank() && !info.agentSha().equals(policy.agentSha())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "角色资料已变化，请重新核对批准的版本");
        }
        for (var rule : policy.models().entrySet()) {
            if (info.roles().stream().noneMatch(role -> role.name().equals(rule.getKey()))
                    || !info.allowedModels().contains(rule.getValue())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前 Hub 不允许该角色或模型");
            }
        }
        if (policy.tokenLimit() > 0) {
            long used = db.queryForObject("""
                    SELECT COALESCE(SUM(s.input_tokens+s.output_tokens+s.cache_read+s.cache_write),0)
                    FROM agent_step s JOIN agent_run r ON r.run_id=s.run_id
                    WHERE r.project_id=? AND r.environment=?
                    """, Long.class, info.projectId(), info.environment());
            if (used >= policy.tokenLimit()) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "项目累计 Token 已达到设置的上限");
            }
        }
    }

    public String configHash(Map<String, String> models) {
        if (models.isEmpty()) return info.configHash();
        return ContentHash.sha256(info.configHash() + "|" + new TreeMap<>(models));
    }

    public void save(String runId, ExecutionPolicy policy, long runTokenLimit) {
        try {
            db.update("INSERT INTO agent_run_policy (run_id,submitted_by,models,run_token_limit) VALUES (?,?,?,?)",
                    runId, policy.actor(), json.writeValueAsString(policy.models()), runTokenLimit);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存模型策略", e);
        }
    }

    public Map<String, String> models(String runId) {
        var values = db.queryForList("SELECT models FROM agent_run_policy WHERE run_id=?", String.class, runId);
        return values.isEmpty() ? Map.of() : readModels(values.getFirst());
    }

    Map<String, String> readModels(String value) {
        if (value == null) return Map.of();
        try {
            return json.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取模型策略", e);
        }
    }

    public boolean matches(RunDetail run, ExecutionPolicy policy) {
        return run.codeSha().equals(info.codeSha()) && run.agentSha().equals(info.agentSha())
                && (policy.agentSha() == null || policy.agentSha().isBlank() || run.agentSha().equals(policy.agentSha()))
                && run.configHash().equals(configHash(policy.models()))
                && info.allowedModels().containsAll(policy.models().values());
    }
}
