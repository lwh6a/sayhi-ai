package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.annotation.JsonInclude;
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
      Long input,
      Long output,
      Long cacheRead,
      Long cacheCreation,
      boolean cacheIncluded,
      String note,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) String breakdownStatus) {

    public TokenView(
        boolean known, long total, long input, long output, long cacheRead, long cacheCreation,
        boolean cacheIncluded, String note) {
      this(known, total, input, output, cacheRead, cacheCreation, cacheIncluded, note, "");
    }
  }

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

  /** 单维度三态用量指标：NONE（无调用）/ REPORTED_ZERO（真实已报零）/ KNOWN（有真实用量）/ UNKNOWN（仅未上报）。 */
  public record UsageMetric(
      String status,
      long totalTokens,
      int knownCount,
      int reportedZeroCount,
      int unknownCount) {}

  /** 按缓存计入口径拆分的只读汇总；仅当全部条目细分字段可信时提供分项与占比。 */
  public record UsageCacheBucket(
      String accountingMode,
      boolean cacheIncluded,
      boolean hasRecords,
      int rows,
      int trustedRows,
      boolean breakdownTrusted,
      long totalTokens,
      Long nonCachedInputTokens,
      Long cacheReadTokens,
      Long cacheWriteTokens,
      Long outputTokens,
      Double cacheReadRatio,
      String formulaNote) {}

  /** 未知/未确认项按原因汇总。 */
  public record UsageUnknownReason(String code, String label, int count) {}

  /** 权威汇总与可追溯明细的对账边界；保留既有正确总量，不伪造明细。 */
  public record UsageReconciliation(
      long reportedExecutionTokens,
      long reportedSchedulingTokens,
      long reportedTotalTokens,
      long traceableExecutionTokens,
      long traceableSchedulingTokens,
      long traceableTotalTokens,
      long unexplainedDelta,
      boolean incompleteRecords,
      String note) {}

  /** 客户端统计口径与预算说明；缺失预算不造数，不估算供应商费用。 */
  public record UsageBudget(
      boolean configured, Long limitTokens, String statusText, String billingNotice) {}

  /** 单条可追溯用量或未确认回执记录（按工单+尝试+事件唯一身份去重后输出）。 */
  public record UsageTraceEntry(
      String entryId,
      String projectId,
      String runId,
      String shortRunId,
      String runTitle,
      boolean isChildRun,
      boolean archived,
      String category,
      String actor,
      String role,
      String stage,
      String attemptId,
      String recordKind,
      String model,
      String sessionId,
      String eventId,
      String occurredAt,
      boolean imported,
      String source,
      String status,
      String cacheAccountingMode,
      boolean cacheIncluded,
      boolean breakdownTrusted,
      Long totalTokens,
      Long nonCachedInputTokens,
      Long cacheReadTokens,
      Long cacheWriteTokens,
      Long outputTokens,
      Double cacheReadRatio,
      int dedupedCount,
      String unknownCode,
      String note) {}

  /** 单单与整组共用的只读用量账本（唯一事实来源）。 */
  public record UsageLedger(
      String scope,
      int runCount,
      String measuredAt,
      String latestReceiptAt,
      UsageMetric execution,
      UsageMetric scheduling,
      UsageMetric total,
      UsageCacheBucket inputInclusiveCache,
      UsageCacheBucket cacheAdditiveCache,
      int unknownCount,
      int dedupedCount,
      List<UsageUnknownReason> unknownReasons,
      UsageReconciliation reconciliation,
      UsageBudget budget,
      List<UsageTraceEntry> entries,
      List<String> warnings) {}

  public record UsageView(
      TokenView total,
      List<UsageRow> rows,
      int terminals,
      List<AgentUsage> agents,
      boolean codexCaptured,
      UsageLedger ledger) {
    public UsageView(
        TokenView total,
        List<UsageRow> rows,
        int terminals,
        List<AgentUsage> agents,
        boolean codexCaptured) {
      this(total, rows, terminals, agents, codexCaptured, null);
    }
  }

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
      String reasonCode,
      long seq) {
    EventView withTokens(TokenView usage) {
      return new EventView(
          eventId, time, agent, stage, attemptId, type, title, body, model, usage, sessionId,
          nativeSession, provenance, source, nativeId, reasonCode, seq);
    }

    public EventView(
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
        String reasonCode) {
      this(
          eventId,
          time,
          agent,
          stage,
          attemptId,
          type,
          title,
          body,
          model,
          tokens,
          sessionId,
          nativeSession,
          provenance,
          source,
          nativeId,
          reasonCode,
          0L);
    }
  }

  /** SH-06 事件截断覆盖范围与计量缺口说明。 */
  public record MeteringGap(
      boolean hasGap,
      String usageSource,
      String reason,
      int uncoveredCount,
      String uncoveredRange) {}

  /** SH-06 增量游标、分页历史与截断覆盖元信息（无参调用原详情接口时同样返回摘要）。 */
  public record EventWindow(
      String mode,
      boolean incremental,
      boolean cursorReset,
      String nextCursor,
      String beforeCursor,
      boolean hasOlder,
      int totalScanned,
      int totalAvailable,
      int returnedCount,
      int omittedBeforeCount,
      boolean truncated,
      boolean scanCapped,
      int truncatedOmittedCount,
      String coveredFromTime,
      String coveredToTime,
      long coveredFromSeq,
      long coveredToSeq,
      String fullFromTime,
      String fullToTime,
      long fullFromSeq,
      long fullToSeq,
      MeteringGap meteringGap) {}

  /** SH-06 按版本组织的独立复核记录（支持同单多轮复核逐版查看）。 */
  public record ReviewVersionView(
      int version,
      String versionLabel,
      String time,
      String verdict,
      int blocking,
      String client,
      String model,
      String sessionId,
      String attemptId,
      String patchSha256,
      String reviewSha256,
      String source,
      String eventId,
      String summary,
      String body,
      TokenView tokens,
      boolean current,
      int previousVersion) {}

  /** 单条复核阻断项（稳定指纹 + 新增/遗留归类）。 */
  public record BlockerItem(String blockerKey, String origin, String filePath, String text) {}

  /** 原根单内只增不改的补丁修订、独立复核覆盖、阻断与决定绑定记录。 */
  public record RevisionRecord(
      int round,
      String revisionId,
      String baseline,
      String patchSha256,
      String patchLabel,
      String patchSummary,
      int diffFileCount,
      List<String> diffFiles,
      String reviewSha256,
      String reviewVerdict,
      String reviewCoverage,
      boolean reviewMatchesPatch,
      List<BlockerItem> blockers,
      int newBlockerCount,
      int legacyBlockerCount,
      int resolvedBlockerCount,
      String decision,
      boolean decisionValid,
      String createdAt,
      boolean current) {}

  /** SH-06 首屏一屏看懂摘要：需求关系、当前阶段、客户端与模型、最后有效进展、当前用量与下一步。 */
  public record RunOverview(
      String requirementTitle,
      String requirementGoal,
      String parentRunId,
      String supersededByRunId,
      String currentStage,
      String currentStatus,
      String statusKind,
      String blockedReason,
      String activeClient,
      String activeModel,
      String previousStage,
      String previousHandoffTarget,
      String lastProgressTitle,
      String lastProgressSummary,
      String lastProgressTime,
      String lastProgressEventId,
      int totalInvocations,
      String latestInvocationTime,
      String usageSummary,
      String usageSource,
      boolean hasMeteringGap,
      String meteringGapSummary,
      String nextStep,
      String nextAnchor) {}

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

  /** 脱敏恢复证据摘要：不暴露密钥、原始请求、本机绝对路径或未脱敏日志。 */
  public record RecoveryEvidence(
      String evidenceType,
      String safeLocation,
      String nativeSessionRef,
      String attemptIdRef,
      boolean nativeChecked,
      String checkedAt) {}

  /** 统一中断恢复诊断视图（只读派生，不改写原始记录）。 */
  public record RecoveryView(
      boolean visible,
      boolean interrupted,
      boolean completed,
      boolean readOnlyProject,
      boolean neonOnlyRoute,
      boolean processAlive,
      String stage,
      int attemptNo,
      String attemptId,
      String recoveryCategory,
      String categoryLabel,
      String hasNativeResult,
      String shortReason,
      RecoveryEvidence evidence,
      String recommendedAction,
      String recommendedActionLabel,
      String billingRisk,
      String billingRiskLabel,
      String billingNotice,
      String recoveryHint,
      String quotaResetAt,
      boolean probeRequiredBeforeRetry,
      boolean probeCompletedForAttempt,
      String pauseId,
      List<String> allowedActions) {}

  /** 统一恢复操作请求：回查原会话 / 补读收口 / 单阶段风险重试。 */
  public record RecoveryActionRequest(
      String action,
      String stage,
      Integer expectedAttemptNo,
      String expectedAttemptId,
      String expectedCategory,
      String expectedPauseId,
      Boolean billingRiskConfirmed) {}

  /** 统一恢复操作回执。 */
  public record RecoveryActionResult(
      boolean ok,
      String action,
      String message,
      boolean triggeredModelCall,
      RecoveryView recovery) {}

  /** SH-05 预算快照统计口径说明（沿用 SH-01 账本同一口径）。 */
  public record BudgetAccountingBasis(
      String ledgerSource,
      String unit,
      boolean includesExecution,
      boolean includesScheduling,
      boolean includesCache,
      boolean includesRetries,
      boolean includesShardedReviews,
      boolean includesSameRunRevisions,
      boolean includesLinkedRevisions,
      String dedupRule,
      String summaryText) {}

  /** SH-05 单工单预算调整留痕条目。 */
  public record BudgetHistoryEntry(
      int version,
      String updatedAt,
      String operator,
      String source,
      String scope,
      Long prevSoftLimitTokens,
      Long newSoftLimitTokens,
      Long prevReviewReserveTokens,
      Long newReviewReserveTokens,
      boolean includeScheduling,
      boolean includeLinkedRevisions,
      String reason) {}

  /** SH-05 预算暂停结构化信息（仅暂停下一次调用，保留原任务与待完成步骤）。 */
  public record BudgetPauseInfo(
      boolean paused,
      String pausedAt,
      String pauseId,
      String blockedStage,
      String blockedAction,
      String reasonCode,
      long deficitTokens,
      long overrunTokens,
      List<String> pendingSteps,
      String summaryMessage,
      String nextStep,
      int budgetVersionAtPause) {}

  /** 供应商五小时限额独立展示区（绝不混入单单软预算运算）。 */
  public record ProviderQuota5hInfo(
      boolean observed, String status, String resetAt, String summaryText) {}

  /** SH-05 单工单可追溯软预算快照。 */
  public record BudgetSnapshot(
      boolean configured,
      boolean writable,
      String writeBlockedReason,
      String scope,
      String scopeRunId,
      boolean inheritedFromParent,
      int version,
      String measuredAt,
      String latestReceiptAt,
      Long softLimitTokens,
      Long reviewReserveTokens,
      long knownExecutionTokens,
      long knownSchedulingTokens,
      long countedUsageTokens,
      int knownReceiptCount,
      int unconfirmedCount,
      List<String> unconfirmedRefs,
      boolean incompleteRecords,
      String completeness,
      Long remainingTotalTokens,
      Long remainingAfterReserveTokens,
      long overrunTokens,
      long reserveShortfallTokens,
      boolean nonReviewDispatchAllowed,
      boolean reviewDispatchAllowed,
      String status,
      String statusLabel,
      BudgetAccountingBasis accountingBasis,
      BudgetPauseInfo pauseInfo,
      ProviderQuota5hInfo providerQuota5h,
      List<BudgetHistoryEntry> history,
      String notice) {}

  /** SH-05 单工单预算显式调整请求（绝对值 + 乐观锁版本 + 必填变更依据）。 */
  public record BudgetUpdateRequest(
      Long softLimitTokens,
      Long reviewReserveTokens,
      Boolean includeScheduling,
      Boolean includeLinkedRevisions,
      Integer expectedVersion,
      String reason) {}

  /** 预算、恢复和队列专用的原始视图，界面状态不作为调度证据。 */
  public record ControlState(String state, String stage, AutonomyView autonomy) {
    String budgetStage() {
      return autonomy != null && autonomy.present() && !autonomy.currentStage().isBlank()
          ? autonomy.currentStage() : stage;
    }
  }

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
      String waitingOn,
      RecoveryView recovery,
      BudgetSnapshot budget,
      boolean readOnlyProject,
      RunOverview overview,
      List<ReviewVersionView> reviewVersions,
      EventWindow eventWindow,
      List<RevisionRecord> revisions,
      @com.fasterxml.jackson.annotation.JsonIgnore ControlState control) {
    public RunDetail {
      if (control == null) control = new ControlState(run == null ? "" : run.state(),
          run == null ? "" : run.currentStage(), autonomy);
    }

    public RunDetail(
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
        String waitingOn,
        RecoveryView recovery,
        BudgetSnapshot budget,
        boolean readOnlyProject,
        RunOverview overview,
        List<ReviewVersionView> reviewVersions,
        EventWindow eventWindow) {
      this(
          project,
          run,
          brief,
          stages,
          events,
          artifacts,
          diff,
          review,
          gate,
          decisions,
          cursor,
          url,
          eventsTotal,
          usage,
          autonomy,
          waitingOn,
          recovery,
          budget,
          readOnlyProject,
          overview,
          reviewVersions,
          eventWindow,
          List.of(),
          null);
    }

    public RunDetail(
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
        String waitingOn,
        RecoveryView recovery,
        BudgetSnapshot budget,
        boolean readOnlyProject) {
      this(
          project,
          run,
          brief,
          stages,
          events,
          artifacts,
          diff,
          review,
          gate,
          decisions,
          cursor,
          url,
          eventsTotal,
          usage,
          autonomy,
          waitingOn,
          recovery,
          budget,
          readOnlyProject,
          null,
          List.of(),
          null,
          List.of(),
          null);
    }

    public RunDetail(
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
        String waitingOn,
        RecoveryView recovery) {
      this(
          project,
          run,
          brief,
          stages,
          events,
          artifacts,
          diff,
          review,
          gate,
          decisions,
          cursor,
          url,
          eventsTotal,
          usage,
          autonomy,
          waitingOn,
          recovery,
          null,
          false,
          null,
          List.of(),
          null,
          List.of(),
          null);
    }

    public RunDetail(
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
        String waitingOn) {
      this(
          project,
          run,
          brief,
          stages,
          events,
          artifacts,
          diff,
          review,
          gate,
          decisions,
          cursor,
          url,
          eventsTotal,
          usage,
          autonomy,
          waitingOn,
          null,
          null,
          false,
          null,
          List.of(),
          null,
          List.of(),
          null);
    }
  }

  /** 汇总中的每个原工单仍保留自己的审批闸门与详情入口。 */
  public record AggregateRun(RunSummary run, Gate gate, String url, int eventsTotal) {}

  public record AggregateEvent(String runId, EventView event) {}

  /** 按 cacheIncluded 分桶，避免把两种输入口径混加。 */
  public record AggregateTokenBucket(
      boolean cacheIncluded, TokenView tokens, Long inputWithoutCacheRead, int rows) {
    public AggregateTokenBucket(
        boolean cacheIncluded, TokenView tokens, long inputWithoutCacheRead, int rows) {
      this(cacheIncluded, tokens, Long.valueOf(inputWithoutCacheRead), rows);
    }
  }

  public record AggregateUsage(
      List<AggregateTokenBucket> execution,
      List<AggregateTokenBucket> scheduling,
      int executionMissing,
      int schedulingMissing,
      int dedupedCount,
      UsageLedger ledger) {
    public AggregateUsage(
        List<AggregateTokenBucket> execution,
        List<AggregateTokenBucket> scheduling,
        int executionMissing,
        int schedulingMissing,
        int dedupedCount) {
      this(execution, scheduling, executionMissing, schedulingMissing, dedupedCount, null);
    }
  }

  /** SH-06 关联汇总增量元信息（无参调用原 aggregate 接口仍返回完整事件）。 */
  public record AggregateWindow(
      String mode, boolean unchanged, boolean cursorReset, String version, String childCursor) {}

  public record RunAggregate(
      RunSummary run,
      List<AggregateRun> runs,
      List<AggregateEvent> events,
      AggregateUsage usage,
      List<String> warnings,
      AggregateWindow window) {
    public RunAggregate(
        RunSummary run,
        List<AggregateRun> runs,
        List<AggregateEvent> events,
        AggregateUsage usage,
        List<String> warnings) {
      this(run, runs, events, usage, warnings, null);
    }
  }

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
      String stateVersion,
      String goalSummary,
      String waitingOn,
      String activeClient,
      String activeModel,
      String lastCompletedStage,
      String lastCompletedClient,
      String autonomyAction,
      String autonomyDetail,
      String supersededByRunId,
      String currentStatus,
      String statusKind) {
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
        String url,
        boolean archived,
        boolean archivable,
        boolean restorable,
        String archiveReason,
        String archivedAt,
        String originalBucket,
        String stateVersion) {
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
          archived,
          archivable,
          restorable,
          archiveReason,
          archivedAt,
          originalBucket,
          stateVersion,
          "",
          "",
          "",
          "",
          "",
          "",
          "",
          "",
          "",
          "",
          "");
    }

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
          "",
          "",
          "",
          "",
          "",
          "",
          "",
          "",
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
