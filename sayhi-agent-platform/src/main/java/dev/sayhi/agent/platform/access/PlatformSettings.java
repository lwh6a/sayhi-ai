package dev.sayhi.agent.platform.access;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sayhi.platform")
public record PlatformSettings(String adminToken, Map<Integer, String> hubTokens, List<Account> accounts) {
    public PlatformSettings {
        if (accounts == null) accounts = List.of();
        if (hubTokens == null) hubTokens = Map.of();
    }

    public enum Role { ADMIN, MEMBER, REVIEWER, VIEWER }

    public record Account(String name, String token, Role role, Set<String> projects) {}

    public boolean localMode() {
        return adminToken == null || adminToken.isBlank();
    }
}
