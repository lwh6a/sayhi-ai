package dev.sayhi.agent.hub.dao;

import dev.sayhi.agent.api.AuditPage;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.worker.ProjectProperties;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 审计流水只记白名单元数据，与对应状态同事务提交；不保存正文、附件、审批意见或凭据。 */
@Repository
public class RunAudit {
    private static final Pattern CODE = Pattern.compile("[A-Z0-9_]{1,48}");

    private final JdbcTemplate db;
    private final ProjectProperties settings;

    public RunAudit(JdbcTemplate db, ProjectProperties settings) {
        this.db = db;
        this.settings = settings;
    }

    /** 必须参与调用方事务，回滚即不留事件。原因码只接受固定格式，不写自由文本。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String runId, AuditPage.Action action, String actor, RunStatus status, Integer stepNo, String code) {
        String reason = code == null || code.isEmpty() ? null : code;
        if (reason != null && !CODE.matcher(reason).matches()) {
            throw new IllegalArgumentException("审计原因码只能是 1 到 48 位大写字母、数字或下划线");
        }
        db.update("""
                INSERT INTO agent_run_audit (run_id, occurred_at, action_name, actor, run_status, step_no, reason_code)
                VALUES (?,?,?,?,?,?,?)
                """, runId, System.currentTimeMillis(), action.name(), actor, status.name(), stepNo, reason);
    }

    /** 项目内游标查询：按 event_id 降序，before 为排他上界。身份由上层校验，这里不判断授权。 */
    @Transactional(readOnly = true)
    public AuditPage page(String runId, Long before, int limit) {
        if (limit < 1 || limit > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每页条数须在 1 到 200 之间");
        }
        if (before != null && before <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "游标必须是正数");
        }
        var params = new ArrayList<Object>();
        params.add(settings.projectId());
        params.add(settings.environment());
        StringBuilder sql = new StringBuilder("""
                SELECT a.event_id,a.run_id,a.occurred_at,a.action_name,a.actor,a.run_status,a.step_no,a.reason_code
                FROM agent_run_audit a JOIN agent_run r ON r.run_id=a.run_id
                WHERE r.project_id=? AND r.environment=?
                """);
        if (runId != null) {
            sql.append(" AND a.run_id=?");
            params.add(runId);
        }
        if (before != null) {
            sql.append(" AND a.event_id<?");
            params.add(before);
        }
        sql.append(" ORDER BY a.event_id DESC LIMIT ?");
        params.add(limit + 1);
        var rows = db.query(sql.toString(), (rs, n) -> new AuditPage.Item(rs.getLong("event_id"),
                rs.getString("run_id"), Instant.ofEpochMilli(rs.getLong("occurred_at")),
                AuditPage.Action.valueOf(rs.getString("action_name")), rs.getString("actor"),
                RunStatus.valueOf(rs.getString("run_status")), rs.getObject("step_no", Integer.class),
                rs.getString("reason_code")), params.toArray());
        boolean more = rows.size() > limit;
        var items = List.copyOf(more ? rows.subList(0, limit) : rows);
        return new AuditPage(items, more ? items.getLast().eventId() : null);
    }
}
