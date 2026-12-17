package dev.sayhi.agent.api;

import java.time.Instant;

public record SessionInfo(String sessionId, String role, int exchanges, long sessionTokens,
                          boolean active, Instant updatedAt) {}
