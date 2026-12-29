package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * 长任务顺序队列（SH-03）持久化模型与工作台只读视图 DTO。
 * 与既有单工单收件箱与运行清单隔离存储，不污染原收件箱计数与分组。
 */
public final class ExternalQueueModels {

  private ExternalQueueModels() {}

  public static final int SCHEMA_VERSION = 1;

  public static final String STATUS_DRAFT = "DRAFT";
  public static final String STATUS_QUEUED = "QUEUED";
  public static final String STATUS_BLOCKED = "BLOCKED";
  public static final String STATUS_CLAIMING = "CLAIMING";
  public static final String STATUS_RUNNING = "RUNNING";
  public static final String STATUS_AWAITING_APPROVAL = "AWAITING_APPROVAL";
  public static final String STATUS_APPROVED = "APPROVED";
  public static final String STATUS_COMPLETED = "COMPLETED";
  public static final String STATUS_FAILED = "FAILED";
  public static final String STATUS_BUDGET_PAUSED = "BUDGET_PAUSED";
  public static final String STATUS_ABORTED = "ABORTED";
  public static final String STATUS_REJECTED = "REJECTED";
  public static final String STATUS_NEEDS_RECONCILE = "NEEDS_RECONCILE";
  public static final String STATUS_WITHDRAWN = "WITHDRAWN";

  public static final String DEP_MERGED = "MERGED";
  public static final String DEP_COMPLETED = "COMPLETED";

  public static final String PRIORITY_HIGH = "high";
  public static final String PRIORITY_NORMAL = "normal";
  public static final String PRIORITY_LOW = "low";

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record DependencySpec(String taskId, String require) {
    public String normalizedRequire() {
      if (DEP_COMPLETED.equalsIgnoreCase(require == null ? "" : require.trim())) {
        return DEP_COMPLETED;
      }
      return DEP_MERGED;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record BudgetSpec(
      Long maxTokens,
      Integer maxRuns,
      String costLimit,
      String note,
      Long softLimitTokens,
      Long reviewReserveTokens,
      Boolean includeScheduling) {
    public BudgetSpec(Long maxTokens, Integer maxRuns, String costLimit, String note) {
      this(maxTokens, maxRuns, costLimit, note, null, null, null);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record BaseVersionSpec(String branch, String commit) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record MergeEvidence(
      String commitSha, String branch, String verifiedAt, String note) {}

  /** 项目级队列控制状态（queue/state/<projectId>.json），默认关闭。 */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record QueueControlState(
      int version,
      String projectId,
      boolean enabled,
      boolean paused,
      String pausedAt,
      String pausedReason,
      boolean claimOncePending,
      String claimOnceRequestedAt,
      long revision,
      String updatedAt) {
    public static QueueControlState defaultOff(String projectId) {
      return new QueueControlState(
          SCHEMA_VERSION, projectId, false, false, "", "", false, "", 0L, "");
    }
  }

  /** 单个队列任务的持久化记录（queue/items/<projectId>/<taskId>.json）。 */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record QueueTaskRecord(
      int version,
      String taskId,
      String submitKey,
      String projectId,
      String repoKey,
      String title,
      String goal,
      String scope,
      List<DependencySpec> dependsOn,
      String priority,
      String deliverables,
      BudgetSpec budget,
      BaseVersionSpec baseVersion,
      String specHash,
      String status,
      String blockCode,
      String blockReason,
      boolean needsUserAction,
      String userActionHint,
      String enqueuedAt,
      String claimToken,
      String requestId,
      String runId,
      String claimedAt,
      String dispatchedAt,
      boolean dispatchConfirmed,
      String baseCommitAtClaim,
      MergeEvidence mergeEvidence,
      int attemptSeq,
      String createdAt,
      String updatedAt,
      String withdrawnAt,
      String withdrawReason,
      long revision) {}

  // ---------- 工作台只读视图 DTO ----------

  public record QueueProjectStateView(
      String projectId,
      String projectName,
      boolean primary,
      boolean historical,
      boolean executable,
      boolean enabled,
      boolean paused,
      String pausedReason,
      boolean claimOncePending,
      String statusLabel,
      String updatedAt) {}

  public record QueueCounts(
      int draft,
      int queued,
      int running,
      int blocked,
      int needsUser,
      int completed,
      int withdrawn,
      int total) {}

  public record QueueDependencyView(
      String taskId, String require, boolean satisfied, String summary) {}

  /** 面向工作台用户的简洁只读任务项，不堆砌内部技术字段。 */
  public record QueueItemView(
      String projectId,
      String projectName,
      boolean historicalProject,
      String taskId,
      String title,
      String goal,
      String scope,
      String deliverables,
      String priority,
      String priorityLabel,
      String status,
      String statusLabel,
      String statusTone,
      String blockCode,
      String blockReason,
      boolean needsUserAction,
      String userActionHint,
      List<QueueDependencyView> dependencies,
      String baseVersionLabel,
      String budgetSummary,
      boolean mergeVerified,
      String runId,
      String shortRunId,
      String runUrl,
      String usageUrl,
      String approvalUrl,
      boolean canOpenApproval,
      String enqueuedAt,
      String updatedAt) {}

  public record QueueView(
      String generatedAt,
      String primaryProjectId,
      boolean hubAutonomyEnabled,
      List<QueueProjectStateView> projects,
      QueueCounts counts,
      List<QueueItemView> items) {}
}
