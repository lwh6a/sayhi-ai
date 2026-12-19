package dev.sayhi.agent.worker;

import dev.sayhi.agent.api.CollabDecision;
import dev.sayhi.agent.api.DiscussionTurn;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.TokenUsage;
import dev.sayhi.agent.api.UsageState;
import java.util.Optional;

/** Hub 实现步骤记录与会话复用。Worker 执行模型调用时不持有数据库事务。 */
public interface StepRecorder {
    record Session(String id, long previousTokens, int exchanges) {}

    record Progress(String provider, String model, int modelCalls, int tools, int failedTools,
                    int compactions, TokenUsage usage, long sessionTokens, UsageState usageState) {}

    /** 用户先请求了汇总时，跳过尚未开始的定向答疑，不分配会话。 */
    Optional<Session> startStep(RunDetail run, int step, String role, String prompt, DiscussionTurn turn);

    void progress(String runId, int step, Progress progress);

    void finishStep(RunDetail run, int step, String sessionId, String answer, long sessionTokens,
                    DiscussionTurn.Question question);

    /** 协作步骤：步骤结果与一次结构化决定在同一事务提交。taskId 为本步执行的任务，汇总步骤为空。 */
    void finishCollabStep(RunDetail run, int step, String sessionId, String answer, long sessionTokens,
                          String taskId, CollabDecision decision);
}
