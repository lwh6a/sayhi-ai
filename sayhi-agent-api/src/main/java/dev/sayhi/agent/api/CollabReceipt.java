package dev.sayhi.agent.api;

/** 同文补答返回首次受理的回执及本次读取到的任务状态。 */
public record CollabReceipt(String questionId, String receipt, RunStatus status) {}
