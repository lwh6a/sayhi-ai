package dev.sayhi.agent.hub.manager;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.control.ApprovalDecision;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.hub.business.DocumentReader.Document;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.StepRecorder;
import dev.sayhi.agent.worker.StepRecorder.Progress;
import dev.sayhi.agent.worker.StepRecorder.Session;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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

    public RunManager(JdbcTemplate db, RunRepository repository, ProjectProperties settings,
                      WorkspaceProvider workspace, RunPolicies policies) {
        this.db = db;
        this.repository = repository;
        this.settings = settings;
        this.workspace = workspace;
        this.policies = policies;
    }

    public RunAccepted submit(SubmitRunRequest request, String hash, List<Document> files, ExecutionPolicy policy) {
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
        policies.save(runId, policy);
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
                SELECT COUNT(*) FROM agent_run WHERE thread_id=? AND status IN ('PENDING_APPROVAL','QUEUED','RUNNING')
                """, Integer.class, thread);
        if (pending != 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请等待话题内的任务结束");
        }
        db.update("UPDATE agent_thread SET closed=TRUE,updated_at=? WHERE thread_id=?", System.currentTimeMillis(), thread);
        db.update("UPDATE agent_session SET active=FALSE WHERE thread_id=?", thread);
    }

    public String claim() {
        var queued = db.queryForList("""
                SELECT run_id FROM agent_run WHERE project_id=? AND environment=? AND status='QUEUED'
                ORDER BY seq LIMIT 1
                """, String.class, settings.projectId(), settings.environment());
        if (queued.isEmpty()) {
            return null;
        }
        String id = queued.getFirst();
        int changed = db.update("""
                UPDATE agent_run SET status='RUNNING',started_at=? WHERE run_id=? AND status='QUEUED'
                """, System.currentTimeMillis(), id);
        return changed == 1 ? id : null;
    }

    @Override
    public Session startStep(RunDetail run, int step, String role, String prompt) {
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
                INSERT INTO agent_step(run_id,step_no,role_name,session_id,status,prompt,started_at,previous_tokens,session_tokens)
                VALUES (?,?,?,?,'RUNNING',?,?,?,?)
                """, run.runId(), step, role, session.id(), prompt, now, session.previousTokens(), session.previousTokens());
        return session;
    }

    @Override
    public void finishStep(String runId, int step, String sessionId, String answer, long sessionTokens) {
        long now = System.currentTimeMillis();
        db.update("""
                UPDATE agent_step SET status='SUCCEEDED',answer=?,finished_at=? WHERE run_id=? AND step_no=?
                """, answer, now, runId, step);
        db.update("""
                UPDATE agent_session SET session_tokens=?,exchanges=exchanges+1,updated_at=? WHERE session_id=?
                """, sessionTokens, now, sessionId);
    }

    public void finish(String runId, RunStatus status, String reason) {
        long now = System.currentTimeMillis();
        if (status != RunStatus.SUCCEEDED) {
            // 故障后的会话可能只写入部分对话。保留历史，后续追问创建新的会话。
            db.update("""
                    UPDATE agent_session SET active=FALSE,updated_at=? WHERE session_id IN
                    (SELECT session_id FROM agent_step WHERE run_id=? AND status='RUNNING')
                    """, now, runId);
            db.update("""
                    UPDATE agent_step SET status=?,failure=?,finished_at=? WHERE run_id=? AND status='RUNNING'
                    """, status.name(), reason, now, runId);
        }
        db.update("UPDATE agent_run SET status=?,failure=?,finished_at=? WHERE run_id=?",
                status.name(), reason, now, runId);
    }

    public List<String> recover() {
        var interrupted = db.queryForList("""
                SELECT run_id FROM agent_run WHERE project_id=? AND environment=? AND status='RUNNING'
                """, String.class, settings.projectId(), settings.environment());
        for (String id : interrupted) {
            finish(id, RunStatus.INTERRUPTED, "Hub 上次执行中断，已保留完成的步骤，不自动重复调用");
        }
        return interrupted;
    }

    @Override
    public void progress(String id, int step, Progress p) {
        var usage = p.usage();
        db.update("""
                UPDATE agent_step SET provider=?,model_name=?,model_calls=?,tool_calls=?,failed_tools=?,
                    compactions=?,input_tokens=?,output_tokens=?,cache_read=?,cache_write=?,session_tokens=?
                WHERE run_id=? AND step_no=? AND status='RUNNING'
                """, p.provider(), p.model(), p.modelCalls(), p.tools(), p.failedTools(), p.compactions(),
                usage.input(), usage.output(), usage.cacheRead(), usage.cacheWrite(), p.sessionTokens(), id, step);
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
        return accepted(id, run.threadId(), next);
    }
}
