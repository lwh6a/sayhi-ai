package dev.sayhi.agent.hub.external;

import java.util.List;

/**
 * SH-09 本机 Hub 与工作台共用的只读发布记录数据模型（单一事实源）。
 *
 * <p>严格只读：仅用于查询、关联核验、权威主线历史内容证据核验、远端只读核查与展示，
 * 不触发创建分支、建 PR、推送、合并、部署或修改原记录。
 */
public final class ExternalReleaseRecordModels {

  private ExternalReleaseRecordModels() {}

  // 发布路线
  public static final String ROUTE_DIRECT_PUSH = "DIRECT_PUSH";
  public static final String ROUTE_PULL_REQUEST = "PULL_REQUEST";
  public static final String ROUTE_UNKNOWN = "UNKNOWN";

  // 显式关联结论
  public static final String ASSOC_LINKED = "LINKED";
  public static final String ASSOC_UNLINKED = "UNLINKED";
  public static final String ASSOC_REJECTED = "REJECTED";
  public static final String ASSOC_STALE = "STALE";

  // 审批状态（与发布状态严格解耦，审批通过不代表发布完成）
  public static final String APPROVAL_APPROVED = "APPROVED";
  public static final String APPROVAL_PENDING = "PENDING";
  public static final String APPROVAL_REJECTED = "REJECTED";
  public static final String APPROVAL_STALE = "STALE";
  public static final String APPROVAL_INVALID = "INVALID";
  public static final String APPROVAL_NONE = "NONE";

  // 主线/本地合入汇总状态（向后兼容旧字段，不再因后续改写误报未合入）
  public static final String LOCAL_MERGED = "MERGED_LOCALLY";
  public static final String LOCAL_REVERTED = "REVERTED";
  public static final String LOCAL_NOT_MERGED = "NOT_MERGED";
  public static final String LOCAL_UNKNOWN = "UNKNOWN";

  // 远端发布进度（互斥语义）
  public static final String REMOTE_UNRELEASED = "UNRELEASED";
  public static final String REMOTE_UNVERIFIED = "UNVERIFIED";
  public static final String REMOTE_UNAUTHORIZED = "UNAUTHORIZED";
  public static final String REMOTE_STALE = "STALE";
  public static final String REMOTE_PUSHED = "PUSHED";
  public static final String REMOTE_PR_OPEN = "PR_OPEN";
  public static final String REMOTE_MERGED = "MERGED";
  public static final String REMOTE_CLOSED_UNMERGED = "CLOSED_UNMERGED";
  public static final String REMOTE_MISMATCH = "MISMATCH";

  // 远端只读核查执行状态
  public static final String CHECK_VERIFIED = "VERIFIED";
  public static final String CHECK_UNVERIFIED = "UNVERIFIED";
  public static final String CHECK_UNAUTHORIZED = "UNAUTHORIZED";
  public static final String CHECK_UNAVAILABLE = "UNAVAILABLE";

  // PR 状态
  public static final String PR_DRAFT = "DRAFT";
  public static final String PR_OPEN = "OPEN";
  public static final String PR_MERGED = "MERGED";
  public static final String PR_CLOSED_UNMERGED = "CLOSED_UNMERGED";
  public static final String PR_UNKNOWN = "UNKNOWN";

  // 维度 1：历史合入事实（权威主线祖先链内容级证据）
  public static final String HISTORICAL_VERIFIED_EXACT = "VERIFIED_EXACT";
  public static final String HISTORICAL_VERIFIED_COMBINED = "VERIFIED_COMBINED";
  public static final String HISTORICAL_NOT_FOUND = "NOT_FOUND";
  public static final String HISTORICAL_UNVERIFIED = "UNVERIFIED";

  // 维度 2：合入后的后续演化与回退
  public static final String SUBSEQUENT_UNCHANGED = "UNCHANGED";
  public static final String SUBSEQUENT_MODIFIED = "MODIFIED_BY_LATER_COMMITS";
  public static final String SUBSEQUENT_REVERTED = "REVERTED";
  public static final String SUBSEQUENT_NOT_APPLICABLE = "NOT_APPLICABLE";
  public static final String SUBSEQUENT_UNVERIFIED = "UNVERIFIED";

  // 维度 3：当前包含状态（分别对权威主线 HEAD 与隔离工作副本 HEAD 独立判定）
  public static final String CONTAINMENT_FULL = "FULLY_CONTAINED";
  public static final String CONTAINMENT_PARTIAL = "PARTIALLY_DIVERGED";
  public static final String CONTAINMENT_OLDER_SNAPSHOT = "ABSENT_IN_OLDER_SNAPSHOT";
  public static final String CONTAINMENT_NOT_CONTAINED = "NOT_CONTAINED";
  public static final String CONTAINMENT_UNVERIFIED = "UNVERIFIED";

