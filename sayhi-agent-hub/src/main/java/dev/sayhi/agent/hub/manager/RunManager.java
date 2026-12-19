package dev.sayhi.agent.hub.manager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.AuditPage.Action;
import dev.sayhi.agent.api.CollabReceipt;
import dev.sayhi.agent.api.CollabState;
import dev.sayhi.agent.api.CollabState.QuestionStatus;
import dev.sayhi.agent.api.DiscussionTurn;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.UsageState;
import dev.sayhi.agent.api.control.ApprovalDecision;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess.Identity;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.hub.business.DocumentReader.Document;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunAudit;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.job.Routine.Trigger;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.RunWorker.CollabCall;
import dev.sayhi.agent.worker.RunWorker.CollabResult;
import dev.sayhi.agent.worker.RunWorker.CollabStep;
import dev.sayhi.agent.worker.StepRecorder;
import dev.sayhi.agent.worker.StepRecorder.Progress;
import dev.sayhi.agent.worker.StepRecorder.Session;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** 只在领取和提交结果时持有事务，不让模型等待时间占用数据库连接。 */
@Service
@Transactional
public class RunManager implements StepRecorder {
    private final JdbcTemplate db;
    private final RunRepository repository;
    private final ProjectProperties settings;
    private final WorkspaceProvider workspace;
    private final RunPolicies policies;
    private final ObjectMapper json;
    private final RunAudit audit;
    private final TransactionTemplate transactions;

    public RunManager(JdbcTemplate db, RunRepository repository, ProjectProperties settings,
                      WorkspaceProvider workspace, RunPolicies policies, ObjectMapper json, RunAudit audit,
                      TransactionTemplate transactions) {
        this.db = db;
        this.repository = repository;
        this.settings = settings;
        this.workspace = workspace;
        this.policies = policies;
        this.json = json;
        this.audit = audit;
        this.transactions = transactions;
    }

