package dev.sayhi.agent.hub.dao;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.AttachmentInfo;
import dev.sayhi.agent.api.CollabInfo;
import dev.sayhi.agent.api.CollabState;
import dev.sayhi.agent.api.DiscussionInfo;
import dev.sayhi.agent.api.DiscussionTurn;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunPage;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunSummary;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SessionInfo;
import dev.sayhi.agent.api.StepResult;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.api.UsageReport;
import dev.sayhi.agent.api.UsageState;
import dev.sayhi.agent.worker.ProjectProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class RunRepository {
    private final JdbcTemplate db;
    private final ProjectProperties settings;
    private final ObjectMapper json;

    public RunRepository(JdbcTemplate db, ProjectProperties settings, ObjectMapper json) {
        this.db = db;
        this.settings = settings;
        this.json = json;
    }

    /** 任务标题可能含需求正文，只给已取得本项目授权的客户端。 */
    public Map<String, String> titles(List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        if (ids.size() > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "一次最多查询 200 个标题");
        var result = new HashMap<String, String>();
        new NamedParameterJdbcTemplate(db).query("""
                SELECT run_id, SUBSTRING(message,1,80) AS title FROM agent_run
                WHERE project_id=:project AND environment=:environment AND run_id IN (:ids)
                """, Map.of("project", settings.projectId(), "environment", settings.environment(), "ids", ids),
                rs -> { result.put(rs.getString("run_id"), rs.getString("title")); });
        return result;
    }

    @Transactional(readOnly = true)
    public RunDetail getRun(String id) {
        var runs = db.query("""
                SELECT r.*,p.submitted_by,p.run_token_limit,e.execution_id,e.stop_by,e.stop_at FROM agent_run r
                LEFT JOIN agent_run_policy p ON p.run_id=r.run_id
                LEFT JOIN agent_run_execution e ON e.run_id=r.run_id
                WHERE r.run_id=? AND r.project_id=? AND r.environment=?
                """, (rs, n) -> detail(rs), id, settings.projectId(), settings.environment());
        if (runs.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        }
        return runs.getFirst();
    }

    private RunDetail detail(ResultSet rs) throws SQLException {
        String id = rs.getString("run_id");
        var steps = db.query("""
                SELECT s.*,t.phase,t.reply_to,t.ask_role,t.question FROM agent_step s
                LEFT JOIN agent_discussion_turn t ON t.run_id=s.run_id AND t.step_no=s.step_no
                WHERE s.run_id=? ORDER BY s.step_no
                """, this::step, id);
        var type = RunType.valueOf(rs.getString("run_type"));
        TokenUsage total = steps.stream().map(StepResult::usage).reduce(TokenUsage.ZERO, TokenUsage::plus);
        return new RunDetail(id, rs.getString("thread_id"), rs.getString("request_id"),
                type, rs.getString("role_name"), rs.getString("message"),
                RunStatus.valueOf(rs.getString("status")), rs.getString("project_id"), rs.getString("environment"),
                rs.getString("code_sha"), rs.getString("agent_sha"), rs.getString("config_hash"),
                rs.getString("pi_version"), time(rs, "created_at"), time(rs, "started_at"),
                time(rs, "finished_at"), rs.getString("failure"), steps, total,
                db.query("SELECT * FROM agent_attachment WHERE run_id=? ORDER BY file_no", this::attachment, id),
                type == RunType.DISCUSS ? discussion(id, steps) : null,
                type == RunType.COLLAB ? collab(id) : null,
                rs.getString("submitted_by"), rs.getLong("run_token_limit"),
                rs.getString("execution_id"), rs.getString("stop_by"), time(rs, "stop_at"));
    }

    /** 协作状态按 run 一行保存，读取时直接反序列化；非协作轮没有这一行。 */
    private CollabInfo collab(String id) {
        var rows = db.query("""
                SELECT c.state_json,c.state_version,c.frozen_at,c.approval_required,p.submitted_by
                FROM agent_collab c JOIN agent_run_policy p ON c.run_id=p.run_id WHERE c.run_id=?
                """,
                (rs, n) -> {
                    try {
                        CollabState state = json.readValue(rs.getString("state_json"), CollabState.class);
                        return CollabInfo.of(rs.getInt("state_version"), rs.getObject("frozen_at") != null,
                                rs.getBoolean("approval_required"), rs.getString("submitted_by"), state);
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("无法读取协作状态", e);
                    }
                }, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private AttachmentInfo attachment(ResultSet rs, int row) throws SQLException {
        return new AttachmentInfo(rs.getString("run_id"), rs.getInt("file_no"), rs.getString("file_name"),
                rs.getLong("size_bytes"), rs.getInt("char_count"));
    }

    /** 排在当前消息之后的文件即便已入队，也不能提前交给模型；已撤回的轮次不再进入后续模型输入。 */
    public List<AttachmentInfo> conversationFiles(String runId) {
        return db.query("""
                SELECT a.* FROM agent_attachment a
                JOIN agent_run r ON r.run_id=a.run_id
                JOIN agent_run current_run ON current_run.thread_id=r.thread_id
                WHERE current_run.run_id=? AND current_run.project_id=? AND current_run.environment=?
                  AND r.status NOT IN ('PENDING_APPROVAL','REJECTED','CANCELLED')
                  AND r.seq<=current_run.seq AND r.code_sha=current_run.code_sha
                  AND r.agent_sha=current_run.agent_sha AND r.config_hash=current_run.config_hash
                ORDER BY r.seq, a.file_no
                """, this::attachment, runId, settings.projectId(), settings.environment());
    }

    private StepResult step(ResultSet rs, int row) throws SQLException {
        TokenUsage usage = new TokenUsage(rs.getLong("input_tokens"), rs.getLong("output_tokens"),
                rs.getLong("cache_read"), rs.getLong("cache_write"));
        String phase = rs.getString("phase");
        var question = rs.getString("ask_role") == null ? null
                : new DiscussionTurn.Question(rs.getString("ask_role"), rs.getString("question"));
        var turn = phase == null ? null : new DiscussionTurn(DiscussionTurn.Phase.valueOf(phase),
                rs.getObject("reply_to", Integer.class), question);
        String state = rs.getString("usage_state");
        return new StepResult(rs.getInt("step_no"), rs.getString("role_name"), rs.getString("session_id"),
                RunStatus.valueOf(rs.getString("status")), rs.getString("provider"), rs.getString("model_name"),
                rs.getString("prompt"), rs.getString("answer"), rs.getInt("model_calls"), rs.getInt("tool_calls"),
                rs.getInt("failed_tools"), rs.getInt("compactions"), usage, rs.getLong("previous_tokens"),
                rs.getLong("session_tokens"), time(rs, "started_at"), time(rs, "finished_at"), rs.getString("failure"),
                turn, state == null ? UsageState.UNKNOWN : UsageState.valueOf(state));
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
                SELECT r.seq,r.message,s.role_name,s.answer,t.ask_role,t.question FROM agent_run r
                JOIN agent_step s ON s.run_id=r.run_id
                LEFT JOIN agent_discussion_turn t ON t.run_id=s.run_id AND t.step_no=s.step_no
                WHERE r.thread_id=? AND r.seq < (SELECT seq FROM agent_run WHERE run_id=?)
                  AND r.code_sha=? AND r.agent_sha=? AND r.config_hash=?
                  AND r.status<>'CANCELLED'
                  AND s.role_name<>? AND s.status='SUCCEEDED'
                ORDER BY r.seq DESC,s.step_no DESC LIMIT 8
                """, (rs, n) -> {
                    String answer = rs.getString("answer");
                    if (rs.getString("ask_role") != null) {
                        answer += "\n向 " + rs.getString("ask_role") + " 提问：" + rs.getString("question");
                    }
                    return new Exchange(rs.getLong(1), rs.getString(2), rs.getString(3), answer);
                },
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

    /** 提问所在步骤即问题编号。只有成功答复才移出队列，汇总本身不代表解决了遗留问题。 */
    private DiscussionInfo discussion(String id, List<StepResult> steps) {
        var pending = new ArrayList<Integer>();
        String conclusion = null;
        for (var step : steps) {
            if (step.status() != RunStatus.SUCCEEDED) continue;
            var turn = step.turn();
            if (turn.replyTo() != null) pending.remove(turn.replyTo());
            if (turn.question() != null) pending.add(step.stepNo());
            if (turn.phase() == DiscussionTurn.Phase.SUMMARY) conclusion = step.answer();
        }
        String summary = conclusion;
        return db.queryForObject("SELECT reply_limit,summary_requested FROM agent_discussion WHERE run_id=?",
                (rs, n) -> new DiscussionInfo(rs.getInt(1), rs.getBoolean(2), pending, summary), id);
    }

    /** 一次查询取摘要和分页游标。按提交人筛选不代表具有补答、审批或撤回权限。 */
    public RunPage listRuns(boolean mine, String account, RunStatus status, Long cursor, int limit) {
        record Row(long seq, RunPage.Item item) {}
        var params = new HashMap<String, Object>();
        params.put("project", settings.projectId());
        params.put("environment", settings.environment());
        var statuses = status == null ? RunPage.STATUSES : List.of(status);
        params.put("statuses", statuses.stream().map(RunStatus::name).toList());
        params.put("cursor", cursor);
        params.put("account", account);
        params.put("size", limit + 1);
        String sql = """
                SELECT r.seq,r.run_id,r.thread_id,r.run_type,r.status,r.created_at FROM agent_run r
                %s
                WHERE r.project_id=:project AND r.environment=:environment
                  AND r.status IN (:statuses) %s
                ORDER BY r.seq DESC LIMIT :size
                """.formatted(submitterJoin(mine),
                cursor == null ? "" : "AND r.seq<:cursor");
        var rows = new NamedParameterJdbcTemplate(db).query(sql, params, (rs, n) -> new Row(
                rs.getLong("seq"), new RunPage.Item(rs.getString("run_id"),
                rs.getString("thread_id"), RunType.valueOf(rs.getString("run_type")),
                RunStatus.valueOf(rs.getString("status")), time(rs, "created_at"))));
        boolean more = rows.size() > limit;
        var page = more ? rows.subList(0, limit) : rows;
        return new RunPage(page.stream().map(Row::item).toList(),
                more ? Long.toString(page.getLast().seq()) : null);
    }

    /** 按步骤开始时间汇总增量。空状态在分组前归为 UNKNOWN，保留旧记录的数值。 */
    public UsageReport usage(long from, long to, boolean mine, String account) {
        var params = Map.of("project", settings.projectId(), "environment", settings.environment(),
                "from", from, "to", to, "account", account);
        String sql = """
                SELECT NULLIF(s.role_name,'') AS step_role, NULLIF(s.provider,'') AS step_provider,
                       NULLIF(s.model_name,'') AS step_model, COALESCE(NULLIF(s.usage_state,''),'UNKNOWN') AS metering,
                       COUNT(*),SUM(s.input_tokens),SUM(s.output_tokens),SUM(s.cache_read),SUM(s.cache_write)
                FROM agent_step s JOIN agent_run r ON r.run_id=s.run_id
                %s
                WHERE r.project_id=:project AND r.environment=:environment
                  AND s.started_at>=:from AND s.started_at<:to
                GROUP BY step_role,step_provider,step_model,metering
                ORDER BY step_role,step_provider,step_model,metering
                """.formatted(submitterJoin(mine));
        var groups = new NamedParameterJdbcTemplate(db).query(sql, params, (rs, n) ->
                new UsageReport.Group(rs.getString(1), rs.getString(2), rs.getString(3),
                        UsageState.valueOf(rs.getString(4)), rs.getLong(5),
                        new TokenUsage(rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9))));
        long steps = 0;
        long finalSteps = 0;
        long unconfirmedSteps = 0;
        long notSentSteps = 0;
        TokenUsage confirmed = TokenUsage.ZERO;
        TokenUsage unconfirmed = TokenUsage.ZERO;
        for (var group : groups) {
            steps += group.steps();
            switch (group.usageState()) {
                case FINAL -> {
                    finalSteps += group.steps();
                    confirmed = confirmed.plus(group.tokens());
                }
                case NOT_SENT -> notSentSteps += group.steps();
                default -> {
                    unconfirmedSteps += group.steps();
                    unconfirmed = unconfirmed.plus(group.tokens());
                }
            }
        }
        return new UsageReport(from, to, System.currentTimeMillis(), mine ? "mine" : "activity",
                steps, finalSteps, unconfirmedSteps, notSentSteps, confirmed, unconfirmed, List.copyOf(groups));
    }

    private String submitterJoin(boolean mine) {
        return mine ? "JOIN agent_run_policy p ON p.run_id=r.run_id AND p.submitted_by=:account" : "";
    }
}
