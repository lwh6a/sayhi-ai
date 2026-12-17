package dev.sayhi.agent.hub.controller;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.SubmitRunRequest;
import dev.sayhi.agent.api.ThreadDetail;
import dev.sayhi.agent.api.ThreadSummary;
import dev.sayhi.agent.hub.business.DocumentReader;
import dev.sayhi.agent.hub.business.RunBusiness;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.report.RunReportWriter;
import dev.sayhi.agent.worker.ProjectProperties;
import dev.sayhi.agent.worker.workspace.WorkspaceProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.List;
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

    public RunController(ProjectProperties settings, RunBusiness business, RunRepository repository,
                         RunReportWriter reports, DocumentReader documents, WorkspaceProvider workspace) {
        this.settings = settings;
        this.business = business;
        this.repository = repository;
        this.reports = reports;
        this.documents = documents;
        this.workspace = workspace;
    }

    @GetMapping("/roles")
    public Set<String> roles() {
        return settings.roles().keySet();
    }

    @PostMapping(value = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RunAccepted> submit(@RequestBody SubmitRunRequest request) {
        return accepted(business.submit(request, List.of()));
    }

    @PostMapping(value = "/runs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<RunAccepted> upload(@RequestPart("request") SubmitRunRequest request,
                                             @RequestPart("files") List<MultipartFile> files) {
        return accepted(business.submit(request, documents.read(files)));
    }

    private ResponseEntity<RunAccepted> accepted(RunAccepted accepted) {
        return ResponseEntity.accepted().location(URI.create(accepted.statusUrl())).body(accepted);
    }

    @PostMapping(value = "/attachments/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = "text/plain;charset=UTF-8")
    public String preview(@RequestPart("file") MultipartFile file) {
        return documents.read(List.of(file)).getFirst().text();
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail tooLarge() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE, "单个文件不超过 10 MB，合计不超过 20 MB");
    }

    @GetMapping("/runs/{id}")
    public RunDetail getRun(@PathVariable String id) {
        return repository.getRun(id);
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

    public record Project(String projectId, String environment, Set<String> roles) {}

    @GetMapping("/project")
    public Project project() {
        return new Project(settings.projectId(), settings.environment(), roles());
    }
}
