package dev.sayhi.agent.api.control;

import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.RunType;
import dev.sayhi.agent.api.TokenUsage;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public record HubOverview(HubInfo info, Map<RunStatus, Long> counts, List<Task> tasks, List<Usage> usage) {
    public record Task(String runId, String threadId, String title, RunType type, String role, RunStatus status,
                       Instant createdAt, String submittedBy, String decidedBy, Instant decidedAt,
                       String note, long tokens, Map<String, String> models, long runTokenLimit, long unconfirmedSteps) {}

    public record Usage(String role, String provider, String model, long steps, TokenUsage tokens, long unconfirmedSteps) {}
}
