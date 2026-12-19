package dev.sayhi.agent.hub.development;

import dev.sayhi.agent.api.control.HubAccess.DevelopmentAccess;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/development")
class DevelopmentController {
    record Create(UUID nonce, String message) {}
    record Decision(String action, String digest, String note) {}
    record Page(boolean enabled, DevelopmentAccess access, List<DevelopmentStore.Row> items, boolean more,
                List<String> files, String repository, String title, Long externalTokenLimit, Long runTokenLimit) {}

    private final DevelopmentStore store;
    private final DevelopmentService service;
    private final DevelopmentCli cli;

    DevelopmentController(DevelopmentStore store, DevelopmentService service, DevelopmentCli cli) {
        this.store = store;
        this.service = service;
        this.cli = cli;
    }

    @GetMapping
    Page page(@RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页位置无效");
        var access = service.web().access();
        var rows = store.list(offset);
        var profile = cli.enabled() ? cli.profile() : null;
        return new Page(profile != null, access, rows.stream().limit(20).toList(), rows.size() > 20,
                profile == null ? List.of() : profile.files(), profile == null ? null : profile.repository(),
                profile == null ? null : profile.title(), profile == null ? null : profile.externalTokenLimit(),
                profile == null ? null : profile.runTokenLimit());
    }

    @PostMapping
    Map<String, String> submit(@RequestBody Create request) {
        if (request.nonce() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求编号");
        String id = service.submit(service.web(), request.nonce().toString(), request.message());
        return Map.of("id", id);
    }

    @GetMapping("/{id}")
    DevelopmentService.Detail get(@PathVariable UUID id) {
        return service.detail(service.web(), id.toString());
    }

    @GetMapping(value = "/{id}/patch/{reviewId}", produces = "text/plain;charset=UTF-8")
    String patch(@PathVariable UUID id, @PathVariable String reviewId) {
        return service.patch(service.web(), id.toString(), reviewId);
    }

    @PostMapping("/{id}/actions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decide(@PathVariable UUID id, @RequestBody Decision request) {
        service.decide(service.web(), id.toString(), request.action(), request.digest(), request.note());
    }
}
