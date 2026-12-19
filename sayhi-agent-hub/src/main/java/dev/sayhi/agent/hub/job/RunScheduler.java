package dev.sayhi.agent.hub.job;

import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.hub.business.workflow.AgentWorkflow;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.manager.RunManager;
import dev.sayhi.agent.hub.manager.RunTokenLimitReached;
import dev.sayhi.agent.hub.report.RunReportWriter;
import dev.sayhi.agent.worker.WorkerException;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class RunScheduler {
    private static final Logger log = LoggerFactory.getLogger(RunScheduler.class);
    private final RunManager manager;
    private final RunRepository repository;
    private final AgentWorkflow workflow;
    private final WorkspaceProvider workspace;
    private final RunReportWriter reports;
    private final RunPolicies policies;
    private volatile boolean ready;

    public RunScheduler(RunManager manager, RunRepository repository, AgentWorkflow workflow,
                        WorkspaceProvider workspace, RunReportWriter reports, RunPolicies policies) {
        this.manager = manager;
        this.repository = repository;
        this.workflow = workflow;
        this.workspace = workspace;
        this.reports = reports;
        this.policies = policies;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        for (String id : manager.interruptedRuns()) {
            manager.recover(id);
            publish(id);
        }
        ready = true;
    }

    @EventListener(ContextClosedEvent.class)
    public void stop() {
        ready = false;
    }

    // 一个项目实例只有一个消费者，整场评审与同一话题的追问不会交错写入会话。
    @Scheduled(fixedDelay = 750)
    public void poll() {
        if (!ready) return;
        String id = manager.claim();
        if (id == null) return;

        try {
            var run = repository.getRun(id);
            var version = workspace.revision();
            var models = policies.models(id);
            if (!version.codeSha().equals(run.codeSha()) || !version.agentSha().equals(run.agentSha())
                    || !policies.configHash(models).equals(run.configHash())
                    || !policies.info().allowedModels().containsAll(models.values())) {
                manager.finish(id, RunStatus.INTERRUPTED, run.type() == RunType.COLLAB ? "POLICY_CHANGED"
                        : "排队期间项目或配置版本已变更，请确认后重新提交");
            } else {
                workflow.execute(run, models);
                if (run.type() != RunType.COLLAB) manager.finish(id, RunStatus.SUCCEEDED, null);
            }
        } catch (InterruptedException e) {
            manager.finish(id, RunStatus.INTERRUPTED, "执行被中断");
            Thread.currentThread().interrupt();
        } catch (RunTokenLimitReached e) {
            manager.finish(id, RunStatus.INTERRUPTED, RunTokenLimitReached.CODE);
        } catch (ResponseStatusException e) {
            manager.finish(id, RunStatus.INTERRUPTED, RunPolicies.interruption(e));
        } catch (RunManager.StopRequested e) {
            manager.finish(id, RunStatus.CANCELLED, "USER_STOPPED");
        } catch (WorkerException e) {
            manager.finish(id, RunStatus.FAILED, e.getMessage());
        } catch (Exception e) {
            log.error("任务 {} 失败，异常类型 {}", id, e.getClass().getName());
            manager.finish(id, RunStatus.FAILED, "执行或存储失败，请检查 Hub 日志与 Pi 配置");
        }
        publish(id);
    }

    private void publish(String id) {
        var run = repository.getRun(id);
        log.info("任务 {} 状态 {}，累计 {} token", id, run.status(), run.usage().getTotal());
        reports.publish(run);
    }
}
