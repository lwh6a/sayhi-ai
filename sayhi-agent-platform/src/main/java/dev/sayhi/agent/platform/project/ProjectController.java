package dev.sayhi.agent.platform.project;

import dev.sayhi.agent.api.control.HubOverview;
import dev.sayhi.agent.platform.access.PlatformAccess;
import dev.sayhi.agent.platform.billing.PriceBook;
import dev.sayhi.agent.platform.gateway.HubClient;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/platform")
public class ProjectController {
    private final PlatformAccess access;
    private final ProjectRegistry registry;
    private final HubClient hubs;
    private final PriceBook prices;

    public ProjectController(PlatformAccess access, ProjectRegistry registry, HubClient hubs, PriceBook prices) {
        this.access = access;
        this.registry = registry;
        this.hubs = hubs;
        this.prices = prices;
    }

    public record Registration(String name, int port) {}
    public record Overview(HubOverview hub, PriceBook.Bill bill) {}

    @GetMapping("/projects")
    public List<Project> projects() {
        var user = access.current();
        return registry.list().stream().filter(project -> user.allows(project.key())).toList();
    }

    @PostMapping("/projects")
    @ResponseStatus(HttpStatus.CREATED)
    public Project register(@RequestBody Registration request) {
        access.admin();
        return registry.register(request.port(), request.name());
    }

    @PutMapping("/projects/{key}")
    public Project update(@PathVariable String key, @RequestBody Project project) {
        access.admin();
        return registry.update(key, project);
    }

    @GetMapping("/projects/{key}/overview")
    public Overview overview(@PathVariable String key) {
        access.project(key);
        var hub = hubs.forProject(registry.get(key));
        var overview = hub.get().uri("/control/overview").retrieve().body(HubOverview.class);
        if (overview == null || !key.equals(overview.info().projectKey())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Hub 项目或环境不匹配");
        }
        return new Overview(overview, prices.estimate(overview.usage()));
    }

    @GetMapping("/prices")
    public List<PriceBook.Price> prices() {
        access.admin();
        return List.copyOf(prices.prices().values());
    }

    @PutMapping("/prices")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void savePrice(@RequestBody PriceBook.Price price) {
        access.admin();
        prices.save(price);
    }

    @DeleteMapping("/projects/{key}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void detach(@PathVariable String key) {
        access.admin();
        registry.detach(key);
    }
}
