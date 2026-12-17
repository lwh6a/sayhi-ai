package dev.sayhi.agent.worker;

import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.TokenUsage;

/** Hub 实现步骤记录与会话复用。Worker 执行模型调用时不持有数据库事务。 */
public interface StepRecorder {
    record Session(String id, long previousTokens, int exchanges) {}

    record Progress(String provider, String model, int modelCalls, int tools, int failedTools,
                    int compactions, TokenUsage usage, long sessionTokens) {}

    Session startStep(RunDetail run, int step, String role, String prompt);

    void progress(String runId, int step, Progress progress);

    void finishStep(String runId, int step, String sessionId, String answer, long sessionTokens);
}
