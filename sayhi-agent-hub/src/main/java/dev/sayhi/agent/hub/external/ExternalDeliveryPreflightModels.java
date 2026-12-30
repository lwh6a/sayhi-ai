package dev.sayhi.agent.hub.external;

import java.util.List;

/**
 * SH-08 本地 Hub 只读交付预检与同源中文报告数据模型。
 *
 * <p>仅用于只读预检展示与报告导出，不承载任何合并、提交、推送、建 PR、部署或审批写操作。
 */
public final class ExternalDeliveryPreflightModels {

  private ExternalDeliveryPreflightModels() {}

  public static final String VERDICT_INCLUDED = "INCLUDED";
  public static final String VERDICT_APPLICABLE = "APPLICABLE";
  public static final String VERDICT_CONFLICT = "CONFLICT";
  public static final String VERDICT_REAPPROVAL_REQUIRED = "REAPPROVAL_REQUIRED";

  public static final String CONTENT_INCLUDED = "INCLUDED";
  public static final String CONTENT_APPLICABLE = "APPLICABLE";
  public static final String CONTENT_CONFLICT = "CONFLICT";
  public static final String CONTENT_UNCHECKED = "UNCHECKED";

  public static final String FILE_INCLUDED = "INCLUDED";
  public static final String FILE_INCLUDED_INTEGRATED = "INCLUDED_INTEGRATED";
  public static final String FILE_APPLICABLE = "APPLICABLE";
  public static final String FILE_CONFLICT = "CONFLICT";
  public static final String FILE_UNCHECKED = "UNCHECKED";

  public static final String EVIDENCE_PASS = "PASS";
  public static final String EVIDENCE_MISSING = "MISSING";
  public static final String EVIDENCE_MISMATCH = "MISMATCH";
  public static final String EVIDENCE_INVALID = "INVALID";
  public static final String EVIDENCE_FAILED = "FAILED";

  /** 八项证据链单项核对结果。 */
  public record EvidenceItem(
      String key,
      String label,
      String status,
      String statusLabel,
      String value,
      String boundPatchSha256,
      String detail) {}

  /** 经实际内容或路径触及核实的关联主线提交。 */
  public record RelatedCommit(
      String sha,
      String shortSha,
      String subject,
      String committedAt,
      int touchedPatchFiles,
      List<String> files) {}

  /** 单文件（含共享文件）在隔离环境中的逐项内容比对结果。 */
  public record FileImpact(
      String path,
      String changeType,
      String changeTypeLabel,
      boolean sharedFile,
      String status,
      String statusLabel,
      int hunksTotal,
      int hunksMatched,
      List<String> relatedCommits,
      String basis,
      String conflictDetail) {}

  /** 目标仓库本地工作区保护提醒（仅只读发现，绝不修改或删除）。 */
  public record WorkspaceOverlap(
      String path, String kind, String kindLabel, String note) {}

  /** 只读交付预检完整结果；reportText 由服务端单一事实源渲染，工作台原样展示。 */
  public record PreflightReport(
      String checkedAt,
      String projectId,
      String projectName,
      String runId,
      String shortRunId,
      String runTitle,
      String verdict,
      String verdictLabel,
      String contentVerdict,
      String contentVerdictLabel,
      boolean allowDelivery,
      String releaseActionLabel,
      String targetBranch,
      String baselineSha,
      String currentMainSha,
      int commitsAhead,
      String patchSha256,
      String reviewSha256,
      String decisionId,
      boolean readOnlyGuaranteed,
      String readOnlyStatement,
      List<EvidenceItem> evidences,
      List<RelatedCommit> relatedCommits,
      List<FileImpact> fileImpacts,
      List<FileImpact> sharedFiles,
      List<WorkspaceOverlap> workspaceOverlaps,
      List<String> blockingReasons,
      List<String> warnings,
      List<String> nextSteps,
      String reportText) {}
}
