package dev.sayhi.agent.hub.controller;

import dev.sayhi.agent.api.AuditPage;
import dev.sayhi.agent.api.RunAccepted;
import dev.sayhi.agent.hub.bot.FeishuBridge;
import dev.sayhi.agent.hub.business.ProjectMemory;
import dev.sayhi.agent.hub.control.HubAuthority;
import dev.sayhi.agent.hub.dao.RunAudit;
import dev.sayhi.agent.hub.job.Routine;
import dev.sayhi.agent.hub.job.RoutineService;
import dev.sayhi.agent.worker.ProjectProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
public class HubAdminController {
    private final ProjectProperties settings;
    private final HubAuthority authority;
    private final ProjectMemory memory;
    private final RoutineService routines;
    private final ObjectProvider<FeishuBridge> feishu;
    private final String eventToken;
    private final RunAudit audit;

    public HubAdminController(ProjectProperties settings, HubAuthority authority, ProjectMemory memory,
                              RoutineService routines, ObjectProvider<FeishuBridge> feishu, RunAudit audit,
                              @Value("${sayhi.hub.autonomy.event-token:}") String eventToken,
                              @Value("${sayhi.hub.service-token:}") String serviceToken) {
        this.settings = settings;
        this.authority = authority;
        this.memory = memory;
        this.routines = routines;
        this.feishu = feishu;
        this.audit = audit;
        if (!eventToken.isBlank() && (eventToken.length() < 32 || eventToken.equals(serviceToken))) {
            throw new IllegalArgumentException("事件密钥应独立配置且至少 32 个字符");
        }
        this.eventToken = eventToken;
    }

    public record Status(String mode, boolean registered, String feishu, boolean notifications,
                         String zone, String heartbeatHours, boolean events) {}

    @GetMapping("/audit")
    public AuditPage audit(@RequestParam(required = false) String runId, @RequestParam(required = false) Long before,
                           @RequestParam(defaultValue = "50") int limit) {
        authority.requireAudit();
        return audit.page(runId, before, limit);
    }

    @GetMapping("/runtime")
    public Status status() {
        authority.requireAdmin();
        var channel = feishu.getIfAvailable();
        return new Status(settings.mode().name(), authority.registered(), channel == null ? "OFF" : channel.state(),
                channel != null && channel.destination() != null, routines.zone(), routines.heartbeatHours(),
                !eventToken.isBlank());
    }

    @GetMapping("/memories")
    public List<ProjectMemory.Entry> memories() {
        authority.requireAdmin();
        return memory.list();
    }

    @PostMapping("/memories")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveMemory(@RequestBody ProjectMemory.Entry entry) {
        authority.requireAdmin();
        memory.save(entry, authority.current().account());
    }

    @DeleteMapping("/memories/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteMemory(@PathVariable String id) {
        authority.requireAdmin();
        memory.delete(id);
    }

    @GetMapping("/routines")
    public List<Routine.State> routines() {
        authority.requireAdmin();
        return routines.list();
    }

    @PostMapping("/routines")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveRoutine(@RequestBody Routine rule) {
        authority.requireAdmin();
        if (rule.enabled() && rule.kind() == Routine.Kind.EVENT && eventToken.isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在 Hub 设置独立的事件密钥");
        }
        routines.save(rule);
    }

    @DeleteMapping("/routines/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRoutine(@PathVariable String name) {
        authority.requireAdmin();
        routines.delete(name);
    }

    public record Event(String eventId, String content) {}

    @PostMapping("/events/{name}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public RunAccepted event(@PathVariable String name, @RequestBody Event event,
                             @RequestHeader(value = "Authorization", defaultValue = "") String auth) {
        if (eventToken.isBlank() || !MessageDigest.isEqual(("Bearer " + eventToken).getBytes(StandardCharsets.UTF_8),
                auth.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "事件入口未启用或密钥无效");
        }
        return routines.event(name, event.eventId(), event.content());
    }
}
