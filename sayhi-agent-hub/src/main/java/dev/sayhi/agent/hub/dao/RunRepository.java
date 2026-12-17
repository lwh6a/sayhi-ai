package dev.sayhi.agent.hub.dao;

import dev.sayhi.agent.api.AttachmentInfo;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunSummary;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SessionInfo;
import dev.sayhi.agent.api.StepResult;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.worker.ProjectProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class RunRepository {
    private final JdbcTemplate db;
    private final ProjectProperties settings;

    public RunRepository(JdbcTemplate db, ProjectProperties settings) {
        this.db = db;
        this.settings = settings;
    }

    @Transactional(readOnly = true)
    public RunDetail getRun(String id) {
        var runs = db.query("""
                SELECT * FROM agent_run WHERE run_id=? AND project_id=? AND environment=?
                """, (rs, n) -> detail(rs), id, settings.projectId(), settings.environment());
        if (runs.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        }
        return runs.getFirst();
    }

    private RunDetail detail(ResultSet rs) throws SQLException {
        String id = rs.getString("run_id");
        var steps = db.query("SELECT * FROM agent_step WHERE run_id=? ORDER BY step_no", this::step, id);
        TokenUsage total = steps.stream().map(StepResult::usage).reduce(TokenUsage.ZERO, TokenUsage::plus);
        return new RunDetail(id, rs.getString("thread_id"), rs.getString("request_id"),
                RunType.valueOf(rs.getString("run_type")), rs.getString("role_name"), rs.getString("message"),
                RunStatus.valueOf(rs.getString("status")), rs.getString("project_id"), rs.getString("environment"),
                rs.getString("code_sha"), rs.getString("agent_sha"), rs.getString("config_hash"),
                rs.getString("pi_version"), time(rs, "created_at"), time(rs, "started_at"),
                time(rs, "finished_at"), rs.getString("failure"), steps, total,
                db.query("SELECT * FROM agent_attachment WHERE run_id=? ORDER BY file_no", this::attachment, id));
    }

    private AttachmentInfo attachment(ResultSet rs, int row) throws SQLException {
        return new AttachmentInfo(rs.getString("run_id"), rs.getInt("file_no"), rs.getString("file_name"),
                rs.getLong("size_bytes"), rs.getInt("char_count"));
    }

    /** 排在当前消息之后的文件即便已入队，也不能提前交给模型。 */
    public List<AttachmentInfo> conversationFiles(String runId) {
        return db.query("""
                SELECT a.* FROM agent_attachment a
                JOIN agent_run r ON r.run_id=a.run_id
                JOIN agent_run current_run ON current_run.thread_id=r.thread_id
                WHERE current_run.run_id=? AND current_run.project_id=? AND current_run.environment=?
                  AND r.status NOT IN ('PENDING_APPROVAL','REJECTED')
                  AND r.seq<=current_run.seq AND r.code_sha=current_run.code_sha
                  AND r.agent_sha=current_run.agent_sha AND r.config_hash=current_run.config_hash
                ORDER BY r.seq, a.file_no
                """, this::attachment, runId, settings.projectId(), settings.environment());
    }

    private StepResult step(ResultSet rs, int row) throws SQLException {
        TokenUsage usage = new TokenUsage(rs.getLong("input_tokens"), rs.getLong("output_tokens"),
                rs.getLong("cache_read"), rs.getLong("cache_write"));
        return new StepResult(rs.getInt("step_no"), rs.getString("role_name"), rs.getString("session_id"),
                RunStatus.valueOf(rs.getString("status")), rs.getString("provider"), rs.getString("model_name"),
                rs.getString("prompt"), rs.getString("answer"), rs.getInt("model_calls"), rs.getInt("tool_calls"),
                rs.getInt("failed_tools"), rs.getInt("compactions"), usage, rs.getLong("previous_tokens"),
                rs.getLong("session_tokens"), time(rs, "started_at"), time(rs, "finished_at"), rs.getString("failure"));
    }

    public List<ThreadSummary> threads() {
        return db.query("""
                SELECT * FROM agent_thread WHERE project_id=? AND environment=? ORDER BY updated_at DESC
                """, this::threadSummary, settings.projectId(), settings.environment());
    }

    public ThreadSummary requireThread(String id) {
        var rows = db.query("""
                SELECT * FROM agent_thread WHERE thread_id=? AND project_id=? AND environment=?
                """, this::threadSummary, id, settings.projectId(), settings.environment());
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "话题不存在");
        }
        return rows.getFirst();
    }

    @Transactional(readOnly = true)
    public ThreadDetail thread(String id) {
        ThreadSummary thread = requireThread(id);
        var sessions = db.query("""
                SELECT * FROM agent_session WHERE thread_id=? ORDER BY updated_at
                """, (rs, n) -> new SessionInfo(rs.getString("session_id"), rs.getString("role_name"),
                rs.getInt("exchanges"), rs.getLong("session_tokens"), rs.getBoolean("active"),
                time(rs, "updated_at")), id);
        var runs = db.query("""
                SELECT * FROM agent_run WHERE thread_id=? ORDER BY seq DESC
                """, (rs, n) -> new RunSummary(rs.getString("run_id"), id, RunType.valueOf(rs.getString("run_type")),
                rs.getString("role_name"), rs.getString("message"), RunStatus.valueOf(rs.getString("status")),
                time(rs, "created_at")), id);
        return new ThreadDetail(thread, sessions, runs);
    }

    /** 本角色由 Pi 恢复原会话。跨角色只交接用户问题和公开答复，不传递工具结果或私有会话。 */
    public String handoff(RunDetail run, String role) {
        record Exchange(long seq, String question, String role, String answer) {}
        var replies = db.query("""
                SELECT r.seq,r.message,s.role_name,s.answer FROM agent_run r
                JOIN agent_step s ON s.run_id=r.run_id
                WHERE r.thread_id=? AND r.seq < (SELECT seq FROM agent_run WHERE run_id=?)
                  AND r.code_sha=? AND r.agent_sha=? AND r.config_hash=?
                  AND s.role_name<>? AND s.status='SUCCEEDED'
                ORDER BY r.seq DESC,s.step_no DESC LIMIT 8
                """, (rs, n) -> new Exchange(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                run.threadId(), run.runId(), run.codeSha(), run.agentSha(), run.configHash(), role);
        Collections.reverse(replies);
        StringBuilder history = new StringBuilder();
        long last = -1;
        for (var reply : replies) {
            if (reply.seq() != last) {
                history.append("\n用户问题\n").append(reply.question()).append('\n');
                last = reply.seq();
            }
            history.append(reply.role()).append(" 回复\n").append(reply.answer()).append('\n');
        }
        return history.length() <= 12000 ? history.toString() : "…前文已省略\n" + history.substring(history.length() - 12000);
    }

    private ThreadSummary threadSummary(ResultSet rs, int row) throws SQLException {
        return new ThreadSummary(rs.getString("thread_id"), rs.getString("title"), rs.getBoolean("closed"),
                time(rs, "updated_at"));
    }

    private Instant time(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : Instant.ofEpochMilli(value);
    }
}
