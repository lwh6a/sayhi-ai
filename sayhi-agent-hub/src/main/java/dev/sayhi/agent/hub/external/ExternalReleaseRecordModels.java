package dev.sayhi.agent.hub.external;

import java.util.List;

/**
 * SH-09 本机 Hub 与工作台共用的只读发布记录数据模型（单一事实源）。
 *
 * <p>严格只读：仅用于查询、关联核验、远端只读核查与展示，不触发创建分支、建 PR、推送、合并、部署或修改原记录。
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

  // 本地合入状态
  public static final String LOCAL_MERGED = "MERGED_LOCALLY";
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

  /** 本地合入状态与本地提交明细。 */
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

  /** 单笔本地合入提交（如历史提交）的远端只读核实明细。 */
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

  /** 本地证据轨（不代表远端已收到）。 */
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
      String reportText) {}
}
