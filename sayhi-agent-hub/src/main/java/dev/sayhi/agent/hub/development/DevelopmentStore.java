package dev.sayhi.agent.hub.development;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.control.HubAccess.Source;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.worker.ProjectProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
class DevelopmentStore {
    enum Phase {
        DISCUSSION, ADOPT, KUN, CLAUDE, IMPLEMENT, REVIEW, CRITIQUE, PENDING, APPROVE, BUILT,
        PUBLISH, PUSHED, PR, SYNC, TRACKING, MERGED, CLOSED, REJECTED, STOPPED
    }

    record Job(String id, String key, String chat, String profile, String base, String target, String owner,
               Subject submitter, Phase phase, long revision, boolean busy, String problem, String reviewId,
               JsonNode board, JsonNode approval, long updatedAt, RunStatus status) {}

    record Event(long seq, long at, String actor, String phase, String action, String reviewId, String note) {}
    record Row(String id, String title, String phase, String status, boolean paused, long updatedAt, String source) {}

    private static final String FROM = """
             FROM hub_development d JOIN agent_run r ON r.run_id=d.run_id
             JOIN agent_run_subject s ON s.run_id=d.run_id
             WHERE r.project_id=? AND r.environment=?
            """;
    private static final String SELECT = "SELECT d.*, r.request_id, r.status, s.source_kind, s.source_id, s.account " + FROM;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String project;
    private final String environment;

    DevelopmentStore(JdbcTemplate db, ObjectMapper json, ProjectProperties settings) {
        this.db = db;
        this.json = json;
        this.project = settings.projectId();
        this.environment = settings.environment();
    }

    void create(String id, String chat, String fingerprint, String base, String target, String actor) {
        long now = System.currentTimeMillis();
        db.update("""
                INSERT INTO hub_development(run_id,chat_scope,profile_sha,base_sha,target_branch,phase,due_at,updated_at)
                VALUES (?,?,?,?,?,'DISCUSSION',?,?)
                """, id, chat, fingerprint, base, target, now, now);
        event(id, now, actor, Phase.DISCUSSION, "SUBMIT", null, null);
    }

    Optional<Job> byKey(String key) {
        return db.query(SELECT + " AND r.request_id=?", this::read, project, environment, key).stream().findFirst();
    }

