package dev.sayhi.agent.api;

import java.util.List;

public record ThreadDetail(ThreadSummary thread, List<SessionInfo> sessions, List<RunSummary> runs) {}
