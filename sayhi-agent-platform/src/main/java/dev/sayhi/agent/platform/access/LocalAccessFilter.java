package dev.sayhi.agent.platform.access;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 本机平台只接受回环地址和本站浏览器请求。 */
@Component
public class LocalAccessFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String host = request.getServerName();
        String origin = request.getHeader("Origin");
        String expected = "http://" + host + ":" + request.getServerPort();
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()
                || !Set.of("localhost", "127.0.0.1").contains(host)
                || (origin != null && !expected.equals(origin))) {
            response.sendError(403);
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        chain.doFilter(request, response);
    }
}
