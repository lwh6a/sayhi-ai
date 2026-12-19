package dev.sayhi.agent.hub.development;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.control.HubAccess.Source;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.development.DevelopmentStore.Job;
import dev.sayhi.agent.hub.development.DevelopmentStore.Phase;
import java.time.Duration;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 一次只领取一个阶段。已发出请求却未确认结果时，重启也不自动重放。 */
@Component
class DevelopmentWorker {
    private static final Logger log = LoggerFactory.getLogger(DevelopmentWorker.class);
    private final DevelopmentCli cli;
    private final DevelopmentStore store;
    private final DevelopmentService service;
    private final RunRepository runs;
    private final RunPolicies policies;
    private volatile boolean ready;

    DevelopmentWorker(DevelopmentCli cli, DevelopmentStore store, DevelopmentService service,
                      RunRepository runs, RunPolicies policies) {
        this.cli = cli;
        this.store = store;
        this.service = service;
        this.runs = runs;
        this.policies = policies;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        for (Job job : store.interrupted()) {
            pause(job, "服务中断，请先在本机核对客户端、作业锁和已有回执");
        }
        ready = cli.enabled();
    }

    @Scheduled(fixedDelay = 1000)
    public void dispatch() {
        if (!ready) return;
        var next = store.next();
        if (next.isEmpty() || !store.claim(next.get())) return;
        var job = next.get();
        try {
            if (!job.profile().equals(cli.fingerprint())) {
                pause(job, "本机授权范围已变化，请核对原配置");
                return;
            }
            if (job.phase() == Phase.DISCUSSION) {
                Phase phase = job.status() == RunStatus.SUCCEEDED ? Phase.ADOPT : Phase.STOPPED;
                store.advance(job, phase, phase == Phase.ADOPT ? System.currentTimeMillis() + 1000 : null,
                        null, job.board(), null);
                return;
            }
            authorize(job);
            execute(job);
        } catch (ResponseStatusException e) {
            pause(job, "授权或项目策略核对失败，请核对当前身份、审批、额度和项目状态");
        } catch (RuntimeException e) {
            log.warn("开发任务 {} 阶段 {} 暂停，异常类型 {}", job.id(), job.phase(), e.getClass().getSimpleName());
            pause(job, switch (job.phase()) {
                case ADOPT -> "请核对 Hub 快照、Git 基线和本机作业绑定";
                case KUN, CLAUDE, IMPLEMENT, CRITIQUE -> "客户端结果尚未确认，请先核对客户端登录、用量和交接回执";
                case REVIEW -> "请核对候选差异、授权文件和工作区";
                case APPROVE -> "请核对审查版本和 Maven 离线编译结果，修改后需重新送审";
                case PUBLISH -> "请核对 origin、Git 凭据、受审分支及推送回执";
                case PR -> "请核对仓库权限或先在 GitHub 为该候选创建 PR，再重新关联";
                case SYNC, TRACKING -> "未能核对远端仓库、分支和提交，仍显示上次核对结果";
                default -> "请核对本机开发记录";
            });
        }
    }

    private void authorize(Job job) {
        var run = runs.getRun(job.id());
        var access = service.refresh(job.submitter(), job.chat());
        if (!job.owner().equals(access.account()) || !access.submit()) throw forbidden();
        if (job.phase() == Phase.SYNC || job.phase() == Phase.TRACKING) return;
        var policy = policies.refresh(run);
        if (!policies.matches(run, policy)) throw forbidden();
        switch (job.phase()) {
            case ADOPT, KUN, CLAUDE, IMPLEMENT, CRITIQUE -> policies.check(policy);
            case APPROVE, PUBLISH, PR -> {
                var record = job.approval();
                var subject = new Subject(Source.valueOf(record.required("source").asText()), record.required("id").asText());
                var actor = service.refresh(subject, job.chat());
                if (!record.required("account").asText().equals(actor.account())) throw forbidden();
                if (job.phase() == Phase.APPROVE) {
                    if (!actor.approve()) throw forbidden();
                    policies.checkApprover(job.id(), actor.account());
                } else if (!actor.publish()) throw forbidden();
            }
            default -> { }
        }
    }