  // 维度 5：交付预检许可（严格独立于历史合入展示，绝不以历史结果解锁旧补丁或降低交付门槛）
  public static final String DELIVERY_ALLOWED = "ALLOWED";
  public static final String DELIVERY_BLOCKED_INTEGRATED = "BLOCKED_ALREADY_INTEGRATED";
  public static final String DELIVERY_BLOCKED_CONFLICT = "BLOCKED_CONFLICT";
  public static final String DELIVERY_BLOCKED_REAPPROVAL = "BLOCKED_REAPPROVAL_REQUIRED";
  public static final String DELIVERY_UNVERIFIED = "UNVERIFIED";

  // 标准化只读原因码（未配置 / 来源冲突 / 权限不足 / 离线 / 过期 / 历史不完整等）
  public static final String REASON_OK = "OK";
  public static final String REASON_NOT_CONFIGURED = "NOT_CONFIGURED";
  public static final String REASON_SOURCE_CONFLICT = "SOURCE_CONFLICT";
  public static final String REASON_PERMISSION_DENIED = "PERMISSION_DENIED";
  public static final String REASON_OFFLINE_OR_UNREACHABLE = "OFFLINE_OR_UNREACHABLE";
  public static final String REASON_EVIDENCE_STALE = "EVIDENCE_STALE";
  public static final String REASON_EVIDENCE_OBSERVED_AT_UNKNOWN = "EVIDENCE_OBSERVED_AT_UNKNOWN";
  public static final String REASON_INCOMPLETE_HISTORY = "INCOMPLETE_HISTORY";
  public static final String REASON_MISSING_OR_INVALID_PATCH = "MISSING_OR_INVALID_APPROVED_PATCH";
  public static final String REASON_INSUFFICIENT_CONTENT_EVIDENCE = "INSUFFICIENT_CONTENT_EVIDENCE";
  public static final String REASON_BASELINE_NOT_IN_HISTORY = "BASELINE_NOT_IN_HISTORY";
  public static final String REASON_REMOTE_HEAD_NOT_IN_AUTHORITATIVE = "REMOTE_HEAD_NOT_IN_AUTHORITATIVE_HISTORY";
  public static final String REASON_INVALID_CONFIG = "INVALID_CONFIG";

  /** 四元组显式关联核验信息（项目、工单、精确版本、目标校验来源）。 */
  public record AssociationInfo(
      String status,
      String statusLabel,
      String projectId,
      String runId,
      String exactVersion,
      String targetSource,
      String internalRequestId,
      String internalRunId,
      String receiptRef,
      boolean projectMatched,
      boolean ticketMatched,
      boolean versionMatched,
      boolean targetSourceMatched,
      String reason) {}

  /** 独立审批状态视图（严格区分审批与发布）。 */
  public record ApprovalInfo(
      String status,
      String statusLabel,
      String decisionId,
      String decidedAt,
      String boundPatchSha256,
      String boundReviewSha256,
      String detail,
      String independenceNotice) {}

  /** 本地/权威主线合入状态与提交明细（兼容旧字段，结合历史内容证据避免后续改写误报）。 */
  public record LocalMergeInfo(
      String status,
      String statusLabel,
      String targetBranch,
      String currentMainSha,
      String baselineSha,
      String localCommit,
      String localCommitShort,
      String localCommitSubject,
      String localCommitAt,
      List<ExternalDeliveryPreflightModels.RelatedCommit> relatedCommits,
      String preflightVerdict,
      String preflightVerdictLabel,
      String detail) {}

  /** 单笔已核实合入提交的远端只读核实明细。 */
  public record CommitRemoteCheck(
      String sha,
      String shortSha,
      String subject,
      String committedAt,
      boolean verifiedOnRemoteTarget,
      String status,
      String statusLabel,
      String commitUrl,
      String detail) {}

  /** PR 只读明细（仅在 PR 路线且有有效依据时填充；url 为白名单规范链接）。 */
  public record PullRequestInfo(
      boolean present,
      Integer number,
      String state,
      String stateLabel,
      boolean draft,
      String url,
      String targetRepo,
      String baseBranch,
      String headBranch,
      String headCommit,
      String mergeCommit,
      String mergedAt,
      String source,
      String detail) {}

  /** 本地/权威主线证据轨（不代表远端已收到）。 */
  public record LocalEvidence(
      String source,
      String summary,
      String observedAt,
      String receiptRef,
      String localTrackingRefSha,
      String localTrackingRefNote,
      List<String> facts) {}

  /** 远端只读核查证据轨（仅在授权与登记目标范围内执行）。 */
  public record RemoteEvidence(
      String status,
      String statusLabel,
      String source,
      String targetRepo,
      String targetBranch,
      String remoteTargetHeadSha,
      String summary,
      String lastVerifiedAt,
      String failureReason,
      List<CommitRemoteCheck> commitChecks,
      List<String> facts) {}

