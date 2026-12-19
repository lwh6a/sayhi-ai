package dev.sayhi.agent.hub.control;

import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.control.ExecutionPolicy;
import dev.sayhi.agent.api.control.HubAccess;
import dev.sayhi.agent.api.control.HubAccess.Identity;
import dev.sayhi.agent.api.control.HubAccess.Operation;
import dev.sayhi.agent.api.control.HubAccess.Source;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.worker.ProjectProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Component
public class HubAuthority {
    private static final Logger log = LoggerFactory.getLogger(HubAuthority.class);
    private static final String IDENTITY = HubAuthority.class.getName();
    private static final SecureRandom RANDOM = new SecureRandom();
    private record Entry(Identity identity, long expiresAt) {}

    private final Map<String, Entry> grants = new ConcurrentHashMap<>();
    private final String key;
    private final URI endpoint;
    private final RestClient platform;
    private final HttpServletRequest request;
    private volatile boolean registered;
    private volatile boolean warned;

    public HubAuthority(ProjectProperties settings, HttpServletRequest request,
                        @Value("${server.port}") int port, @Value("${sayhi.hub.platform-endpoint}") URI endpoint,
                        @Value("${sayhi.hub.service-token:}") String token) {
        this.key = settings.projectId() + "~" + settings.environment();
        this.request = request;
        this.endpoint = endpoint;
        if (settings.mode() == HubAccess.Mode.STANDALONE) {
            platform = null;
            return;
        }
        if (token.length() < 32 || !"http".equals(endpoint.getScheme()) || endpoint.getPort() < 1024
                || !Set.of("127.0.0.1", "localhost").contains(endpoint.getHost())
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !endpoint.getPath().isEmpty()) {
            throw new IllegalArgumentException("托管模式需要至少 32 字符的 Hub 服务令牌和本机 Platform 地址（不含路径）");
        }
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(6));
        platform = RestClient.builder().baseUrl(endpoint + "/api/hubs/" + port)
                .requestFactory(factory).defaultHeader("X-SayHi-Project", key)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    public boolean managed() {
        return platform != null;
    }

    public boolean registered() {
        return registered;
    }

    public String projectPage() {
        return endpoint + "/projects/" + key;
    }

    public boolean acceptsOrigin(String origin) {
        return managed() && (endpoint.toString().equals(origin)
                || ("http://localhost:" + endpoint.getPort()).equals(origin)
                || ("http://127.0.0.1:" + endpoint.getPort()).equals(origin));
    }

    @Scheduled(initialDelay = 1500, fixedDelay = 15000)
    public void register() {
        long now = System.currentTimeMillis();
        grants.values().removeIf(g -> g.expiresAt() <= now);
        if (!managed()) return;
        try {
            platform.post().uri("/register").retrieve().toBodilessEntity();
            if (!registered) log.info("Hub 已登记到 Platform，项目 {}", key);
            registered = true;
            warned = false;
        } catch (RestClientException e) {
            registered = false;
            if (e instanceof RestClientResponseException failure && failure.getStatusCode().is4xxClientError()) {
                grants.clear();
            }
            if (!warned) log.warn("Hub 尚未登记，检查本机 Platform 端口和服务令牌。稍后重试。");
            warned = true;
        }
    }

    public HubAccess.Grant issue(Identity identity) {
        if (!managed() || identity == null || identity.account() == null || identity.account().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权申请项目访问凭据");
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        long expires = System.currentTimeMillis() + Duration.ofMinutes(3).toMillis();
        grants.put(token, new Entry(identity, expires));
        return new HubAccess.Grant(token, expires);
    }

    public boolean authenticate(HttpServletRequest call, String token) {
        var entry = grants.get(token);
        if (entry == null || entry.expiresAt() <= System.currentTimeMillis()) return false;
        call.setAttribute(IDENTITY, entry.identity());
        return true;
    }

    public Identity current() {
        if (!managed()) return new Identity("local", true, true, Set.of(), "OPEN", "OPEN", true);
        var identity = (Identity) request.getAttribute(IDENTITY);
        if (identity == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "项目授权已失效");
        return identity;
    }

    public void requireSubmit() {
        if (!current().canSubmit()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号无提交权限");
    }

    public void requireAdmin() {
        if (!current().admin()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理员权限");
    }

    public Subject user() {
        requireSubmit();
        return new Subject(Source.USER, current().account());
    }

    /** 提交和每次分配步骤前复核。已启动的步骤仍在 Hub 收尾。 */
    public ExecutionPolicy policy(Subject subject, RunType type, String role) {
        if (!managed()) return new ExecutionPolicy(subject.actor(), false, 0, "", Map.of(), "local");
        return authorize("/policy", new Operation(subject, type, role), ExecutionPolicy.class);
    }

    public void requireAudit() {
        requireAdmin();
        if (managed() && !authorize("/audit-access", new Subject(Source.USER, current().account()), Boolean.class)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有项目审计权限");
        }
    }

    private <T> T authorize(String path, Object requestBody, Class<T> responseType) {
        try {
            var result = platform.post().uri(path).body(requestBody).retrieve().body(responseType);
            if (result != null) return result;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is4xxClientError()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "平台未授权此身份、项目或协作流程");
            }
        } catch (RestClientException ignored) {
            // 不泄露连接信息，不降级成本地策略。
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法取得平台授权，请稍后再试");
    }

    public HubAccess.DevelopmentAccess developmentAccess(Subject subject) {
        if (managed()) return authorize("/development-access", subject, HubAccess.DevelopmentAccess.class);
        return new HubAccess.DevelopmentAccess(subject.actor(), true, true, subject.source() == Source.USER);
    }

    public ExecutionPolicy developmentPolicy(Subject subject) {
        if (managed()) return policy(subject, RunType.COLLAB, null);
        // 只有开发任务需要在独立模式下区分提交与代码审批身份。
        return new ExecutionPolicy(subject.actor(), false, 0, "", Map.of());
    }
}
