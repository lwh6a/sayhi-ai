package dev.sayhi.agent.api;

/** 首次提问可省略 threadId。重投同一条消息沿用 requestId，追问换新 requestId。 */
public record SubmitRunRequest(String requestId, String threadId, RunType type, String role, String message,
                               Long runTokenLimit) {
    public SubmitRunRequest(String requestId, String threadId, RunType type, String role, String message) {
        this(requestId, threadId, type, role, message, null);
    }
}