    public RunAccepted submit(SubmitRunRequest request, String hash, List<Document> files, Subject subject,
                              ExecutionPolicy policy, Trigger trigger) {
        var existing = db.query("""
                SELECT run_id,thread_id,status,payload_hash FROM agent_run
                WHERE project_id=? AND environment=? AND request_id=?
                """, (rs, n) -> {
            if (!hash.equals(rs.getString("payload_hash"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "requestId 已用于其他内容");
            }
            return accepted(rs.getString("run_id"), rs.getString("thread_id"), RunStatus.valueOf(rs.getString("status")));
        }, settings.projectId(), settings.environment(), request.requestId());
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }

        policies.check(policy);
        RunStatus status = policy.approvalRequired() ? RunStatus.PENDING_APPROVAL : RunStatus.QUEUED;
        long now = System.currentTimeMillis();
        String thread = request.threadId();
        if (thread == null || thread.isBlank()) {
            thread = UUID.randomUUID().toString();
            String title = request.message().lines().findFirst().orElse("").strip();
            db.update("""
                    INSERT INTO agent_thread(thread_id,project_id,environment,title,updated_at) VALUES (?,?,?,?,?)
                    """, thread, settings.projectId(), settings.environment(), title.substring(0, Math.min(80, title.length())), now);
        } else {
            if (repository.requireThread(thread).closed()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "话题已关闭，请新建话题");
            }
            lockThread(thread);
            if (frozenThread(thread)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "话题内的协作轮尚未结束，请先补答或终止");
            }
            if (db.queryForObject("SELECT COUNT(*) FROM agent_run WHERE thread_id=? AND status='PENDING_APPROVAL'",
                    Integer.class, thread) > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "话题内有待审批的消息，请先处理审批");
            }
            db.update("UPDATE agent_thread SET updated_at=? WHERE thread_id=?", now, thread);
        }
        String runId = UUID.randomUUID().toString();
        var version = workspace.revision();
        db.update("""
                INSERT INTO agent_run(run_id,thread_id,project_id,environment,request_id,payload_hash,run_type,
                    role_name,message,status,code_sha,agent_sha,config_hash,pi_version,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, runId, thread, settings.projectId(), settings.environment(), request.requestId(), hash,
                request.type().name(), request.role(), request.message(), status.name(), version.codeSha(), version.agentSha(),
                policies.configHash(policy.models()), version.piVersion(), now);
        long limit = settings.runTokenLimit();
        if (request.runTokenLimit() != null && (limit == 0 || request.runTokenLimit() < limit)) {
            limit = request.runTokenLimit();
        }
        policies.save(runId, subject, policy, limit);
        audit.append(runId, Action.SUBMIT, policy.actor(), status, null, subject.source().name());
        if (trigger != null) {
            int changed = db.update("""
                    UPDATE hub_routine SET last_run=?,last_at=?,last_result='已受理'
                    WHERE project_id=? AND environment=? AND routine_name=? AND enabled=TRUE AND trigger_kind=?
                      AND notify_group=?
                    """, runId, now, settings.projectId(), settings.environment(), trigger.name(), trigger.kind().name(),
                    trigger.destination() != null);
            if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "此任务已停用或变更");
            db.update("""
                    INSERT INTO hub_trigger_run(run_id,routine_name,trigger_kind,fired_at,delivery,destination)
                    VALUES (?,?,?,?,?,?)
                    """, runId, trigger.name(), trigger.kind().name(), now,
                    trigger.destination() == null ? "LOCAL" : "PENDING", trigger.destination());
        }
        if (request.type() == RunType.DISCUSS) {
            db.update("INSERT INTO agent_discussion(run_id,reply_limit) VALUES (?,?)",
                    runId, settings.discussionReplyLimit());
        }
        if (request.type() == RunType.COLLAB) {
            // 协作状态按 run 保存为一行有界 JSON，任务图与限额由 CollabEngine 在内存中裁决。
            db.update("""
                    INSERT INTO agent_collab(run_id,state_version,approval_required,frozen_at,updated_at,state_json)
                    VALUES (?,0,?,NULL,?,?)
                    """, runId, policy.approvalRequired(), now, writeState(CollabEngine.initial()));
        }
        int fileNo = 0;
        for (Document file : files) {
            saveAttachment(runId, ++fileNo, file);
        }
        return accepted(runId, thread, status);
    }

    private void saveAttachment(String runId, int fileNo, Document file) {
        // 文件名只用来展示，实际路径由服务端生成。角色只接触提取后的纯文本。
        var path = workspace.attachment(runId, fileNo);
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.text(), StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new UncheckedIOException("无法保存附件正文", e);
        }
        db.update("""
                INSERT INTO agent_attachment(run_id,file_no,file_name,size_bytes,char_count)
                VALUES (?,?,?,?,?)
                """, runId, fileNo, file.name(), file.size(), file.text().length());
    }

    private RunAccepted accepted(String id, String thread, RunStatus status) {
        return new RunAccepted(id, thread, status, "/api/v1/runs/" + id);
    }

    public void closeThread(String thread) {
        repository.requireThread(thread);
        int pending = db.queryForObject("""
                SELECT COUNT(*) FROM agent_run WHERE thread_id=?
                  AND status IN ('PENDING_APPROVAL','QUEUED','RUNNING','WAITING_USER')
                """, Integer.class, thread);
        if (pending != 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请等待话题内的任务结束");
        }
        db.update("UPDATE agent_thread SET closed=TRUE,updated_at=? WHERE thread_id=?", System.currentTimeMillis(), thread);
        db.update("UPDATE agent_session SET active=FALSE WHERE thread_id=?", thread);
    }

    private void lockThread(String thread) {
        db.queryForObject("SELECT thread_id FROM agent_thread WHERE thread_id=? FOR UPDATE", String.class, thread);
    }

    /** 协作轮从首次领取起独占整个话题，直到进入终态。等待补答和重新排队期间同样冻结。 */
    private boolean frozenThread(String thread) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM agent_collab c JOIN agent_run r ON r.run_id=c.run_id
                WHERE r.thread_id=? AND c.frozen_at IS NOT NULL AND r.status IN ('QUEUED','RUNNING','WAITING_USER')
                """, Integer.class, thread) > 0;
    }

    public String claim() {
        // 跳过被同话题其他冻结轮挡住的任务：留在队列里，不领取后再拒绝。
        var queued = db.queryForList("""
                SELECT r.run_id FROM agent_run r
                WHERE r.project_id=? AND r.environment=? AND r.status='QUEUED'
                  AND NOT EXISTS (SELECT 1 FROM agent_collab c JOIN agent_run f ON f.run_id=c.run_id
                                  WHERE f.thread_id=r.thread_id AND c.frozen_at IS NOT NULL AND c.run_id<>r.run_id
                                    AND f.status IN ('QUEUED','RUNNING','WAITING_USER'))
                ORDER BY r.seq LIMIT 1
                """, String.class, settings.projectId(), settings.environment());
        if (queued.isEmpty()) {
            return null;
        }
        String id = queued.getFirst();
        lockThread(db.queryForObject("SELECT thread_id FROM agent_run WHERE run_id=?", String.class, id));
        int changed = db.update("""
                UPDATE agent_run SET status='RUNNING',started_at=COALESCE(started_at,?) WHERE run_id=? AND status='QUEUED'
                """, System.currentTimeMillis(), id);
        if (changed != 1) {
            return null;
        }
        db.update("UPDATE agent_collab SET frozen_at=? WHERE run_id=? AND frozen_at IS NULL",
                System.currentTimeMillis(), id);
        // 每次领取生成新的执行代号，补答后重新领取会让旧页面手里的代号自动失效。
        String executionId = UUID.randomUUID().toString();
        if (db.update("UPDATE agent_run_execution SET execution_id=? WHERE run_id=?", executionId, id) == 0) {
            db.update("INSERT INTO agent_run_execution(run_id,execution_id) VALUES (?,?)", id, executionId);
        }
        audit.append(id, Action.CLAIM, "hub", RunStatus.RUNNING, null, null);
        return id;
    }

    /** 运行中停止。只有已开始的步骤可以收尾，执行编号防止误停补答后的新一轮执行。 */
    public RunAccepted stop(String id, String executionId, Identity user) {
        RunStatus status = lockRun(id);
        RunDetail run = repository.getRun(id);
        if (!policies.canManage(id, user)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有原提交人和管理员可以停止");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少本次领取的代号");
        }
        if (!executionId.equals(run.executionId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "领取代号已过期，请刷新后重试");
        }
        // 同一次领取的重复请求返回当前回执，不重复写入。
        if (run.stopAt() != null) {
            return accepted(id, run.threadId(), status);
        }
        if (status != RunStatus.RUNNING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务不在运行中，无法停止");
        }
        long now = System.currentTimeMillis();
        db.update("UPDATE agent_run_execution SET stop_by=?,stop_at=? WHERE run_id=? AND execution_id=?",
                user.account(), now, id, executionId);
        audit.append(id, Action.STOP, user.account(), status, null, "USER_STOPPED");
        if (!hasRunningSteps(id)) {
            finish(id, RunStatus.CANCELLED, "USER_STOPPED");
            return accepted(id, run.threadId(), RunStatus.CANCELLED);
        }
        return accepted(id, run.threadId(), RunStatus.RUNNING);
    }

    /** 先锁任务，再锁协作状态。 */
    private RunStatus lockRun(String id) {
        var rows = db.query("""
                SELECT status FROM agent_run WHERE run_id=? AND project_id=? AND environment=? FOR UPDATE
                """, (rs, n) -> RunStatus.valueOf(rs.getString(1)), id, settings.projectId(), settings.environment());
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        }
        return rows.getFirst();
    }

    private boolean stopRequested(String id) {
        return db.queryForObject("SELECT COUNT(stop_at) FROM agent_run_execution WHERE run_id=?", Integer.class, id) > 0;
    }

    private boolean hasRunningSteps(String id) {
        return db.queryForObject("SELECT COUNT(*) FROM agent_step WHERE run_id=? AND status='RUNNING'",
                Integer.class, id) > 0;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Optional<Session> startStep(RunDetail run, int step, String role, String prompt, DiscussionTurn turn) {
        var policy = policies.refresh(run);
        return transactions.execute(tx -> {
            if (!currentExecution(run) || stopRequested(run.runId())) throw new StopRequested();
            checkBudget(run, policy);
            return reserveStep(run, step, role, prompt, turn);
        });
    }

    private void checkBudget(RunDetail run, ExecutionPolicy policy) {
        if (limitReached(run)) throw new RunTokenLimitReached();
        policies.check(policy);
    }

    private Optional<Session> reserveStep(RunDetail run, int step, String role, String prompt, DiscussionTurn turn) {
        // 与提前汇总共用同一行锁。仅在写入步骤的短事务中持锁，不跨越 Pi 调用。
        if (turn != null && turn.phase() == DiscussionTurn.Phase.REPLY) {
            boolean requested = db.queryForObject("SELECT summary_requested FROM agent_discussion WHERE run_id=? FOR UPDATE",
                    Boolean.class, run.runId());
            if (requested) return Optional.empty();
        }
        long now = System.currentTimeMillis();
        String context = ContentHash.sha256(run.codeSha() + "|" + run.agentSha() + "|" + run.configHash());
        db.update("""
                UPDATE agent_session SET active=FALSE WHERE thread_id=? AND role_name=? AND context_hash<>?
                """, run.threadId(), role, context);
        var sessions = db.query("""
                SELECT session_id,session_tokens,exchanges FROM agent_session
                WHERE thread_id=? AND role_name=? AND active=TRUE
                """, (rs,n) -> new Session(rs.getString(1), rs.getLong(2), rs.getInt(3)), run.threadId(), role);
        Session session;
        if (sessions.isEmpty()) {
            session = new Session(UUID.randomUUID().toString(), 0, 0);
            db.update("""
                    INSERT INTO agent_session(session_id,thread_id,role_name,context_hash,active,updated_at)
                    VALUES (?,?,?,?,TRUE,?)
                    """, session.id(), run.threadId(), role, context, now);
        } else {
            session = sessions.getFirst();
        }
        db.update("""
                INSERT INTO agent_step(run_id,step_no,role_name,session_id,status,usage_state,prompt,
                                       started_at,previous_tokens,session_tokens)
                VALUES (?,?,?,?,'RUNNING','NOT_SENT',?,?,?,?)
                """, run.runId(), step, role, session.id(), prompt, now, session.previousTokens(), session.previousTokens());
        if (turn != null) {
            db.update("INSERT INTO agent_discussion_turn(run_id,step_no,phase,reply_to) VALUES (?,?,?,?)",
                    run.runId(), step, turn.phase().name(), turn.replyTo());
        }
        audit.append(run.runId(), Action.STEP_START, role, RunStatus.RUNNING, step, null);
        return Optional.of(session);
    }

    // 使用本轮已经落库的增量，工作流持有的 RunDetail 可能早于上一次发言。
    private boolean limitReached(RunDetail run) {
        if (run.runTokenLimit() == 0) return false;
        long used = db.queryForObject("""
                SELECT COALESCE(SUM(input_tokens+output_tokens+cache_read+cache_write),0)
                FROM agent_step WHERE run_id=?
                """, Long.class, run.runId());
        return used >= run.runTokenLimit();
    }

    @Override
    public void finishStep(RunDetail run, int step, String sessionId, String answer, long sessionTokens,
                           DiscussionTurn.Question question) {
        long now = System.currentTimeMillis();
        int changed = db.update("""
                UPDATE agent_step SET status='SUCCEEDED',answer=?,finished_at=?
                WHERE run_id=? AND step_no=? AND status='RUNNING' AND usage_state='FINAL'
                """, answer, now, run.runId(), step);
        if (changed != 1) throw new IllegalStateException("步骤已结束或缺少最终用量回执");
        audit.append(run.runId(), Action.STEP_FINISH, "hub", RunStatus.RUNNING, step, null);
        // 同一问题只派发一次。发言和提问一起提交，失败或中断的工具调用不能唤起其他角色。
        if (question != null && run.steps().stream().noneMatch(s -> question.equals(s.turn().question()))) {
            db.update("UPDATE agent_discussion_turn SET ask_role=?,question=? WHERE run_id=? AND step_no=?",
                    question.to(), question.text(), run.runId(), step);
        }
        db.update("""
                UPDATE agent_session SET session_tokens=?,exchanges=exchanges+1,updated_at=? WHERE session_id=?
                """, sessionTokens, now, sessionId);
    }

    /** 在一个短事务中预留本批步骤号、角色会话和调用次数。事务提交后 Worker 才能拿到调用信息。 */
    public List<CollabCall> startCollabBatch(RunDetail run, List<CollabStep> steps, ExecutionPolicy policy) {
        String id = run.runId();
        if (!currentExecution(run) || stopRequested(id)) return List.of();
        checkBudget(run, policy);
        var locked = lockCollab(id);
        var state = locked.state();
        if (locked.version() != run.collaboration().stateVersion() || CollabEngine.hasOpenQuestion(state)) {
            throw new IllegalStateException("协作状态已变化，无法领取步骤");
        }
        var calls = new ArrayList<CollabCall>();
        long now = System.currentTimeMillis();
        for (var step : steps) {
            state = CollabEngine.start(state, step.number(), step.role(), step.taskId(), now);
            var session = reserveStep(run, step.number(), step.role(), step.prompt(), null).orElseThrow();
            calls.add(new CollabCall(step, session));
        }
        saveState(id, state, locked.version() + 1, now);
        return calls;
    }

    private boolean currentExecution(RunDetail run) {
        if (lockRun(run.runId()) != RunStatus.RUNNING) return false;
        return db.queryForObject("SELECT COUNT(*) FROM agent_run_execution WHERE run_id=? AND execution_id=?",
                Integer.class, run.runId(), run.executionId()) == 1;
    }

    /** 按实际完成顺序收取结果。每一步只结算一次，失败不改写其他仍在运行的步骤。 */
    public void finishCollabStep(RunDetail run, CollabResult reply, boolean ending) {
        String id = run.runId();
        if (!currentExecution(run)) return;
        var call = reply.call();
        int step = call.step().number();
        String taskId = call.step().taskId();
        String role = call.step().role();
        String sessionId = call.session().id();
        if (db.queryForObject("""
                SELECT COUNT(*) FROM agent_step
                WHERE run_id=? AND step_no=? AND session_id=? AND role_name=? AND status='RUNNING'
                """, Integer.class, id, step, sessionId, role) == 0) return;
        long now = System.currentTimeMillis();
        if (reply.failure() == null) {
            finishStep(run, step, sessionId, reply.answer(), reply.sessionTokens(), null);
        } else {
            db.update("""
                    UPDATE agent_step SET status='FAILED',failure=?,finished_at=?,
                        usage_state=CASE WHEN usage_state IN ('PENDING','PROVISIONAL') THEN 'INCOMPLETE' ELSE usage_state END
                    WHERE run_id=? AND step_no=?
                    """, reply.failure(), now, id, step);
            db.update("UPDATE agent_session SET active=FALSE,updated_at=? WHERE session_id=?", now, sessionId);
            audit.append(id, Action.STEP_FAIL, role, RunStatus.RUNNING, step, "STEP_FAILED");
        }
        if (stopRequested(id)) {
            // 保存答复和用量，不采纳新指令。最后一个步骤负责结轮。
            if (!hasRunningSteps(id)) finish(id, RunStatus.CANCELLED, "USER_STOPPED");
            return;
        }
        var locked = lockCollab(id);
        if (reply.failure() != null) {
            var failed = CollabEngine.fail(locked.state(), step, taskId, role, reply.failure(), now);
            saveState(id, failed, locked.version() + 1, now);
            return;
        }
        var applied = CollabEngine.apply(locked.state(), role, step, taskId, reply.decision(), reply.answer(),
                settings.roles().keySet(), now);
        var state = applied.state();
        // 汇总、状态和步骤一起提交，调度器不再代替协作轮标记成功。
        if (taskId == null && (applied.rejected() || step > 1)) {
            var status = applied.rejected() ? RunStatus.FAILED : RunStatus.SUCCEEDED;
            var result = CollabEngine.conclude(state, applied.rejected() ? "INVALID_DECISION" : null, reply.answer(), now);
            closeCollab(id, locked, result, status, applied.reason(), now);
            return;
        }
        boolean waiting = CollabEngine.hasOpenQuestion(state);
        // 已有失败时由调度器在全部回执收齐后结束任务。问题留存，但不可提前补答。
        if (waiting && (ending || hasRunningSteps(id))) {
            saveState(id, state, locked.version() + 1, now);
            return;
        }
        if (waiting && limitReached(run)) {
            var result = CollabEngine.conclude(state, RunTokenLimitReached.CODE, null, now);
            closeCollab(id, locked, result, RunStatus.INTERRUPTED, RunTokenLimitReached.CODE, now);
            return;
        }
        if (waiting && (run.collaboration().approvalRequired() || !CollabEngine.canResume(state))) {
            boolean approval = run.collaboration().approvalRequired();
            String code = approval ? "REQUIRES_NEW_APPROVAL" : "BUDGET_EXHAUSTED";
            String reason = approval ? "需要补充决策，请另开话题提交完整需求并重新审批"
                    : "剩余步数不足以在补答后完成任务和汇总，请缩小范围后重新提交";
            var result = CollabEngine.conclude(state, code, null, now);
            closeCollab(id, locked, result, RunStatus.INTERRUPTED, reason, now);
            return;
        }
        saveState(id, state, locked.version() + 1, now);
        if (waiting) {
            db.update("UPDATE agent_run SET status='WAITING_USER' WHERE run_id=? AND status='RUNNING'", id);
            audit.append(id, Action.WAIT, "hub", RunStatus.WAITING_USER, step, null);
            db.update("UPDATE agent_thread SET updated_at=? WHERE thread_id=?", now, run.threadId());
        }
    }

    private record Locked(CollabState state, int version) {}

    private Locked lockCollab(String runId) {
        return db.queryForObject("SELECT state_json,state_version FROM agent_collab WHERE run_id=? FOR UPDATE",
                (rs, n) -> new Locked(readState(rs.getString(1)), rs.getInt(2)), runId);
    }

    private void saveState(String runId, CollabState state, int version, long now) {
        db.update("UPDATE agent_collab SET state_json=?,state_version=?,updated_at=? WHERE run_id=?",
                writeState(state), version, now, runId);
    }

    private CollabState readState(String value) {
        try {
            return json.readValue(value, CollabState.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取协作状态", e);
        }
    }

    private String writeState(CollabState state) {
        try {
            return json.writeValueAsString(state);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存协作状态", e);
        }
    }

    /** 同一问题只补答一次。先核对提交人，再判定幂等，重复请求不会再次消耗预算。 */
    public CollabReceipt answerQuestion(String id, String questionId, String answer, ExecutionPolicy policy) {
        lockRun(id);
        var locked = lockCollab(id);
        var run = repository.getRun(id);
        if (!policy.actor().equals(run.collaboration().submittedBy())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有原提交人可以补答");
        }
        var state = locked.state();
        var question = state.questions().stream().filter(q -> q.questionId().equals(questionId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "问题不存在"));
        if (question.status() == QuestionStatus.ANSWERED) {
            if (!answer.equals(question.answer())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该问题已用其他内容回答");
            }
            return new CollabReceipt(questionId, question.receipt(), run.status());
        }
        if (run.status() != RunStatus.WAITING_USER || question.status() != QuestionStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前不在等待补答状态");
        }
        if (run.collaboration().approvalRequired() || policy.approvalRequired()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需审批的协作轮不支持同轮补答，请终止后另开话题");
        }
        long now = System.currentTimeMillis();
        if (!policies.matches(run, policy)) {
            var changed = CollabEngine.conclude(state, "POLICY_CHANGED", null, now);
            closeCollab(id, locked, changed, RunStatus.INTERRUPTED, "项目、角色或模型策略已变化，请重新提交", now);
            return new CollabReceipt(questionId, null, RunStatus.INTERRUPTED);
        }
        policies.check(policy);
        String receipt = UUID.randomUUID().toString();
        var answered = CollabEngine.answer(state, questionId, answer, policy.actor(), receipt, now);
        saveState(id, answered, locked.version() + 1, now);
        boolean waiting = CollabEngine.hasOpenQuestion(answered);
        if (!waiting) db.update("UPDATE agent_run SET status='QUEUED' WHERE run_id=? AND status='WAITING_USER'", id);
        db.update("UPDATE agent_thread SET updated_at=? WHERE thread_id=?", now, run.threadId());
        var next = waiting ? RunStatus.WAITING_USER : RunStatus.QUEUED;
        audit.append(id, Action.ANSWER, policy.actor(), next, question.stepNo(), null);
        return new CollabReceipt(questionId, receipt, next);
    }

    /** 终止不调用模型。检查原问题，避免过期页面终止下一次等待。 */
    public void terminate(String id, String questionId, Identity user) {
        lockRun(id);
        var locked = lockCollab(id);
        var run = repository.getRun(id);
        if (!policies.canManage(id, user)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有原提交人和管理员可以终止");
        }
        if (run.status() != RunStatus.WAITING_USER || locked.state().questions().stream().noneMatch(q ->
                q.status() == QuestionStatus.OPEN && q.questionId().equals(questionId))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "待确认问题已变化，请刷新后处理");
        }
        long now = System.currentTimeMillis();
        var cancelled = CollabEngine.terminate(locked.state(), user.account(), now);
        audit.append(id, Action.TERMINATE, user.account(), RunStatus.CANCELLED, null, "USER_TERMINATED");
        closeCollab(id, locked, cancelled, RunStatus.CANCELLED, "用户终止了等待中的协作轮", now);
        stopFollowUp(id, now);
    }

    /** 与领取保持相同加锁顺序。协作轮还需核对版本，防止误撤回补答后重新排队的任务。 */
    public RunAccepted cancel(String id, RunStatus expected, Integer expectedVersion, Identity user) {
        if (expected != RunStatus.PENDING_APPROVAL && expected != RunStatus.QUEUED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "只能撤回待审批或排队中的任务");
        }
        RunDetail run = repository.getRun(id);
        if (!policies.canManage(id, user)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只有原提交人和管理员可以撤回");
        }
        if (run.status() != expected) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务状态已变化，请刷新后重试");
        }
        boolean collab = run.type() == RunType.COLLAB;
        if (collab && expectedVersion == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "撤回协作轮需要提供页面所见的协作版本");
        }
        lockThread(run.threadId());
        long now = System.currentTimeMillis();
        String reason = "用户 " + user.account() + " 撤回了待执行的任务（原状态 " + expected.name() + "）";
        int changed = db.update("""
                UPDATE agent_run SET status='CANCELLED',failure=?,finished_at=? WHERE run_id=? AND status=?
                """, reason, now, id, expected.name());
        if (changed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务状态已变化，请刷新后重试");
        }
        if (collab) {
            var locked = lockCollab(id);
            if (locked.version() != expectedVersion) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "协作状态已变化，请刷新后重试");
            }
            saveState(id, CollabEngine.conclude(locked.state(), "USER_CANCELLED", null, now), locked.version() + 1, now);
            db.update("UPDATE agent_collab SET frozen_at=NULL WHERE run_id=?", id);
        }
        stopFollowUp(id, now);
        db.update("UPDATE agent_thread SET updated_at=? WHERE thread_id=?", now, run.threadId());
        audit.append(id, Action.CANCEL, user.account(), RunStatus.CANCELLED, null, "USER_CANCELLED");
        return accepted(id, run.threadId(), RunStatus.CANCELLED);
    }

    private void stopFollowUp(String id, long now) {
        // 停用该轮碰过的会话，避免已撤回内容经 Pi 会话历史进入后续轮次。
        db.update("""
                UPDATE agent_session SET active=FALSE,updated_at=? WHERE session_id IN
                (SELECT session_id FROM agent_step WHERE run_id=?)
                """, now, id);
        db.update("UPDATE hub_trigger_run SET delivery='STOPPED' WHERE run_id=? AND delivery='PENDING'", id);
    }

    private void closeCollab(String id, Locked locked, CollabState result, RunStatus status, String reason, long now) {
        audit.append(id, Action.FINISH, "hub", status, null, result.exitReason());
        saveState(id, result, locked.version() + 1, now);
        db.update("UPDATE agent_collab SET frozen_at=NULL WHERE run_id=?", id);
        db.update("UPDATE agent_run SET status=?,failure=?,finished_at=? WHERE run_id=?", status.name(), reason, now, id);
        db.update("""
                UPDATE agent_thread SET updated_at=? WHERE thread_id=(SELECT thread_id FROM agent_run WHERE run_id=?)
                """, now, id);
    }

    public void finish(String id, RunStatus status, String reason) {
        finish(id, status, reason, Action.FINISH);
    }

    private void finish(String id, RunStatus status, String reason, Action action) {
        // 等待或重新排队的轮次绝不能被上一次 poll 覆盖为终态。
        if (lockRun(id) != RunStatus.RUNNING) return;
        long now = System.currentTimeMillis();
        boolean stopped = stopRequested(id);
        RunStatus finalStatus = stopped ? RunStatus.CANCELLED : status;
        String code = stopped ? "USER_STOPPED" : switch (reason == null ? "" : reason) {
            case "BUDGET_EXHAUSTED", "NO_PROGRESS", "PARTIAL_FAILURE", "POLICY_CHANGED", "POLICY_UNAVAILABLE",
                    "PROJECT_TOKEN_LIMIT_REACHED", RunTokenLimitReached.CODE -> reason;
            default -> status == RunStatus.SUCCEEDED ? null : status == RunStatus.INTERRUPTED ? "CRASH_INTERRUPTED"
                    : reason != null && reason.contains("超时") ? "STEP_TIMEOUT" : "PARTIAL_FAILURE";
        };
        // 任务按用户请求停止，未完成的步骤仍记录各自的故障或中断原因。
        db.update("UPDATE agent_run SET status=?,failure=?,finished_at=? WHERE run_id=?",
                finalStatus.name(), stopped ? "USER_STOPPED" : reason, now, id);
        var unfinished = db.queryForList("SELECT step_no FROM agent_step WHERE run_id=? AND status='RUNNING'",
                Integer.class, id);
        for (int step : unfinished) {
            audit.append(id, Action.STEP_FAIL, "hub", finalStatus, step, code);
        }
        audit.append(id, action, "hub", finalStatus, null, code);
        if (stopped) stopFollowUp(id, now);
        if (status == RunStatus.SUCCEEDED) return;
        db.update("""
                UPDATE agent_session SET active=FALSE,updated_at=? WHERE session_id IN
                (SELECT session_id FROM agent_step WHERE run_id=? AND status='RUNNING')
                """, now, id);
        db.update("""
                UPDATE agent_step SET status=?,failure=?,finished_at=?,
                    usage_state=CASE WHEN usage_state IN ('PENDING','PROVISIONAL') THEN 'INCOMPLETE' ELSE usage_state END
                WHERE run_id=? AND status='RUNNING'
                """, status.name(), reason, now, id);
        if (db.queryForObject("SELECT COUNT(*) FROM agent_collab WHERE run_id=?", Integer.class, id) == 0) return;
        var locked = lockCollab(id);
        var result = CollabEngine.conclude(locked.state(), code, null, now);
        saveState(id, result, locked.version() + 1, now);
        db.update("UPDATE agent_collab SET frozen_at=NULL WHERE run_id=?", id);
    }

    @Transactional(readOnly = true)
    public List<String> interruptedRuns() {
        return db.queryForList("""
                SELECT run_id FROM agent_run WHERE project_id=? AND environment=? AND status='RUNNING'
                """, String.class, settings.projectId(), settings.environment());
    }

    public void recover(String id) {
        finish(id, RunStatus.INTERRUPTED, "Hub 上次执行中断，已保留完成的步骤，不自动重复调用", Action.RECOVER);
    }

    @Override
    public void progress(String id, int step, Progress p) {
        if (p.usageState() == UsageState.NOT_SENT) return;
        var usage = p.usage();
        // 暂计是快照。最终差值直接覆盖暂计，迟到的进度或重复回执不能再改写它。
        db.update("""
                UPDATE agent_step SET provider=?,model_name=?,model_calls=?,tool_calls=?,failed_tools=?,
                    compactions=?,input_tokens=?,output_tokens=?,cache_read=?,cache_write=?,session_tokens=?,usage_state=?
                WHERE run_id=? AND step_no=? AND status='RUNNING'
                  AND usage_state IN ('NOT_SENT','PENDING','PROVISIONAL')
                  AND (usage_state<>'PROVISIONAL' OR ? IN ('PROVISIONAL','FINAL'))
                """, p.provider(), p.model(), p.modelCalls(), p.tools(), p.failedTools(), p.compactions(),
                usage.input(), usage.output(), usage.cacheRead(), usage.cacheWrite(), p.sessionTokens(),
                p.usageState().name(), id, step, p.usageState().name());
    }

    public RunAccepted decide(String id, ApprovalDecision decision) {
        RunDetail run = repository.getRun(id);
        if (run.status() != RunStatus.PENDING_APPROVAL) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务已处理，无需再次审批");
        }
        var policy = decision.policy();
        String note = decision.note() == null ? "" : decision.note().strip();
        if (policy == null || policy.actor() == null || policy.actor().isBlank() || policy.actor().length() > 100
                || note.length() > 500 || (!decision.approve() && note.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查审批人和意见，驳回时请填写原因");
        }
        if (!SecretRedactor.redact(note).equals(note)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "审批意见中含疑似凭据，请先脱敏");
        }
        if (decision.approve()) {
            policies.checkApprover(id, policy.actor());
            policies.check(policy);
            var revision = workspace.revision();
            if (!run.codeSha().equals(revision.codeSha()) || !run.agentSha().equals(revision.agentSha())
                    || !run.configHash().equals(policies.configHash(policy.models()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "代码、角色或模型策略已变化，请驳回后重新提交");
            }
        }
        long now = System.currentTimeMillis();
        RunStatus next = decision.approve() ? RunStatus.QUEUED : RunStatus.REJECTED;
        int changed = db.update("""
                UPDATE agent_run SET status=?,failure=?,finished_at=? WHERE run_id=? AND status='PENDING_APPROVAL'
                """, next.name(), decision.approve() ? null : note, decision.approve() ? null : now, id);
        if (changed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务已被其他审批人处理");
        }
        db.update("UPDATE agent_run_policy SET decided_by=?,decision_note=?,decided_at=? WHERE run_id=?",
                policy.actor(), note, now, id);
        audit.append(id, decision.approve() ? Action.APPROVE : Action.REJECT, policy.actor(), next, null, null);
        return accepted(id, run.threadId(), next);
    }

    public void requestSummary(String runId, String actor) {
        lockRun(runId);
        var run = repository.getRun(runId);
        if (run.type() != RunType.DISCUSS || run.status() != RunStatus.RUNNING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "只能对正在进行的群聊请求提前汇总");
        }
        if (run.stopAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务已请求停止，不能再请求提前汇总");
        }
        if (run.discussion().summaryRequested() || run.steps().stream()
                .anyMatch(step -> step.turn().phase() == DiscussionTurn.Phase.SUMMARY)) return;
        db.update("UPDATE agent_discussion SET summary_requested=TRUE WHERE run_id=?", runId);
        audit.append(runId, Action.SUMMARY, actor, RunStatus.RUNNING, null, null);
    }

    /** 停止后不再分配步骤，由调度器结束当前工作流。 */
    public static final class StopRequested extends RuntimeException {}
}
