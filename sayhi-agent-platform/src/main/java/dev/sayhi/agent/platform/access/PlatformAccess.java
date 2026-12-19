package dev.sayhi.agent.platform.access;

import dev.sayhi.agent.platform.access.PlatformSettings.Role;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PlatformAccess {
    public record User(String name, Role role, Set<String> projects, boolean local) {
        public boolean allows(String key) {
            return role == Role.ADMIN || projects.contains(key);
        }

        public boolean canSubmit() {
            return role == Role.ADMIN || role == Role.MEMBER;
        }

        public boolean canApprove() {
            return role == Role.ADMIN || role == Role.REVIEWER;
        }
    }

    private final PlatformSettings settings;
    private final HttpServletRequest request;
    private final Map<String, User> users = new HashMap<>();

    public PlatformAccess(PlatformSettings settings, HttpServletRequest request) {
        this.settings = settings;
        this.request = request;
        users.put("admin", new User("admin", Role.ADMIN, Set.of(), settings.localMode()));
        var tokens = new HashSet<String>();
        tokens.add(settings.adminToken());
        for (var account : settings.accounts()) {
            if (settings.localMode() || account.name() == null || account.name().isBlank() || account.name().length() > 100
                    || users.containsKey(account.name()) || account.role() == null || account.role() == Role.ADMIN
                    || account.token() == null || account.token().isBlank() || !tokens.add(account.token())
                    || account.projects() == null || account.projects().isEmpty()) {
                throw new IllegalStateException("请配置管理员令牌，并为各账号设置唯一名称、独立令牌、角色和项目范围");
            }
            users.put(account.name(), new User(account.name(), account.role(), account.projects(), false));
        }
    }

    public User current() {
        if (settings.localMode()) return users.get("admin");
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) return authenticate(header.substring(7));
        var session = request.getSession(false);
        User user = session == null ? null : users.get(session.getAttribute("account"));
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录管理平台");
        return user;
    }

    public User admin() {
        var user = current();
        if (user.role() != Role.ADMIN) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理员权限");
        return user;
    }

    public User project(String key) {
        var user = current();
        if (!user.allows(key)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有该项目的访问权限");
        return user;
    }

    public User submitter(String key) {
        var user = project(key);
        if (!user.canSubmit()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有任务提交权限");
        return user;
    }

    /** 外部身份必须由管理员显式绑定，不能拿群昵称冒充平台用户。 */
    public User resolve(String project, String subject, boolean external) {
        String name = subject;
        if (external) {
            name = settings.bindings().stream()
                    .filter(b -> project.equals(b.project()) && subject.equals(b.subject()))
                    .map(PlatformSettings.Binding::account).findFirst().orElse("");
        }
        var user = users.get(name);
        if (user == null || !user.allows(project)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此身份没有项目权限");
        }
        return user;
    }

    public User login(String token) {
        var user = authenticate(token);
        logout();
        request.getSession(true).setAttribute("account", user.name());
        return user;
    }

    public void logout() {
        var session = request.getSession(false);
        if (session != null) session.invalidate();
    }

    private User authenticate(String token) {
        if (settings.localMode()) return users.get("admin");
        if (token == null || token.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请填写令牌");
        byte[] provided = token.getBytes(StandardCharsets.UTF_8);
        if (MessageDigest.isEqual(provided, settings.adminToken().getBytes(StandardCharsets.UTF_8))) {
            return users.get("admin");
        }
        for (var account : settings.accounts()) {
            if (MessageDigest.isEqual(provided, account.token().getBytes(StandardCharsets.UTF_8))) {
                return users.get(account.name());
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "访问令牌无效");
    }
}
