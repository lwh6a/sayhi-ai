package dev.sayhi.agent.hub.config;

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

/** 本机单用户版本。限制来源，避免其他站点利用浏览器触发本地模型调用。 */
@Component
public class LocalOnlyFilter extends OncePerRequestFilter {
    private final String projectKey;
    private final String serviceToken;

    public LocalOnlyFilter(ProjectProperties settings, @Value("${sayhi.hub.service-token:}") String serviceToken) {
        this.projectKey = settings.projectId() + "~" + settings.environment();
        this.serviceToken = serviceToken;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = request.getServerName();
        String origin = request.getHeader("Origin");
        String expected = "http://" + host + ":" + request.getServerPort();
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()
                || !Set.of("localhost", "127.0.0.1").contains(host)
                || (origin != null && !expected.equals(origin))) {
            response.sendError(403);
            return;
        }
        String target = request.getHeader("X-SayHi-Project");
        if (target != null && !projectKey.equals(target)) {
            response.sendError(409, "Hub 项目或环境已变更");
            return;
        }
        if (serviceToken.isBlank() && "true".equals(request.getHeader("X-SayHi-Require-Auth"))) {
            response.sendError(403);
            return;
        }
        if (!serviceToken.isBlank()) {
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
                    ("Bearer " + serviceToken).getBytes(StandardCharsets.UTF_8))) {
                response.sendError(401);
                return;
            }
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        chain.doFilter(request, response);
    }
}
