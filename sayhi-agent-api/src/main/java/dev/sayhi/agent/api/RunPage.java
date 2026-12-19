package dev.sayhi.agent.api;

import java.time.Instant;
import java.util.List;

/** 项目任务摘要只包含定位与状态，不含正文、附件或失败详情。 */
public record RunPage(List<Item> items, String nextCursor) {

    public record Item(String runId, String threadId, RunType type, RunStatus status, Instant createdAt) {}

    public static final List<RunStatus> STATUSES = List.of(RunStatus.WAITING_USER, RunStatus.PENDING_APPROVAL,
            RunStatus.QUEUED, RunStatus.RUNNING, RunStatus.INTERRUPTED, RunStatus.FAILED);
}