  /** 双轨证据与显式差异清单。 */
  public record EvidenceBundle(
      LocalEvidence local,
      RemoteEvidence remote,
      List<String> differences) {}

  /** 单个只读核验来源的脱敏元数据（绝不含本机路径或凭据）。 */
  public record SourceMetadata(
      String role,
      String displayName,
      String sourceType,
      String repository,
      String branch,
      String headSha,
      String headShortSha,
      String observedAt,
      boolean configured,
      boolean reachable,
      boolean stale,
      String status,
      String statusLabel,
      String reasonCode,
      String detail) {}

  /** 维度 1：权威主线祖先链上的内容级历史合入证据。 */
  public record HistoricalIntegrationInfo(
      String status,
      String statusLabel,
      String reasonCode,
      String commitSha,
      String commitShortSha,
      String parentSha,
      String parentShortSha,
      String commitSubject,
      String committedAt,
      String matchLevel,
      int matchedFilesCount,
      int totalFilesCount,
      int hunksMatched,
      int hunksTotal,
      List<String> sharedFilesInCommit,
      boolean jointReconstructionVerified,
      String verifiedAgainst,
      String detail) {}

  /** 维度 2：历史合入后的后续演进与回退关系（C -> A_HEAD）。 */
  public record SubsequentChangeInfo(
      String status,
      String statusLabel,
      List<ExternalDeliveryPreflightModels.RelatedCommit> laterCommits,
      String detail) {}

  /** 维度 3：当前包含状态（权威主线 HEAD 与当前隔离副本 HEAD 分别判定）。 */
  public record CurrentContainmentInfo(
      String authoritativeStatus,
      String authoritativeStatusLabel,
      String authoritativeDetail,
      String workbenchStatus,
      String workbenchStatusLabel,
      int workbenchCommitsBehind,
      String workbenchDetail) {}

  /** 维度 5：交付预检许可（严格独立于历史合入，绝不放宽门槛或解锁旧补丁）。 */
  public record DeliveryEligibilityInfo(
      String status,
      String statusLabel,
      boolean allowRedelivery,
      String preflightVerdict,
      String preflightVerdictLabel,
      String detail) {}

  /** 三源只读证据元数据集合（隔离工作副本 / 权威只读主线 / 远端发布目标）。 */
  public record VerificationSources(
      SourceMetadata isolatedWorkbench,
      SourceMetadata authoritativeMainline,
      SourceMetadata remoteReleaseTarget) {}

  /** 多维解耦核验总览（工作台与同源报告共用同一结构化真相）。 */
  public record VerificationSummary(
      HistoricalIntegrationInfo historicalIntegration,
      SubsequentChangeInfo subsequentChange,
      CurrentContainmentInfo currentContainment,
      DeliveryEligibilityInfo deliveryEligibility,
      VerificationSources sources) {}

  /** 本机 Hub 与工作台同源的只读发布记录。 */
  public record ReleaseRecord(
      String checkedAt,
      String lastVerifiedAt,
      String projectId,
      String projectName,
      String runId,
      String shortRunId,
      String runTitle,
      String route,
      String routeLabel,
      String targetRepo,
      String targetBranch,
      String localCommit,
      String localCommitShort,
      ApprovalInfo approval,
      LocalMergeInfo localMerge,
      String remoteProgress,
      String remoteProgressLabel,
      boolean remoteSuccess,
      PullRequestInfo pullRequest,
      AssociationInfo association,
      EvidenceBundle evidence,
      List<String> warnings,
      boolean readOnlyGuaranteed,
      String readOnlyStatement,
      String reportText,
      VerificationSummary verification) {

    /** 兼容旧 25 参构造调用。 */
    public ReleaseRecord(
        String checkedAt,
        String lastVerifiedAt,
        String projectId,
        String projectName,
        String runId,
        String shortRunId,
        String runTitle,
        String route,
        String routeLabel,
        String targetRepo,
        String targetBranch,
        String localCommit,
        String localCommitShort,
        ApprovalInfo approval,
        LocalMergeInfo localMerge,
        String remoteProgress,
        String remoteProgressLabel,
        boolean remoteSuccess,
        PullRequestInfo pullRequest,
        AssociationInfo association,
        EvidenceBundle evidence,
        List<String> warnings,
        boolean readOnlyGuaranteed,
        String readOnlyStatement,
        String reportText) {
      this(
          checkedAt,
          lastVerifiedAt,
          projectId,
          projectName,
          runId,
          shortRunId,
          runTitle,
          route,
          routeLabel,
          targetRepo,
          targetBranch,
          localCommit,
          localCommitShort,
          approval,
          localMerge,
          remoteProgress,
          remoteProgressLabel,
          remoteSuccess,
          pullRequest,
          association,
          evidence,
          warnings,
          readOnlyGuaranteed,
          readOnlyStatement,
          reportText,
          null);
    }
  }
}
