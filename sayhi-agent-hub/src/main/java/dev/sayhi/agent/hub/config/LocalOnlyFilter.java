package dev.sayhi.agent.hub.config;

import dev.sayhi.agent.hub.control.HubAuthority;
import dev.sayhi.agent.worker.ProjectProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 本机 Hub。管理令牌、浏览器短期凭据和事件密钥不能互换。 */
@Component
public class LocalOnlyFilter extends OncePerRequestFilter {
    private final String projectKey;
    private final String serviceToken;
    private final HubAuthority authority;

    public LocalOnlyFilter(ProjectProperties settings, HubAuthority authority,
                           @Value("${sayhi.hub.service-token:}") String serviceToken) {
        this.projectKey = settings.projectId() + "~" + settings.environment();
        this.serviceToken = serviceToken;
        this.authority = authority;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = request.getServerName();
        String path = request.getServletPath();
        String origin = request.getHeader("Origin");
        String expected = "http://" + host + ":" + request.getServerPort();
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()
                || !Set.of("localhost", "127.0.0.1").contains(host)) {
            response.sendError(403);
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        boolean control = path.startsWith("/api/v1/control/");
        boolean event = path.matches("/api/v1/events/[A-Za-z0-9_-]{1,64}");
        if (origin != null && !expected.equals(origin)) {
            if (control || event || !authority.acceptsOrigin(origin)) {
                response.sendError(403);
                return;
            }
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.setHeader("Vary", "Origin");
            response.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, X-SayHi-Project");
            response.setHeader("Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS");
            if ("OPTIONS".equals(request.getMethod())) {
                response.setStatus(204);
                return;
            }
        }
        String target = request.getHeader("X-SayHi-Project");
        if (target != null && !projectKey.equals(target)) {
            response.sendError(409, "Hub 项目或环境已变更");
            return;
        }
        String header = request.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
        if (control) {
            if (!authority.managed() || !matches(token) || (target == null && !path.equals("/api/v1/control/info"))) {
                response.sendError(401);
                return;
            }
        } else if (event) {
            // 事件控制器按具体事件校验密钥，不能使用普通项目令牌。
            if (!"POST".equals(request.getMethod()) || origin != null) {
                response.sendError(403);
                return;
            }
        } else if (authority.managed()) {
            if ("/".equals(path) || "/index.html".equals(path)) {
                response.sendRedirect(authority.projectPage());
                return;
            }
            if (!projectKey.equals(target) || !authority.authenticate(request, token)) {
                response.sendError(401);
                return;
            }
        } else if (!serviceToken.isBlank() && !matches(token)) {
            response.sendError(401);
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean matches(String token) {
        return !serviceToken.isBlank() && MessageDigest.isEqual(serviceToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }
}
