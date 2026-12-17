package dev.sayhi.agent.api.control;

/** 批准时用项目当前策略复核任务快照。 */
public record ApprovalDecision(boolean approve, String note, ExecutionPolicy policy) {}
