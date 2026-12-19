package dev.sayhi.agent.hub.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess.Identity;
import dev.sayhi.agent.api.control.HubAccess.Source;
import dev.sayhi.agent.api.control.HubAccess.Subject;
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
    private final HubAuthority authority;
    private final boolean separateApprover;

    public RunPolicies(JdbcTemplate db, ObjectMapper json, ProjectProperties settings, WorkspaceProvider workspace,
                       HubAuthority authority, @Value("${sayhi.hub.allowed-models:}") List<String> allowedModels,
                       @Value("${sayhi.hub.separate-approver:${SAYHI_SEPARATE_APPROVER:false}}") boolean separateApprover) {
        this.db = db;
        this.json = json;
        this.authority = authority;
        this.separateApprover = separateApprover;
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

    public void save(String runId, Subject subject, ExecutionPolicy policy, long runTokenLimit) {
        if (!subject.actor().equals(policy.actor()) || policy.account() == null || policy.account().isBlank()
                || policy.account().length() > 100) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "提交身份与授权账户不一致");
        }
        try {
            db.update("INSERT INTO agent_run_policy (run_id,submitted_by,models,run_token_limit) VALUES (?,?,?,?)",
                    runId, policy.actor(), json.writeValueAsString(policy.models()), runTokenLimit);
            db.update("INSERT INTO agent_run_subject (run_id,source_kind,source_id,account) VALUES (?,?,?,?)",
                    runId, subject.source().name(), subject.id(), policy.account());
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

    private record Submission(Subject subject, String account, String approvedBy) {}

    private Submission submission(String id) {
        var rows = db.query("""
                SELECT s.source_kind,s.source_id,s.account,p.decided_by
                FROM agent_run_subject s JOIN agent_run_policy p ON p.run_id=s.run_id WHERE s.run_id=?
                """, (rs, n) -> new Submission(new Subject(Source.valueOf(rs.getString(1)), rs.getString(2)),
                rs.getString(3), rs.getString(4)), id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "原始提交身份不完整");
        return rows.getFirst();
    }

    /** 一次协作批次共用同一份多人策略。远程请求必须在进入步骤事务前完成。 */
    public ExecutionPolicy refresh(RunDetail run) {
        if (!authority.managed()) return new ExecutionPolicy("local", false, 0, "", Map.of());
        var saved = submission(run.runId());
        var policy = authority.policy(saved.subject(), run.type(), run.role());
        if (!saved.subject().actor().equals(policy.actor()) || !saved.account().equals(policy.account())
                || !matches(run, policy) || policy.approvalRequired() && saved.approvedBy() == null
                || separateApprover && saved.account().equals(saved.approvedBy())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "提交身份、执行策略或审批条件已变化");
        }
        return policy;
    }

    public void checkApprover(String id, String approver) {
        if (!mayApprove(id, approver)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要另一位有审批权限的账户批准");
        }
    }

    public boolean mayApprove(String id, String approver) {
        return !separateApprover || !submission(id).account().equals(approver);
    }

    public boolean canManage(String id, Identity user) {
        if (user.admin()) return true;
        return user.canSubmit() && db.queryForObject("""
                SELECT COUNT(*) FROM agent_run_subject s JOIN agent_run r ON r.run_id=s.run_id
                WHERE r.project_id=? AND r.environment=? AND s.run_id=? AND s.account=?
                """, Integer.class, info.projectId(), info.environment(), id, user.account()) > 0;
    }

    public static String interruption(ResponseStatusException e) {
        return switch (e.getStatusCode().value()) {
            case 429 -> "PROJECT_TOKEN_LIMIT_REACHED";
            case 503 -> "POLICY_UNAVAILABLE";
            default -> "POLICY_CHANGED";
        };
    }
}
