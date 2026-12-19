package dev.sayhi.agent.api;

import java.time.Instant;
import java.util.List;

public record RunDetail(String runId, String threadId, String requestId, RunType type, String role,
                        String message, RunStatus status, String projectId, String environment,
                        String codeSha, String agentSha, String configHash, String piVersion,
                        Instant createdAt, Instant startedAt, Instant finishedAt, String error,
                        List<StepResult> steps, TokenUsage usage, List<AttachmentInfo> attachments,
                        DiscussionInfo discussion, CollabInfo collaboration, String submittedBy, long runTokenLimit,
                        String executionId, String stopBy, Instant stopAt) {
    public long getUnconfirmedSteps() {
        return steps.stream().filter(step -> !step.usageState().confirmed()).count();
    }
}
