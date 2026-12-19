package dev.sayhi.agent.hub.control;

import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.api.control.HubOverview;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OverviewQuery {
    private final JdbcTemplate db;
    private final RunPolicies policies;

    public OverviewQuery(JdbcTemplate db, RunPolicies policies) {
        this.db = db;
        this.policies = policies;
    }

    @Transactional(readOnly = true)
    public HubOverview load() {
        var info = policies.info();
        var counts = new EnumMap<RunStatus, Long>(RunStatus.class);
        db.query("""
                SELECT status,COUNT(*) FROM agent_run WHERE project_id=? AND environment=? GROUP BY status
                """, rs -> {
            counts.put(RunStatus.valueOf(rs.getString(1)), rs.getLong(2));
        }, info.projectId(), info.environment());

        // 只汇总步骤增量，避免把跨轮次的会话累计重复计入成本。
        var usage = db.query("""
                SELECT s.role_name,s.provider,s.model_name,COUNT(*),SUM(s.input_tokens),SUM(s.output_tokens),
                       SUM(s.cache_read),SUM(s.cache_write),
                       SUM(CASE WHEN s.usage_state IN ('FINAL','NOT_SENT') THEN 0 ELSE 1 END)
                FROM agent_step s JOIN agent_run r ON r.run_id=s.run_id
                WHERE r.project_id=? AND r.environment=?
                GROUP BY s.role_name,s.provider,s.model_name ORDER BY s.role_name,s.provider,s.model_name
                """, (rs, row) -> new HubOverview.Usage(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getLong(4), new TokenUsage(rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8)), rs.getLong(9)),
                info.projectId(), info.environment());
        var tasks = tasks(true);
        tasks.addAll(tasks(false));
        return new HubOverview(info, counts, tasks, usage);
    }

    // 审批和执行中的任务始终可见。历史列表只取最近 50 轮，完整历史通过话题查询。
    private List<HubOverview.Task> tasks(boolean active) {
        var info = policies.info();
        String filter = active ? "IN ('PENDING_APPROVAL','QUEUED','RUNNING','WAITING_USER') ORDER BY r.seq DESC"
                : "NOT IN ('PENDING_APPROVAL','QUEUED','RUNNING','WAITING_USER') ORDER BY r.seq DESC LIMIT 50";
        return db.query("""
                SELECT r.run_id,r.thread_id,r.run_type,r.role_name,r.status,
                       r.created_at,p.submitted_by,p.decided_by,p.decided_at,p.decision_note,p.models,p.run_token_limit,
                       (SELECT COUNT(*) FROM agent_step WHERE run_id=r.run_id
                        AND (usage_state IS NULL OR usage_state NOT IN ('FINAL','NOT_SENT'))) AS unconfirmed_steps,
                       (SELECT COALESCE(SUM(input_tokens+output_tokens+cache_read+cache_write),0)
                        FROM agent_step WHERE run_id=r.run_id) AS tokens
                FROM agent_run r LEFT JOIN agent_run_policy p ON p.run_id=r.run_id
                WHERE r.project_id=? AND r.environment=? AND r.status
                """ + filter, (rs, row) -> {
            Long decisionTime = rs.getObject("decided_at", Long.class);
            return new HubOverview.Task(rs.getString("run_id"), rs.getString("thread_id"), "任务 " + rs.getString("run_id").substring(0, 8),
                    RunType.valueOf(rs.getString("run_type")), rs.getString("role_name"),
                    RunStatus.valueOf(rs.getString("status")), Instant.ofEpochMilli(rs.getLong("created_at")),
                    rs.getString("submitted_by"), rs.getString("decided_by"),
                    decisionTime == null ? null : Instant.ofEpochMilli(decisionTime), rs.getString("decision_note"),
                    rs.getLong("tokens"), policies.readModels(rs.getString("models")), rs.getLong("run_token_limit"),
                    rs.getLong("unconfirmed_steps"));
        }, info.projectId(), info.environment());
    }
}
