package dev.sayhi.agent.api;

import java.time.Instant;

/** usage 是本步增量，previousTokens 和 sessionTokens 是执行前后的会话累计值。 */
public record StepResult(int stepNo, String role, String sessionId, RunStatus status,
                         String provider, String model, String prompt, String answer,
                         int modelCalls, int toolCalls, int failedTools, int compactions,
                         TokenUsage usage, long previousTokens, long sessionTokens,
                         Instant startedAt, Instant finishedAt, String error, DiscussionTurn turn,
                         UsageState usageState) {
    public String getUsageLabel() {
        return switch (usageState) {
            case NOT_SENT -> "未发送";
            case PENDING -> "待确认";
            case PROVISIONAL -> "暂计";
            case FINAL -> "已确认";
            case INCOMPLETE -> "记录不完整";
            case UNKNOWN -> "历史来源未知";
        };
    }
}
