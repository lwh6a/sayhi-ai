package dev.sayhi.agent.api;

import java.util.List;

/**
 * 协作轮的有界状态，按 run 保存为一行 JSON。任务、问题和事件都有限额，不随步骤无限增长。
 * cursorStep 记录最后提交的步骤，piCalls 记录已开始的 Pi 步数。补答和终止不消耗步数。
 */
public record CollabState(int cursorStep, int piCalls, int taskLimit, int callLimit, String exitReason,
                          String summary, List<Task> tasks, List<Question> questions, List<Event> events) {

    public enum TaskStatus { PENDING, READY, RUNNING, BLOCKED, WAITING_USER, SUCCEEDED, FAILED, CANCELLED }

    public enum QuestionStatus { OPEN, ANSWERED, CANCELLED }

    public record Task(String taskId, String parentId, String owner, String goal, List<String> dependsOn,
                       TaskStatus status, Integer outputStep) {
        public Task withStatus(TaskStatus next) {
            return new Task(taskId, parentId, owner, goal, dependsOn, next, outputStep);
        }
    }

    public record Question(String questionId, String taskId, int stepNo, String question, String answer,
                           String responder, String receipt, QuestionStatus status) {}

    public record Event(long seq, String taskId, Integer stepNo, String type, String actor, String payload, long at) {}
}
