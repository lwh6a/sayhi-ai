package dev.sayhi.agent.api;

public record RunAccepted(String runId, String threadId, RunStatus status, String statusUrl) {}
