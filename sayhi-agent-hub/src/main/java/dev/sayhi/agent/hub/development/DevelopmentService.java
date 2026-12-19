package dev.sayhi.agent.hub.development;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.UsageState;
import dev.sayhi.agent.api.control.HubAccess.DevelopmentAccess;
import dev.sayhi.agent.api.control.HubAccess.Source;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.hub.business.RunBusiness;
import dev.sayhi.agent.hub.control.HubAuthority;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.development.DevelopmentStore.Job;
import dev.sayhi.agent.hub.development.DevelopmentStore.Phase;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DevelopmentService {
    public record Operator(Subject subject, DevelopmentAccess access, String chat) {}
    public record Speech(String role, String model, String status, Long tokens, String body,
                         String usageLabel, Long provisional, int modelCalls, int toolCalls) {}
    public record Detail(String id, String key, String threadId, String message, String source, String phase,
                         String status, long revision, long updatedAt, boolean busy, String problem,
                         String base, String target, String reviewId, List<Speech> speeches, JsonNode board,
                         List<DevelopmentStore.Event> events, boolean canApprove, boolean canPublish) {}

    private final DevelopmentStore store;
    private final DevelopmentCli cli;
    private final RunBusiness business;
    private final RunRepository runs;
    private final HubAuthority authority;
    private final RunPolicies policies;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Set<String> developers;
    private final Set<String> approvers;
    private final Set<String> users;
    private final Set<String> chats;
    private final String feishuScope;

    DevelopmentService(DevelopmentStore store, DevelopmentCli cli, RunBusiness business, RunRepository runs,
                       HubAuthority authority, RunPolicies policies, TransactionTemplate transactions, ObjectMapper json,
                       @Value("${SAYHI_FEISHU_DEVELOPERS:}") Set<String> developers,
                       @Value("${SAYHI_FEISHU_APPROVERS:}") Set<String> approvers,
                       @Value("${sayhi.hub.feishu.users:}") Set<String> users,
                       @Value("${sayhi.hub.feishu.chats:}") Set<String> chatIds,
                       @Value("${sayhi.hub.feishu.enabled:false}") boolean enabled,
                       @Value("${sayhi.hub.feishu.app-secret:}") String secret,
                       @Value("${sayhi.hub.feishu.app-id:}") String appId) {
        this.store = store;
        this.cli = cli;
        this.business = business;
        this.runs = runs;
        this.authority = authority;
        this.policies = policies;
        this.transactions = transactions;
        this.json = json;
        this.developers = developers;
        this.approvers = approvers;
        this.users = users;
        var info = policies.info();
        this.feishuScope = ContentHash.sha256(info.projectId() + "|" + info.environment() + "|" + appId);
        this.chats = enabled && !appId.isBlank() && !secret.isBlank()
                ? chatIds.stream().map(this::chatKey).collect(java.util.stream.Collectors.toSet())
                : Set.of();
    }

    private String chatKey(String chat) {
        return ContentHash.sha256(feishuScope + "|" + chat);
    }

    Operator web() {
        var grant = authority.current();
        var subject = new Subject(Source.USER, grant.account());
        var access = authority.developmentAccess(subject);
        return new Operator(subject, new DevelopmentAccess(grant.account(), grant.canSubmit() && access.submit(),
                grant.codeReview() && access.approve(), grant.admin() && access.publish()), null);
    }

    public Operator feishu(String sender, String chatId) {
        return feishuOperator(sender, chatKey(chatId));
    }

    private Operator feishuOperator(String sender, String chat) {
        if (!chats.contains(chat) || !users.contains(sender)
                || !developers.contains(sender) && !approvers.contains(sender)) throw denied();
        var subject = new Subject(Source.FEISHU, sender);
        var access = authority.developmentAccess(subject);
        boolean submit = developers.contains(sender) && access.submit();
        boolean approve = approvers.contains(sender) && access.approve();
        if (!submit && !approve) throw denied();
        return new Operator(subject, new DevelopmentAccess(access.account(), submit, approve, false), chat);
    }

    DevelopmentAccess refresh(Subject subject, String chat) {
        return subject.source() == Source.FEISHU ? feishuOperator(subject.id(), chat).access() : authority.developmentAccess(subject);
    }

    public String submit(Operator operator, String nonce, String message) {
        if (!operator.access().submit()) throw denied();
        if (nonce == null || nonce.isBlank() || message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写开发需求和请求编号");
        }
        RunBusiness.validateMessage(message);
        var subject = operator.subject();
        String key = "dev-" + ContentHash.sha256(policies.info().projectKey() + "|" + subject.actor()
                + "|" + operator.chat() + "|" + nonce);
        String text = message.strip();
        var prior = store.byKey(key);
        if (prior.isPresent()) return existing(prior.get(), operator, text);
        var profile = cli.profile();
        var policy = authority.developmentPolicy(subject);
        if (!policy.account().equals(operator.access().account())) throw denied();
        policies.check(policy);
        var scope = cli.scope(key);
        var request = new SubmitRunRequest(key, null, RunType.COLLAB, null, text, profile.runTokenLimit());
        // 和普通提交共用同一把短锁。重复消息只返回原受理号，不能认领别的普通协作。
        synchronized (business) {
            return transactions.execute(tx -> {
                if (store.taken(key)) {
                    return existing(store.byKey(key).orElseThrow(DevelopmentService::conflict), operator, text);
                }
                var accepted = business.submitDevelopment(request, subject, policy);
                store.create(accepted.runId(), operator.chat(), cli.fingerprint(), scope.required("base").asText(),
                        scope.required("target").asText(), operator.access().account());
                if (subject.source() == Source.FEISHU) {
                    store.bindFeishu(feishuScope, nonce, subject.id(), accepted.runId());
                }
                return accepted.runId();
            });
        }
    }

    private String existing(Job job, Operator operator, String message) {
        if (!job.submitter().equals(operator.subject()) || !job.owner().equals(operator.access().account())
                || !Objects.equals(job.chat(), operator.chat()) || !runs.getRun(job.id()).message().equals(message)) {
            throw conflict();
        }
        return job.id();
    }

    private Job job(Operator operator, String id) {
        if (operator.chat() == null) return store.get(id);
        return store.get(store.inChat(operator.chat(), id));
    }

    public Detail detail(Operator operator, String id) {
        var job = job(operator, id);
        var run = runs.getRun(job.id());
        boolean matches = job.profile().equals(cli.fingerprint());
        var access = operator.access();
        boolean approve = matches && access.approve() && policies.mayApprove(job.id(), access.account());
        return new Detail(job.id(), job.key(), run.threadId(), run.message(), job.submitter().source().name(),
                job.phase().name(), run.status().name(), job.revision(), job.updatedAt(), job.busy(), job.problem(),
                job.base(), job.target(), job.reviewId(), speeches(run), job.board(), store.events(job.id()),
                approve, matches && access.publish());
    }

    private List<Speech> speeches(RunDetail run) {
        return run.steps().stream().map(step -> {
            long total = step.usage().getTotal();
            boolean provisional = step.usageState() == UsageState.PROVISIONAL || step.usageState() == UsageState.INCOMPLETE;
            return new Speech(step.role(), step.model(), step.status().name(),
                    step.usageState() == UsageState.FINAL ? total : null,
                    step.answer() == null ? "" : SecretRedactor.redact(step.answer()), step.getUsageLabel(),
                    provisional && total > 0 ? total : null, step.modelCalls(), step.toolCalls());
        }).toList();
    }

    String patch(Operator operator, String id, String reviewId) {
        var job = job(operator, id);
        if (!operator.access().approve() && !operator.access().publish()) throw denied();
        if (!reviewId.equals(job.reviewId()) || !reviewId.matches("[a-f0-9]{64}")) throw conflict();
        return cli.patch(job.id(), reviewId, job.board().required("review").required("patchSha").asText());
    }

    public void decide(Operator operator, String id, String action, String digest, String note) {
        var job = job(operator, id);
        if (job.busy() || !job.profile().equals(cli.fingerprint())) throw conflict();
        var access = operator.access();
        String actor = access.account();
        var approval = json.createObjectNode().put("source", operator.subject().source().name())
                .put("id", operator.subject().id()).put("account", actor);
        String reason = note == null ? "" : note.strip();
        if (reason.length() > 400 || !reason.equals(SecretRedactor.redact(reason))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "备注最多 400 字，请先脱敏");
        }
        if ("APPROVE".equals(action) || "REJECT".equals(action)) {
            if (!access.approve()) throw denied();
            policies.checkApprover(job.id(), actor);
            var review = job.board().path("review");
            if (job.phase() != Phase.PENDING || digest == null || !digest.matches("[a-f0-9]{64}")
                    || !digest.equals(job.reviewId()) || !digest.equals(review.path("reviewId").asText())
                    || !review.path("confirmed").asBoolean() || !review.hasNonNull("critiqueSha")) throw conflict();
            if ("REJECT".equals(action) && reason.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写驳回原因");
            }
            Phase next = "APPROVE".equals(action) ? Phase.APPROVE : Phase.REJECTED;
            store.decide(job, next, actor, action, approval, reason);
            return;
        }
        if ("SYNC".equals(action)) {
            if (job.phase() != Phase.TRACKING && job.phase() != Phase.CLOSED
                    && !(job.phase() == Phase.SYNC && job.problem() != null)) throw conflict();
            if (!access.submit() && !access.approve()) throw denied();
            store.decide(job, Phase.SYNC, actor, action, job.approval(), null);
            return;
        }
        if (!access.publish()) throw denied();
        switch (action == null ? "" : action) {
            case "REVIEW" -> {
                boolean resubmit = job.phase() == Phase.APPROVE && job.problem() != null;
                if ((job.phase() != Phase.PENDING && !resubmit) || !Objects.equals(job.reviewId(), digest)) throw conflict();
                store.decide(job, Phase.REVIEW, actor, action, approval, null);
            }
            case "PUBLISH", "PR" -> {
                boolean push = action.equals("PUBLISH");
                var previous = push ? Phase.BUILT : Phase.PUSHED;
                String required = push ? job.board().path("build").path("buildId").asText()
                        : job.board().path("pushed").path("publishId").asText();
                if (job.phase() != previous || cli.profile().repository() == null || required.isBlank()
                        || !required.equals(digest)) throw conflict();
                store.decide(job, push ? Phase.PUBLISH : Phase.PR, actor, action, approval, null);
            }
            case "RETRY" -> {
                if (job.problem() == null || !Long.toString(job.revision()).equals(digest)) throw conflict();
                store.decide(job, job.phase(), actor, action, job.approval(), "已核对原阶段");
            }
            case "REVOKE" -> {
                if (job.problem() != null || !Long.toString(job.revision()).equals(digest)) throw conflict();
                Phase previous = switch (job.phase()) {
                    case PUBLISH -> Phase.BUILT;
                    case PR -> Phase.PUSHED;
                    default -> throw conflict();
                };
                store.decide(job, previous, actor, action, json.createObjectNode(), null);
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知开发操作");
        }
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "当前身份没有这项开发权限");
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "开发任务或版本已变化，请刷新后核对");
    }
}
