package dev.sayhi.agent.api;

/** 只停止确认时看到的那次执行。补答后重新领取会生成新编号。 */
public record StopRunRequest(String executionId) {}
