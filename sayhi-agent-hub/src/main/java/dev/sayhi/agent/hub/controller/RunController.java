package dev.sayhi.agent.hub.controller;

import dev.sayhi.agent.api.CancelRunRequest;
import dev.sayhi.agent.api.CollabReceipt;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunPage;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.StopRunRequest;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.api.UsageReport;
import dev.sayhi.agent.hub.business.DocumentReader;
import dev.sayhi.agent.hub.business.RunBusiness;
import dev.sayhi.agent.hub.control.HubAuthority;
import dev.sayhi.agent.hub.control.RunPolicies;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.manager.RunManager;
import dev.sayhi.agent.hub.report.RunReportWriter;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
public class RunController {
    private final ProjectProperties settings;
    private final RunBusiness business;
    private final RunRepository repository;
    private final RunReportWriter reports;
    private final DocumentReader documents;
    private final WorkspaceProvider workspace;
    private final RunManager manager;
    private final HubAuthority authority;
    private final RunPolicies policies;

    public RunController(ProjectProperties settings, RunBusiness business, RunRepository repository,
                         RunReportWriter reports, DocumentReader documents, WorkspaceProvider workspace, RunManager manager,
                         HubAuthority authority, RunPolicies policies) {
        this.settings = settings;
        this.business = business;
        this.repository = repository;
        this.reports = reports;
        this.documents = documents;
        this.workspace = workspace;
        this.manager = manager;
        this.authority = authority;
        this.policies = policies;
    }

    @GetMapping("/roles")
    public Set<String> roles() {
        return authority.managed() ? authority.current().roles() : settings.roles().keySet();
    }

    @PostMapping(value = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RunAccepted> submit(@RequestBody SubmitRunRequest request) {
        return accepted(business.submit(request, List.of()));
    }

    @PostMapping(value = "/runs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<RunAccepted> upload(@RequestPart("request") SubmitRunRequest request,
                                             @RequestPart("files") List<MultipartFile> files) {
        authority.requireSubmit();
        return accepted(business.submit(request, documents.read(files)));
    }

    private ResponseEntity<RunAccepted> accepted(RunAccepted accepted) {
        return ResponseEntity.accepted().location(URI.create(accepted.statusUrl())).body(accepted);
    }

    @PostMapping(value = "/attachments/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = "text/plain;charset=UTF-8")
    public String preview(@RequestPart("file") MultipartFile file) {
        authority.requireSubmit();
        return documents.read(List.of(file)).getFirst().text();
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail tooLarge() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE, "单个文件不超过 10 MB，合计不超过 20 MB");
    }

    @GetMapping("/runs/{id}")
    public RunDetail getRun(@PathVariable String id, @RequestParam(required = false) String threadId) {
        var run = repository.getRun(id);
        if (threadId != null && !threadId.equals(run.threadId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "该轮不存在或不属于此话题");
        }
        return run;
    }

    /** 仅返回当前用户能否撤回、停止或终止，不向其他项目成员公开外部身份的绑定账户。 */
    @GetMapping("/runs/{id}/can-manage")
    public boolean canManage(@PathVariable String id) {
        return policies.canManage(id, authority.current());
    }

    @GetMapping(value = "/runs/{id}/attachments/{fileNo}", produces = "text/plain;charset=UTF-8")
    public String attachment(@PathVariable String id, @PathVariable int fileNo) throws IOException {
        var run = repository.getRun(id);
        if (run.attachments().stream().noneMatch(file -> file.fileNo() == fileNo)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "附件不存在");
        }
        return Files.readString(workspace.attachment(run.runId(), fileNo));
    }

    @GetMapping("/threads")
    public List<ThreadSummary> threads() {
        return repository.threads();
    }

    @GetMapping("/threads/{id}")
    public ThreadDetail thread(@PathVariable String id) {
        return repository.thread(id);
    }

    @GetMapping("/threads/{id}/dialogue")
    public ResponseEntity<String> dialogue(@PathVariable String id) {
        var thread = repository.thread(id);
        var runs = thread.runs().reversed().stream().map(r -> repository.getRun(r.runId())).toList();
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=conversation-" + thread.thread().threadId() + ".md")
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                .body(reports.conversation(runs));
    }

    @PostMapping("/threads/{id}/close")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void close(@PathVariable String id) {
        authority.requireSubmit();
        business.closeThread(id);
    }

    @GetMapping("/runs/{id}/report")
    public ResponseEntity<String> report(@PathVariable String id) {
        RunDetail run = repository.getRun(id);
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=review-" + run.runId() + ".md")
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8")).body(reports.markdown(run));
    }

    @GetMapping(value = "/runs/{id}/report.html", produces = "text/html;charset=UTF-8")
    public String html(@PathVariable String id) throws IOException {
        return reports.html(repository.getRun(id));
    }

