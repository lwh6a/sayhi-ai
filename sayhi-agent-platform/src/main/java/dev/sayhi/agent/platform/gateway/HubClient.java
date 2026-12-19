package dev.sayhi.agent.platform.gateway;

import dev.sayhi.agent.api.control.HubInfo;
import dev.sayhi.agent.api.control.HubAccess;
import dev.sayhi.agent.platform.access.PlatformSettings;
import dev.sayhi.agent.platform.project.Project;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

/** 只访问回环地址的固定 API。每次请求都带项目标识，端口被复用后由 Hub 拒绝误投。 */
@Component
public class HubClient {
    private final PlatformSettings settings;
    private final JdkClientHttpRequestFactory requests;

    public HubClient(PlatformSettings settings) {
        this.settings = settings;
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        this.requests = new JdkClientHttpRequestFactory(client);
        this.requests.setReadTimeout(Duration.ofSeconds(20));
    }

    public HubInfo inspect(int port) {
        var info = connect(port, null).get().uri("/control/info").retrieve().body(HubInfo.class);
        if (info == null || info.projectId() == null || !info.projectId().matches("[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}")
                || info.environment() == null || !info.environment().matches("[A-Za-z0-9_-][A-Za-z0-9._-]{0,49}")
                || info.mode() != HubAccess.Mode.MANAGED || info.roles() == null || info.roles().isEmpty()
                || info.allowedModels() == null || info.agentSha() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "请检查 Hub 版本、项目标识和环境");
        }
        return info;
    }

    public RestClient forProject(Project project) {
        return connect(project.port(), project.key());
    }

    private RestClient connect(int port, String projectKey) {
        if (port < 1024 || port > 65535) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写 1024 至 65535 之间的 Hub 端口");
        }
        String token = settings.hubTokens().getOrDefault(port, "");
        if (token.length() < 32) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请为此端口配置独立的 Hub 服务令牌");
        }
        var builder = RestClient.builder().requestFactory(requests)
                .baseUrl("http://127.0.0.1:" + port + "/api/v1")
                .defaultStatusHandler(HttpStatusCode::is3xxRedirection, (request, response) -> {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Hub 不允许重定向");
                });
        if (projectKey != null) builder.defaultHeader("X-SayHi-Project", projectKey);
        builder.defaultHeaders(headers -> headers.setBearerAuth(token));
        return builder.build();
    }

    public HubAccess.Route grant(Project project, HubAccess.Identity identity) {
        var grant = forProject(project).post().uri("/control/grants").body(identity)
                .retrieve().body(HubAccess.Grant.class);
        return new HubAccess.Route(project.key(), project.port(), grant);
    }
}