    private void execute(Job job) {
        String review = job.reviewId();
        String expected = job.board().path("jobSha").asText();
        Phase next;
        switch (job.phase()) {
            case ADOPT -> {
                var accepted = cli.adopt(runs.getRun(job.id()), job.base(), job.target());
                expected = accepted.required("jobSha").asText();
                next = Phase.KUN;
            }
            case KUN, CLAUDE, IMPLEMENT -> {
                String stage = job.phase().name().toLowerCase(Locale.ROOT);
                var receipt = cli.execute(job, "step", stage);
                if (!stage.equals(receipt.path("stage").asText())) throw new IllegalStateException();
                next = job.phase() == Phase.KUN ? Phase.CLAUDE : job.phase() == Phase.CLAUDE ? Phase.IMPLEMENT : Phase.REVIEW;
            }
            case REVIEW -> {
                review = cli.execute(job, "review").required("reviewId").asText();
                next = Phase.CRITIQUE;
            }
            case CRITIQUE -> {
                cli.execute(job, "critique", review);
                next = Phase.PENDING;
            }
            case APPROVE -> {
                cli.execute(job, "approve", review, cli.profile().title());
                next = Phase.BUILT;
            }
            case PUBLISH -> {
                cli.execute(job, "publish", job.board().required("build").required("buildId").asText(), cli.profile().repository());
                next = Phase.PUSHED;
            }
            case PR -> {
                cli.execute(job, "pr", job.board().required("pushed").required("publishId").asText());
                next = Phase.SYNC;
            }
            case SYNC, TRACKING -> {
                var status = cli.execute(job, "sync-pr").required("status").asText();
                next = switch (status) {
                    case "MERGED" -> Phase.MERGED;
                    case "CLOSED_UNMERGED" -> Phase.CLOSED;
                    case "OPEN" -> Phase.TRACKING;
                    default -> throw new IllegalStateException();
                };
            }
            default -> throw new IllegalStateException("待人工操作");
        }
        JsonNode board = board(job, review, expected);
        if (board.path("stopped").asBoolean()) {
            store.advance(job, Phase.STOPPED, null, review, board, null);
            return;
        }
        checkBoard(next, board, review);
        Long due = switch (next) {
            case PENDING, BUILT, PUSHED, MERGED, CLOSED -> null;
            case TRACKING -> System.currentTimeMillis() + Duration.ofMinutes(5).toMillis();
            default -> System.currentTimeMillis();
        };
        store.advance(job, next, due, review, board, null);
    }

    private JsonNode board(Job job, String review, String expected) {
        JsonNode board = review == null ? cli.execute(job, "board") : cli.execute(job, "board", review);
        if (!job.key().equals(board.path("requestId").asText()) || !job.id().equals(board.path("runId").asText())
                || !job.base().equals(board.path("base").asText()) || !expected.equals(board.path("jobSha").asText())) {
            throw new IllegalStateException("作业回执不匹配");
        }
        return board;
    }

    private void checkBoard(Phase next, JsonNode board, String review) {
        var stages = board.required("stages");
        var names = java.util.List.of("kun", "claude", "implement");
        int count = switch (next) {
            case KUN -> 0;
            case CLAUDE -> 1;
            case IMPLEMENT -> 2;
            default -> 3;
        };
        for (int i = 0; i < count; i++) {
            var stage = stages.path(i);
            if (!names.get(i).equals(stage.path("stage").asText()) || !"confirmed".equals(stage.path("status").asText())
                    || !stage.path("tokens").isIntegralNumber()) throw new IllegalStateException("前序阶段回执未核实");
        }
        if (review == null) return;
        JsonNode candidate = board.required("review");
        if (!review.matches("[a-f0-9]{64}") || !review.equals(candidate.path("reviewId").asText())
                || !candidate.path("patchSha").asText().matches("[a-f0-9]{64}")
                || !candidate.path("paths").isArray() || candidate.path("paths").isEmpty()
                || next != Phase.CRITIQUE && !candidate.path("confirmed").asBoolean()) throw new IllegalStateException();
        if (board.hasNonNull("build") && !review.equals(board.path("build").path("reviewId").asText())) {
            throw new IllegalStateException("返回的构建与本轮批准版本不一致");
        }
        switch (next) {
            case BUILT -> board.required("build").required("buildId");
            case PUSHED -> board.required("pushed").required("publishId");
            case SYNC -> board.required("pr").required("number");
            case TRACKING, MERGED, CLOSED -> board.required("pr").required("checkedAt").requireNonNull();
            default -> { }
        }
    }

    private void pause(Job job, String problem) {
        var last = job.board();
        // 客户端失败也可能发生用量。只做离线核对，损坏的回执不能覆盖已知结果。
        if (job.profile().equals(cli.fingerprint()) && last.hasNonNull("jobSha")
                && !last.path("review").path("confirmed").asBoolean() && !Thread.currentThread().isInterrupted()) {
            try {
                last = board(job, job.reviewId(), last.get("jobSha").asText());
            } catch (RuntimeException ignored) {
                log.warn("开发任务 {} 保留上次核对结果", job.id());
            }
        }
        boolean stopped = last.path("stopped").asBoolean();
        store.advance(job, stopped ? Phase.STOPPED : job.phase(), null, job.reviewId(), last, stopped ? null : problem);
    }

    private ResponseStatusException forbidden() {
        return new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
    }
}