    @GetMapping("/runs/{id}/usage")
    public ResponseEntity<Map<String, Object>> usage(@PathVariable String id) {
        var run = repository.getRun(id);
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=usage-" + run.runId() + ".json")
                .body(reports.usage(run));
    }

    public record Project(String projectId, String environment, Set<String> roles, int discussionReplyLimit,
                          boolean canSubmit, boolean allowReview, String askMode, String reviewMode,
                          String mode, boolean admin, String account, long runTokenLimit) {}

    @GetMapping("/project")
    public Project project() {
        var identity = authority.current();
        return new Project(settings.projectId(), settings.environment(), roles(), settings.discussionReplyLimit(),
                identity.canSubmit(), !"DISABLED".equals(identity.reviewMode()), identity.askMode(), identity.reviewMode(),
                settings.mode().name(), identity.admin(), identity.account(), settings.runTokenLimit());
    }

    @PostMapping("/runs/{id}/summarize")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void summarize(@PathVariable String id) {
        var run = repository.getRun(id);
        authority.policy(authority.user(), run.type(), run.role());
        manager.requestSummary(id, authority.current().account());
    }

    public record CollabAnswerRequest(String answer) {}
    public record TerminationRequest(String questionId) {}

    /** 补答按 runId + questionId 定位。鉴权沿用审批入口，并复核当前策略是否仍免审批。 */
    @PostMapping("/runs/{id}/collab/questions/{questionId}/answer")
    public CollabReceipt answer(@PathVariable String id, @PathVariable String questionId,
                                @RequestBody CollabAnswerRequest request) {
        var run = repository.getRun(id);
        if (run.type() != RunType.COLLAB) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该任务不是协作轮");
        }
        var policy = authority.policy(authority.user(), run.type(), run.role());
        String text = request == null || request.answer() == null ? "" : request.answer().strip();
        if (text.isBlank() || text.length() > 4000 || !SecretRedactor.redact(text).equals(text)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写 1 到 4000 字的脱敏答复");
        }
        var receipt = manager.answerQuestion(id, questionId, text, policy);
        if (receipt.status() == RunStatus.INTERRUPTED && receipt.receipt() == null) {
            reports.publish(repository.getRun(id));
            throw new ResponseStatusException(HttpStatus.CONFLICT, "项目、角色或模型策略已变化，协作已停止，请重新提交");
        }
        return receipt;
    }

    @PostMapping("/runs/{id}/collab/terminate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void terminate(@PathVariable String id, @RequestBody TerminationRequest request) {
        var run = repository.getRun(id);
        if (run.type() != RunType.COLLAB) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该任务不是协作轮");
        }
        manager.terminate(id, request.questionId(), authority.current());
        reports.publish(repository.getRun(id));
    }

    @PostMapping("/runs/{id}/cancel")
    public RunAccepted cancel(@PathVariable String id, @RequestBody CancelRunRequest request) {
        var result = manager.cancel(id, request.expectedStatus(), request.expectedVersion(), authority.current());
        var run = repository.getRun(id);
        if (!run.steps().isEmpty()) {
            reports.publish(run);
        }
        return result;
    }

    @PostMapping("/runs/titles")
    public Map<String, String> titles(@RequestBody List<String> ids) {
        return repository.titles(ids);
    }

    @GetMapping("/runs")
    public RunPage runs(@RequestParam(defaultValue = "activity") String view,
                        @RequestParam(required = false) RunStatus status,
                        @RequestParam(required = false) Long cursor,
                        @RequestParam(defaultValue = "20") int limit) {
        var identity = authority.current();
        if (status != null && !RunPage.STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该状态不在项目任务列表中");
        }
        if ((cursor != null && cursor <= 0) || limit < 1 || limit > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cursor 须为正整数，limit 须在 1 到 50 之间");
        }
        return repository.listRuns(mine(view), identity.account(), status, cursor, limit);
    }

    @GetMapping("/usage")
    public UsageReport usage(@RequestParam long from, @RequestParam long to,
                             @RequestParam(defaultValue = "activity") String view) {
        var identity = authority.current();
        Duration span = Duration.between(Instant.ofEpochMilli(from), Instant.ofEpochMilli(to));
        if (from >= to || span.compareTo(Duration.ofDays(31)) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "开始时间须早于结束时间，范围最多 31 天");
        }
        return repository.usage(from, to, mine(view), identity.account());
    }

    private boolean mine(String view) {
        return switch (view) {
            case "activity" -> false;
            case "mine" -> true;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "view 只支持 activity 或 mine");
        };
    }

    @PostMapping("/runs/{id}/stop")
    public ResponseEntity<RunAccepted> stop(@PathVariable String id, @RequestBody StopRunRequest request) {
        var receipt = manager.stop(id, request.executionId(), authority.current());
        return receipt.status() == RunStatus.RUNNING ? accepted(receipt) : ResponseEntity.ok(receipt);
    }
}
