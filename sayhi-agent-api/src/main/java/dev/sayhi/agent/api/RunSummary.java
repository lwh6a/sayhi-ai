package dev.sayhi.agent.api;

import java.time.Instant;

public record RunSummary(String runId, String threadId, RunType type, String role,
                         String message, RunStatus status, Instant createdAt) {}
