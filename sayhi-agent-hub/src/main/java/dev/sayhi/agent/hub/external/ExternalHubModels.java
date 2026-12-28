package dev.sayhi.agent.hub.external;

import java.util.List;

/** 外部执行时间线的对外数据形状；与内部工单模型无关，不引用旧工程类。 */
public final class ExternalHubModels {

  private ExternalHubModels() {}

  public record Enabled(boolean enabled, String reason) {}

  public record ProjectView(String projectId, String name, String externalId) {}

  public record RunSummary(
      String projectId,
      String runId,
      String title,
      String state,
      String currentStage,
      String createdAt,
      String updatedAt,
      String parentRunId) {}

  public record TokenView(
      boolean known,
      long total,
      long input,
      long output,
      long cacheRead,
      long cacheCreation,
      boolean cacheIncluded,
      String note) {}

  public record StageView(
      String stage,
      String status,
      String client,
      String model,
      String sessionId,
      String attemptId,
      String startedAt,
      String endedAt,
      Integer exitCode,
      String terminal,
      String reason,
      TokenView tokens,
      String source,
      String reasonCode) {}

  /** 按会话拆分的真实终态用量；imported 表示来自外部导入。 */
  public record UsageRow(
      String agent,
      String stage,
      String sessionId,
      String model,
      boolean imported,
      String time,
      TokenView tokens) {}

  /** 单个 Agent 的已知小计；known=false 表示尚无已知用量，不得按 0 显示。 */
  public record AgentUsage(String agent, boolean known, TokenView tokens, int rows) {}

  public record UsageView(
      TokenView total,
      List<UsageRow> rows,
      int terminals,
      List<AgentUsage> agents,
      boolean codexCaptured) {}

  public record EventView(
      String eventId,
      String time,
      String agent,
      String stage,
      String attemptId,
      String type,
      String title,
      String body,
      String model,
      TokenView tokens,
      String sessionId,
      boolean nativeSession,
      String provenance,
      String source,
      String nativeId,
      String reasonCode) {}

  public record ArtifactView(
      String kind, String sha256, String file, String stage, String label, long bytes, String createdAt) {}

  public record DiffLine(String kind, Integer oldLine, Integer newLine, String text) {}

  public record ReviewView(
      boolean present,
      String verdict,
      String patchSha256,
      String model,
      String sessionId,
      String runtime,
      int turns,
      int tools,
      int denied,
      int exitCode,
      int blocking,
      String body,
      String sha256,
      String receivedAt,
      String source) {}

  public record DecisionView(
      String decisionId,
      String decision,
      String note,
      String patchSha256,
      String reviewSha256,
      String createdAt,
      boolean valid) {}

  public record Gate(
      boolean ready, boolean blocked, String patchSha256, String reviewSha256, String summary, List<String> problems) {}

  /** Hub 自主调度公开摘要；不包含程序路径、环境变量或完整命令。 */
  public record AutonomyView(
      boolean present,
      String status,
      String waitingOn,
      String currentStage,
      String action,
      String reasonCode,
      String route,
      String detail,
      String updatedAt) {}

  public record RunDetail(
      ProjectView project,
      RunSummary run,
      String brief,
      List<StageView> stages,
      List<EventView> events,
      List<ArtifactView> artifacts,
      List<DiffLine> diff,
      ReviewView review,
      Gate gate,
      List<DecisionView> decisions,
      String cursor,
      String url,
      int eventsTotal,
      UsageView usage,
      AutonomyView autonomy,
      String waitingOn) {}

  /** 汇总中的每个原工单仍保留自己的审批闸门与详情入口。 */
  public record AggregateRun(RunSummary run, Gate gate, String url, int eventsTotal) {}

  public record AggregateEvent(String runId, EventView event) {}

  /** 按 cacheIncluded 分桶，避免把两种输入口径混加。 */
  public record AggregateTokenBucket(
      boolean cacheIncluded, TokenView tokens, long inputWithoutCacheRead, int rows) {}

  public record AggregateUsage(
      List<AggregateTokenBucket> execution,
      List<AggregateTokenBucket> scheduling,
      int executionMissing,
      int schedulingMissing,
      int dedupedCount) {}

  public record RunAggregate(
      RunSummary run,
      List<AggregateRun> runs,
      List<AggregateEvent> events,
      AggregateUsage usage,
      List<String> warnings) {}

  public record DecisionRequest(
      String decision, String note, String patchSha256, String reviewSha256, Boolean acknowledged) {}

  public record ArchiveRequest(String reason, String stateVersion) {}

  public record UnarchiveRequest(String stateVersion) {}

  /** 统一收件箱状态分桶计数。 */
  public record InboxCounts(
      int pendingApproval,
      int running,
      int attention,
      int history,
      int total,
      int archivedCount) {
    public InboxCounts(int pendingApproval, int running, int attention, int history, int total) {
      this(pendingApproval, running, attention, history, total, 0);
    }
  }

  /** 跨项目收件箱轻量工单行；不含全量事件或完整差异正文。 */
  public record InboxItem(
      String projectId,
      String projectName,
      String runId,
      String shortRunId,
      String title,
      String state,
      String currentStage,
      String createdAt,
      String updatedAt,
      String parentRunId,
      String bucket,
      boolean canApprove,
      String approvalState,
      String approvalSummary,
      String decidedAt,
      String patchSha256,
      String shortPatchSha,
      String patchSummary,
      int changedFileCount,
      int linesAdded,
      int linesDeleted,
      String changeStat,
      String reviewSha256,
      String reviewVerdict,
      int reviewBlocking,
      String reviewModel,
      String autonomyStatus,
      String reasonCode,
      String url,
      boolean archived,
      boolean archivable,
      boolean restorable,
      String archiveReason,
      String archivedAt,
      String originalBucket,
      String stateVersion) {
    public InboxItem(
        String projectId,
        String projectName,
        String runId,
        String shortRunId,
        String title,
        String state,
        String currentStage,
        String createdAt,
        String updatedAt,
        String parentRunId,
        String bucket,
        boolean canApprove,
        String approvalState,
        String approvalSummary,
        String decidedAt,
        String patchSha256,
        String shortPatchSha,
        String patchSummary,
        int changedFileCount,
        int linesAdded,
        int linesDeleted,
        String changeStat,
        String reviewSha256,
        String reviewVerdict,
        int reviewBlocking,
        String reviewModel,
        String autonomyStatus,
        String reasonCode,
        String url) {
      this(
          projectId,
          projectName,
          runId,
          shortRunId,
          title,
          state,
          currentStage,
          createdAt,
          updatedAt,
          parentRunId,
          bucket,
          canApprove,
          approvalState,
          approvalSummary,
          decidedAt,
          patchSha256,
          shortPatchSha,
          patchSummary,
          changedFileCount,
          linesAdded,
          linesDeleted,
          changeStat,
          reviewSha256,
          reviewVerdict,
          reviewBlocking,
          reviewModel,
          autonomyStatus,
          reasonCode,
          url,
          false,
          false,
          false,
          "",
          "",
          "",
          "");
    }
  }

  /** 跨已授权项目的统一收件箱响应。 */
  public record InboxView(
      String generatedAt,
      String primaryProjectId,
      List<ProjectView> projects,
      InboxCounts counts,
      List<InboxItem> items) {}
}