    boolean taken(String key) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM agent_run WHERE project_id=? AND environment=? AND request_id=?
                """, Integer.class, project, environment, key) > 0;
    }

    Job get(String id) {
        return db.query(SELECT + " AND d.run_id=?", this::read, project, environment, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该开发任务"));
    }

    String inChat(String chat, String prefix) {
        if (chat == null || prefix == null || !prefix.matches("[a-f0-9]{8}|[a-f0-9-]{36}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请使用 8 位短编号或完整任务编号");
        }
        var ids = db.queryForList("SELECT d.run_id " + FROM + " AND d.chat_scope=? AND d.run_id LIKE ? LIMIT 2",
                String.class, project, environment, chat, prefix + "%");
        if (ids.size() != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本群没有唯一匹配，请使用完整任务编号");
        return ids.getFirst();
    }

    List<Row> list(int offset) {
        return db.query("""
                SELECT d.run_id, LEFT(r.message,100), d.phase, r.status, d.problem, d.updated_at, s.source_kind
                """ + FROM + " ORDER BY r.seq DESC LIMIT 21 OFFSET ?", (rs, i) -> new Row(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5) != null,
                rs.getLong(6), rs.getString(7)), project, environment, offset);
    }

    List<Event> events(String id) {
        return db.query("""
                SELECT event_id,occurred_at,actor,phase,action_name,review_id,note
                FROM hub_development_event WHERE run_id=?
                UNION ALL
                SELECT 0, a.occurred_at, a.actor, 'DISCUSSION',
                       CASE WHEN a.action_name='APPROVE' THEN 'ALLOW' ELSE 'DENY' END, NULL, p.decision_note
                FROM agent_run_audit a JOIN agent_run_policy p ON p.run_id=a.run_id
                WHERE a.run_id=? AND a.action_name IN ('APPROVE','REJECT')
                ORDER BY occurred_at, event_id
                """, (rs, i) -> new Event(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7)), id, id);
    }

    List<Job> interrupted() {
        return db.query(SELECT + " AND d.processing=TRUE", this::read, project, environment);
    }

    Optional<Job> next() {
        return db.query(SELECT + """
                 AND d.processing=FALSE AND d.due_at<=?
                 AND (d.phase<>'DISCUSSION' OR r.status IN ('SUCCEEDED','INTERRUPTED','FAILED','REJECTED','CANCELLED'))
                 ORDER BY d.due_at, r.seq LIMIT 1
                """, this::read, project, environment, System.currentTimeMillis()).stream().findFirst();
    }

    boolean claim(Job job) {
        return db.update("""
                UPDATE hub_development SET processing=TRUE
                WHERE run_id=? AND revision=? AND processing=FALSE
                """, job.id(), job.revision()) == 1;
    }

    // 任务和审计事件同事务提交。网络、Git 和模型调用都在事务之外。
    @Transactional
    public void advance(Job job, Phase next, Long due, String reviewId, JsonNode board, String problem) {
        long now = System.currentTimeMillis();
        update(job, true, next, due, reviewId, board, job.approval(), problem, now);
        if (problem != null || job.phase() != next) {
            event(job.id(), now, "hub", next, problem == null ? "ADVANCE" : "PAUSE", reviewId, problem);
        }
    }

    @Transactional
    public void decide(Job job, Phase next, String actor, String action, JsonNode approval, String note) {
        long now = System.currentTimeMillis();
        Long due = switch (next) {
            case REJECTED, STOPPED, BUILT, PUSHED -> null;
            default -> now;
        };
        update(job, false, next, due, job.reviewId(), job.board(), approval, null, now);
        event(job.id(), now, actor, next, action, job.reviewId(), note);
    }

    private void update(Job job, boolean processing, Phase next, Long due, String reviewId, JsonNode board,
                        JsonNode approval, String problem, long now) {
        int changed = db.update("""
                UPDATE hub_development SET phase=?,revision=revision+1,processing=FALSE,due_at=?,review_id=?,board=?,
                    approval=?,problem=?,updated_at=? WHERE run_id=? AND revision=? AND processing=?
                """, next.name(), due, reviewId, board.toString(), approval.toString(), problem, now,
                job.id(), job.revision(), processing);
        if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "开发进度已变化，请刷新核对");
    }

    private void event(String id, long time, String actor, Phase phase, String action, String reviewId, String note) {
        db.update("""
                INSERT INTO hub_development_event(run_id,occurred_at,actor,phase,action_name,review_id,note)
                VALUES (?,?,?,?,?,?,?)
                """, id, time, actor, phase.name(), action, reviewId, note);
    }

    private Job read(ResultSet rs, int row) throws SQLException {
        var subject = new Subject(Source.valueOf(rs.getString("source_kind")), rs.getString("source_id"));
        return new Job(rs.getString("run_id"), rs.getString("request_id"), rs.getString("chat_scope"),
                rs.getString("profile_sha"), rs.getString("base_sha"), rs.getString("target_branch"),
                rs.getString("account"), subject, Phase.valueOf(rs.getString("phase")), rs.getLong("revision"),
                rs.getBoolean("processing"), rs.getString("problem"), rs.getString("review_id"),
                object(rs.getString("board")), object(rs.getString("approval")), rs.getLong("updated_at"),
                RunStatus.valueOf(rs.getString("status")));
    }

    private JsonNode object(String value) {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("开发记录不可读");
        }
    }

    // 在受理任务的事务里把原消息转为待回复。身份查询和 Git 检查已在事务外完成。
    void bindFeishu(String scope, String messageId, String sender, String runId) {
        int changed = db.update("""
                UPDATE hub_feishu_message SET delivery='DEVELOP',content=NULL,run_id=?,notice=NULL,attempts=0,next_at=?
                WHERE scope_key=? AND message_id=? AND sender_id=? AND delivery='NEW' AND run_id IS NULL
                """, runId, System.currentTimeMillis(), scope, messageId, sender);
        if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "飞书原消息已变化");
    }
}
