package dev.sayhi.agent.platform.access;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sayhi.platform")
public record PlatformSettings(String adminToken, int hubPort, String hubToken, Map<Integer, String> hubTokens,
                               List<Account> accounts, List<Binding> bindings) {
    public PlatformSettings {
        if (accounts == null) accounts = List.of();
        var tokens = hubTokens == null ? new HashMap<Integer, String>() : new HashMap<>(hubTokens);
        if (hubToken != null && !hubToken.isBlank()) tokens.putIfAbsent(hubPort, hubToken);
        hubTokens = Map.copyOf(tokens);
        if (bindings == null) bindings = List.of();
    }

    public enum Role { ADMIN, MEMBER, REVIEWER, VIEWER }

    public record Account(String name, String token, Role role, Set<String> projects) {}

    public record Binding(String project, String subject, String account) {}

    public boolean localMode() {
        return adminToken == null || adminToken.isBlank();
    }
}
