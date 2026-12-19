package dev.sayhi.agent.api;

/**
 * 撤回待执行轮次。expectedStatus 是页面所见状态，只允许 PENDING_APPROVAL 或 QUEUED；
 * 协作轮另带页面所见的 collaboration.stateVersion，避免同一轮重新排队后被旧页面撤回。
 */
public record CancelRunRequest(RunStatus expectedStatus, Integer expectedVersion) {}
