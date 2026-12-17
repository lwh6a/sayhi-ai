package dev.sayhi.agent.api;

import java.time.Instant;

public record ThreadSummary(String threadId, String title, boolean closed, Instant updatedAt) {}
