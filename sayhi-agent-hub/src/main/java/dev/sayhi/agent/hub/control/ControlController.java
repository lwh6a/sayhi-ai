package dev.sayhi.agent.hub.control;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.control.ApprovalDecision;
import dev.sayhi.agent.api.control.ManagedSubmission;
import dev.sayhi.agent.api.control.HubInfo;
import dev.sayhi.agent.api.control.HubOverview;
import dev.sayhi.agent.hub.business.DocumentReader;
import dev.sayhi.agent.hub.business.RunBusiness;
import dev.sayhi.agent.hub.manager.RunManager;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Platform 和本机入口共用同一个 RunBusiness，任务只在 Hub 入队一次。 */
@RestController
@RequestMapping("/api/v1/control")
public class ControlController {
    private final RunBusiness business;
    private final RunManager manager;
    private final DocumentReader documents;
    private final RunPolicies policies;
    private final OverviewQuery overview;

    public ControlController(RunBusiness business, RunManager manager, DocumentReader documents,
                             RunPolicies policies, OverviewQuery overview) {
        this.business = business;
        this.manager = manager;
        this.documents = documents;
        this.policies = policies;
        this.overview = overview;
    }

    @GetMapping("/info")
    public HubInfo info() {
        return policies.info();
    }

    @GetMapping("/overview")
    public HubOverview overview() {
        return overview.load();
    }

    @ResponseStatus(HttpStatus.ACCEPTED)
    @PostMapping(value = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public RunAccepted submit(@RequestBody ManagedSubmission submission) {
        return business.submit(submission.request(), List.of(), submission.policy());
    }

    @ResponseStatus(HttpStatus.ACCEPTED)
    @PostMapping(value = "/runs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public RunAccepted upload(@RequestPart("request") ManagedSubmission submission,
                              @RequestPart("files") List<MultipartFile> files) {
        return business.submit(submission.request(), documents.read(files), submission.policy());
    }

    @PostMapping("/runs/{id}/decision")
    public RunAccepted decide(@PathVariable String id, @RequestBody ApprovalDecision decision) {
        return manager.decide(id, decision);
    }
}
