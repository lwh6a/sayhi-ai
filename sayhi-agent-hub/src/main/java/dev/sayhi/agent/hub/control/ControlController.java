package dev.sayhi.agent.hub.control;

import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.api.control.ApprovalDecision;
import dev.sayhi.agent.api.control.HubAccess;
import dev.sayhi.agent.api.control.HubInfo;
import dev.sayhi.agent.api.control.HubOverview;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.manager.RunManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 只接受指定 Platform 发来的管理操作。正文和附件始终在项目接口处理。 */
@RestController
@RequestMapping("/api/v1/control")
public class ControlController {
    private final HubAuthority authority;
    private final RunManager manager;
    private final RunRepository runs;
    private final RunPolicies policies;
    private final OverviewQuery overview;

    public ControlController(HubAuthority authority, RunManager manager, RunRepository runs,
                             RunPolicies policies, OverviewQuery overview) {
        this.authority = authority;
        this.manager = manager;
        this.runs = runs;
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

    @PostMapping("/grants")
    public HubAccess.Grant grant(@RequestBody HubAccess.Identity identity) {
        return authority.issue(identity);
    }

    @GetMapping("/runs/{id}/scope")
    public HubAccess.Scope scope(@PathVariable String id) {
        var run = runs.getRun(id);
        return new HubAccess.Scope(run.type(), run.role());
    }

    @PostMapping("/runs/{id}/decision")
    public RunAccepted decide(@PathVariable String id, @RequestBody ApprovalDecision decision) {
        return manager.decide(id, decision);
    }
}
