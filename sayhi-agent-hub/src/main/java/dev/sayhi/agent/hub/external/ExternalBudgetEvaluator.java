package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * SH-05 单单软预算可追溯快照评估器（沿用 SH-01 账本同一口径，纯函数派生）。
 *
 * <p>核心原则：
 * <ul>
 *   <li>直接复用 SH-01 {@link ExternalHubModels.UsageLedger}，绝不重复加总，绝不把缺回执/未知折算为 0；</li>
 *   <li>软上限与复核预留仅在显式配置的单个需求内生效；未配置时完全沿用原行为，不替用户做充值或切换决定；</li>
 *   <li>单次长调用可能跨过软上限（不承诺中途截断），如实展示 overrun；</li>
 *   <li>供应商 5 小时限额独立展示，绝不混入单单预算运算。</li>
 * </ul>
 */
final class ExternalBudgetEvaluator {

  static final String REASON_BUDGET_PAUSED = "BUDGET_PAUSED";
  static final String PAUSE_RESERVE_PROTECTED = "BUDGET_RESERVE_PROTECTED";
  static final String PAUSE_SOFT_LIMIT_REACHED = "BUDGET_SOFT_LIMIT_REACHED";
  static final String PAUSE_SOFT_LIMIT_EXCEEDED = "BUDGET_SOFT_LIMIT_EXCEEDED";

  static final String SOFT_LIMIT_NOTICE =
      "软上限在下一次模型调用前生效，无法中途截断已发出的单次长调用；供应商 5 小时限额独立显示，未配置时不替用户决定充值或切换。";

  private static final List<String> STAGES = List.of("design", "develop", "review");

  private ExternalBudgetEvaluator() {}

  record EvalInput(
      String projectId,
      String runId,
      ExternalBudgetStore.BudgetRecord config,
      boolean inheritedFromParent,
      boolean writable,
      String writeBlockedReason,
      ExternalHubModels.UsageLedger ledger,
      JsonNode manifest,
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> events) {}

  static ExternalHubModels.BudgetSnapshot evaluate(EvalInput in) {
    ExternalBudgetStore.BudgetRecord cfg = in.config();
    ExternalHubModels.UsageLedger ledger = in.ledger();
    boolean configured = cfg != null;
    boolean includeScheduling = configured && cfg.includeScheduling();
    boolean includeLinked = configured && cfg.includeLinkedRevisions();

    long knownExec =
        ledger != null && ledger.execution() != null
            ? Math.max(0L, ledger.execution().totalTokens())
            : 0L;
    long knownSched =
        ledger != null && ledger.scheduling() != null
            ? Math.max(0L, ledger.scheduling().totalTokens())
            : 0L;
    int knownReceipts = 0;
    if (ledger != null && ledger.execution() != null) {
      knownReceipts +=
          Math.max(0, ledger.execution().knownCount())
              + Math.max(0, ledger.execution().reportedZeroCount());
    }
    if (includeScheduling && ledger != null && ledger.scheduling() != null) {
      knownReceipts +=
          Math.max(0, ledger.scheduling().knownCount())
              + Math.max(0, ledger.scheduling().reportedZeroCount());
    }

    int unconfirmedCount = 0;
    List<String> unconfirmedRefs = new ArrayList<>();
    if (ledger != null && ledger.entries() != null) {
      for (ExternalHubModels.UsageTraceEntry entry : ledger.entries()) {
        if (entry == null || !"UNKNOWN".equals(entry.status())) {
          continue;
        }
        if ("scheduling".equals(entry.category()) && !includeScheduling) {
          continue;
        }
        unconfirmedCount += 1;
        if (unconfirmedRefs.size() < 8) {
          String ref = formatUnconfirmedRef(entry);
          if (!ref.isEmpty()) {
            unconfirmedRefs.add(ref);
          }
        }
      }
    } else if (ledger != null) {
      unconfirmedCount =
          includeScheduling
              ? Math.max(0, ledger.unknownCount())
              : (ledger.execution() != null ? Math.max(0, ledger.execution().unknownCount()) : 0);
    }

    boolean incompleteRecords =
        ledger != null
            && ledger.reconciliation() != null
            && ledger.reconciliation().incompleteRecords();
    String completeness;
    if (incompleteRecords) {
      completeness = "INCOMPLETE_EVENTS";
    } else if (unconfirmedCount > 0) {
      completeness = "PARTIAL_UNCONFIRMED";
    } else {
      completeness = "COMPLETE";
    }

    long countedUsage = includeScheduling ? (knownExec + knownSched) : knownExec;
    Long softLimit = configured ? cfg.softLimitTokens() : null;
    Long reviewReserve = configured ? cfg.reviewReserveTokens() : null;
    Long remainingTotal = null;
    Long remainingAfterReserve = null;
    long overrun = 0L;
    long reserveShortfall = 0L;
    boolean nonReviewAllowed = true;
    boolean reviewAllowed = true;

    if (configured) {
      remainingTotal = Math.max(0L, softLimit - countedUsage);
      remainingAfterReserve = Math.max(0L, softLimit - reviewReserve - countedUsage);
      overrun = Math.max(0L, countedUsage - softLimit);
      reserveShortfall = Math.max(0L, countedUsage + reviewReserve - softLimit);
      nonReviewAllowed = (softLimit - reviewReserve - countedUsage) > 0L;
      reviewAllowed = (softLimit - countedUsage) > 0L;
    }

    ExternalHubModels.BudgetAccountingBasis basis =
        buildAccountingBasis(includeScheduling, includeLinked);
    ExternalHubModels.ProviderQuota5hInfo quota5h =
        extractProviderQuota5h(in.rawAutonomyState(), in.autonomy(), in.stages(), in.events());
    ExternalHubModels.BudgetPauseInfo pauseInfo =
        extractPauseInfo(
            in.manifest(),
            in.rawAutonomyState(),
            in.autonomy(),
            configured,
            softLimit,
            reviewReserve,
            countedUsage,
            overrun,
            reserveShortfall);

    String status;
    String statusLabel;
    if (!configured) {
      status = "UNCONFIGURED";
      statusLabel = "未设置预算";
    } else if (pauseInfo.paused()) {
      status = "PAUSED";
      statusLabel = "预算暂停";
    } else if (overrun > 0L) {
      status = "EXCEEDED";
      statusLabel = "已超出软上限";
    } else if (!reviewAllowed) {
      status = "LIMIT_REACHED";
      statusLabel = "已达软上限";
    } else if (!nonReviewAllowed) {
      status = "RESERVE_ONLY";
      statusLabel = "仅余复核预留";
    } else {
      status = "OK";
      statusLabel = "额度充足";
    }

    String measuredAt =
        ledger != null && ledger.measuredAt() != null && !ledger.measuredAt().isBlank()
            ? ledger.measuredAt()
            : Instant.now().toString();
    String latestReceiptAt =
        ledger != null && ledger.latestReceiptAt() != null ? ledger.latestReceiptAt() : "";

    return new ExternalHubModels.BudgetSnapshot(
        configured,
        in.writable(),
        safe(in.writeBlockedReason()),
        configured ? cfg.scope() : ExternalBudgetStore.SCOPE_SINGLE_RUN,
        configured ? cfg.runId() : safe(in.runId()),
        in.inheritedFromParent(),
        (configured && !in.inheritedFromParent()) ? cfg.version() : 0,
        measuredAt,
        latestReceiptAt,
        softLimit,
        reviewReserve,
        knownExec,
        knownSched,
        countedUsage,
        knownReceipts,
        unconfirmedCount,
        List.copyOf(unconfirmedRefs),
        incompleteRecords,
        completeness,
        remainingTotal,
        remainingAfterReserve,
        overrun,
        reserveShortfall,
        nonReviewAllowed,
        reviewAllowed,
        status,
        statusLabel,
        basis,
        pauseInfo,
        quota5h,
        configured && cfg.history() != null ? cfg.history() : List.of(),
        SOFT_LIMIT_NOTICE);
  }

  static boolean isStageAllowed(ExternalHubModels.BudgetSnapshot snap, String stage) {
    if (snap == null || !snap.configured()) {
      return true;
    }
    return "review".equals(stage) ? snap.reviewDispatchAllowed() : snap.nonReviewDispatchAllowed();
  }

  static List<String> pendingStepsFromManifest(JsonNode manifest, String blockedStage) {
    Set<String> steps = new LinkedHashSet<>();
    boolean reached = false;
    JsonNode stagesNode = manifest == null ? null : manifest.path("stages");
    for (String s : STAGES) {
      if (s.equals(blockedStage)) {
        reached = true;
      }
      String st = stagesNode == null ? "" : stagesNode.path(s).path("status").asText("");
      if (reached || !"done".equalsIgnoreCase(st)) {
        steps.add(s);
      }
    }
    if (steps.isEmpty() && blockedStage != null && !blockedStage.isBlank()) {
      steps.add(blockedStage);
    }
    return List.copyOf(steps);
  }

  static ExternalHubModels.BudgetPauseInfo buildPauseInfoForBlockedDispatch(
      ExternalHubModels.BudgetSnapshot snap,
      String blockedStage,
      String blockedAction,
      List<String> pendingSteps,
      String pauseId,
      String pausedAt) {
    boolean isReview = "review".equals(blockedStage);
    long softLimit = snap.softLimitTokens() == null ? 0L : snap.softLimitTokens();
    long reserve = snap.reviewReserveTokens() == null ? 0L : snap.reviewReserveTokens();
    long used = snap.countedUsageTokens();
    long overrun = Math.max(0L, used - softLimit);
    long deficit = isReview ? Math.max(0L, used - softLimit) : Math.max(0L, used + reserve - softLimit);

    String reasonCode;
    if (overrun > 0L) {
      reasonCode = PAUSE_SOFT_LIMIT_EXCEEDED;
    } else if (!snap.reviewDispatchAllowed()) {
      reasonCode = PAUSE_SOFT_LIMIT_REACHED;
    } else {
      reasonCode = PAUSE_RESERVE_PROTECTED;
    }

    String stageLabel = stageLabel(blockedStage);
    StringBuilder msg = new StringBuilder();
    if (isReview) {
      if (overrun > 0L) {
        msg.append("本单已用 ")
            .append(formatNum(used))
            .append(" Token，已超出软上限 ")
            .append(formatNum(softLimit))
            .append("（超出 ")
            .append(formatNum(overrun))
            .append("），已暂停下一次")
            .append(stageLabel)
            .append("调用");
      } else {
        msg.append("本单已用 ")
            .append(formatNum(used))
            .append(" / ")
            .append(formatNum(softLimit))
            .append(" Token，已达软上限（复核可用余额为 0），已暂停下一次")
            .append(stageLabel)
            .append("调用");
      }
    } else {
      if (overrun > 0L) {
        msg.append("本单已用 ")
            .append(formatNum(used))
            .append(" Token，已超出软上限 ")
            .append(formatNum(softLimit))
            .append("（超出 ")
            .append(formatNum(overrun))
            .append("；相对复核预留 ")
            .append(formatNum(reserve))
            .append(" 差额 ")
            .append(formatNum(deficit))
            .append("），已暂停下一次")
            .append(stageLabel)
            .append("调用");
      } else if (deficit > 0L) {
        msg.append("本单已用 ")
            .append(formatNum(used))
            .append(" Token，扣除复核预留 ")
            .append(formatNum(reserve))
            .append(" 后余额不足（差额 ")
            .append(formatNum(deficit))
            .append("），已暂停下一次")
            .append(stageLabel)
            .append("调用以保护独立复核额度");
      } else {
        msg.append("本单已用 ")
            .append(formatNum(used))
            .append(" Token，扣除复核预留 ")
            .append(formatNum(reserve))
            .append(" 后非复核可用量已为 0，已暂停下一次")
            .append(stageLabel)
            .append("调用以保留独立复核额度");
      }
    }
    if (snap.unconfirmedCount() > 0) {
      msg.append("（另有 ").append(snap.unconfirmedCount()).append(" 条未确认回执，未计为 0）");
    }

    String nextStep =
        "如需继续「"
            + formatStepsZh(pendingSteps)
            + "」，请明确调整本单软上限或复核预留并保存变更依据，再由本人确认恢复；也可直接查看已有回执与产物。";

    return new ExternalHubModels.BudgetPauseInfo(
        true,
        safe(pausedAt),
        safe(pauseId),
        safe(blockedStage),
        safe(blockedAction),
        reasonCode,
        deficit,
        overrun,
        pendingSteps == null ? List.of() : List.copyOf(pendingSteps),
        msg.toString(),
        nextStep,
        snap.version());
  }

  private static ExternalHubModels.BudgetAccountingBasis buildAccountingBasis(
      boolean includeScheduling, boolean includeLinked) {
    String summary =
        "沿用 SH-01 账本同一口径（Token）：计入本单执行终态、同单修订、显式重试与分片复核，缓存按 SH-01 回执总计计入（不重复相加）；"
            + (includeScheduling ? "已计入 Codex 调度用量；" : "不含 Codex 调度用量（单独列示）；")
            + (includeLinked ? "已计入同项目直接关联修订子单。" : "不含其他关联子单（仅当前单生效）。");
    return new ExternalHubModels.BudgetAccountingBasis(
        "SH-01",
        "tokens",
        true,
        includeScheduling,
        true,
        true,
        true,
        true,
        includeLinked,
        "SH-01 同槽位去重（session+stage / attempt / eventId），复核终态与回执不双计",
        summary);
  }

  private static ExternalHubModels.BudgetPauseInfo extractPauseInfo(
      JsonNode manifest,
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      boolean configured,
      Long softLimit,
      Long reviewReserve,
      long countedUsage,
      long overrun,
      long reserveShortfall) {
    boolean autoPaused =
        autonomy != null
            && autonomy.present()
            && "paused".equalsIgnoreCase(autonomy.status())
            && REASON_BUDGET_PAUSED.equalsIgnoreCase(autonomy.reasonCode());
    boolean rawPaused =
        rawAutonomyState != null
            && "paused".equalsIgnoreCase(rawAutonomyState.path("status").asText(""))
            && REASON_BUDGET_PAUSED.equalsIgnoreCase(rawAutonomyState.path("reasonCode").asText(""));
    if (!autoPaused && !rawPaused) {
      return new ExternalHubModels.BudgetPauseInfo(
          false, "", "", "", "", "", 0L, 0L, List.of(), "", "", 0);
    }
    JsonNode bp = rawAutonomyState == null ? null : rawAutonomyState.path("budgetPause");
    String blockedStage =
        bp != null && !bp.path("blockedStage").asText("").isBlank()
            ? bp.path("blockedStage").asText("")
            : (autonomy != null && !autonomy.currentStage().isBlank()
                ? autonomy.currentStage()
                : (rawAutonomyState == null ? "" : rawAutonomyState.path("currentStage").asText("")));
    String blockedAction =
        bp != null && !bp.path("blockedAction").asText("").isBlank()
            ? bp.path("blockedAction").asText("")
            : blockedStage;
    String pauseId =
        rawAutonomyState == null ? "" : rawAutonomyState.path("pauseId").asText("");
    String pausedAt =
        bp != null && !bp.path("pausedAt").asText("").isBlank()
            ? bp.path("pausedAt").asText("")
            : (rawAutonomyState == null ? "" : rawAutonomyState.path("pausedAt").asText(""));
    List<String> pendingSteps = new ArrayList<>();
    if (bp != null && bp.path("pendingSteps").isArray()) {
      for (JsonNode s : bp.path("pendingSteps")) {
        String v = s.asText("").trim();
        if (!v.isEmpty()) pendingSteps.add(v);
      }
    }
    if (pendingSteps.isEmpty()) {
      pendingSteps = pendingStepsFromManifest(manifest, blockedStage);
    }
    boolean isReview = "review".equals(blockedStage);
    long deficit =
        configured && softLimit != null
            ? (isReview ? Math.max(0L, countedUsage - softLimit) : reserveShortfall)
            : (bp == null ? 0L : Math.max(0L, bp.path("deficitTokens").asLong(0L)));
    long effectiveOverrun =
        configured
            ? overrun
            : (bp == null ? 0L : Math.max(0L, bp.path("overrunTokens").asLong(0L)));
    String reasonCode =
        bp != null && !bp.path("reasonCode").asText("").isBlank()
            ? bp.path("reasonCode").asText("")
            : (effectiveOverrun > 0L ? PAUSE_SOFT_LIMIT_EXCEEDED : PAUSE_RESERVE_PROTECTED);
    String summary =
        bp != null && !bp.path("summaryMessage").asText("").isBlank()
            ? bp.path("summaryMessage").asText("")
            : (autonomy != null && !autonomy.detail().isBlank()
                ? autonomy.detail()
                : "本单预算余额不足，已暂停下一次调用");
    String nextStep =
        bp != null && !bp.path("nextStep").asText("").isBlank()
            ? bp.path("nextStep").asText("")
            : "请核对本单预算并在需要时明确调整上限或复核预留，随后由本人确认恢复。";
    int verAtPause = bp == null ? 0 : bp.path("budgetVersionAtPause").asInt(0);
    return new ExternalHubModels.BudgetPauseInfo(
        true,
        pausedAt,
        pauseId,
        blockedStage,
        blockedAction,
        reasonCode,
        deficit,
        effectiveOverrun,
        List.copyOf(pendingSteps),
        summary,
        nextStep,
        verAtPause);
  }

  private static ExternalHubModels.ProviderQuota5hInfo extractProviderQuota5h(
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> events) {
    boolean observed = false;
    String resetAt = "";
    if (autonomy != null && autonomy.present()) {
      String rc = safe(autonomy.reasonCode()).toUpperCase();
      if ("QUOTA_5H".equals(rc) || "QUOTA_EXHAUSTED".equals(rc)) {
        observed = true;
      }
    }
    if (rawAutonomyState != null) {
      String rawReset =
          ExternalRecoveryEvaluator.extractQuotaResetText(
              rawAutonomyState.path("reviewQuotaResetAt").asText(""));
      if (!rawReset.isEmpty()) {
        observed = true;
        resetAt = rawReset;
      }
    }
    if (stages != null) {
      for (ExternalHubModels.StageView sv : stages) {
        if (sv == null) continue;
        String rc = safe(sv.reasonCode()).toUpperCase();
        if ("QUOTA_5H".equals(rc) || "QUOTA_EXHAUSTED".equals(rc)) {
          observed = true;
        }
        String r = ExternalRecoveryEvaluator.extractQuotaResetText(sv.reason());
        if (!r.isEmpty() && resetAt.isEmpty()) {
          resetAt = r;
        }
      }
    }
    if (events != null) {
      for (int i = events.size() - 1; i >= 0; i--) {
        ExternalHubModels.EventView ev = events.get(i);
        if (ev == null || "import".equals(ev.provenance())) continue;
        String rc = safe(ev.reasonCode()).toUpperCase();
        if ("QUOTA_5H".equals(rc) || "QUOTA_EXHAUSTED".equals(rc)) {
          observed = true;
          if (resetAt.isEmpty()) {
            String r = ExternalRecoveryEvaluator.extractQuotaResetText(ev.body());
            if (!r.isEmpty()) resetAt = r;
          }
        }
      }
    }
    if (!observed) {
      return new ExternalHubModels.ProviderQuota5hInfo(
          false,
          "NONE",
          "",
          "供应商五小时限额独立于本单软预算；当前未观测到 5h 限额阻断，未配置时不替用户做充值或切换决定。");
    }
    if (!resetAt.isEmpty()) {
      Instant resetInstant = ExternalRecoveryEvaluator.parseFlexibleInstant(resetAt);
      if (resetInstant != null) {
        boolean active = Instant.now().isBefore(resetInstant);
        return new ExternalHubModels.ProviderQuota5hInfo(
            true,
            active ? "ACTIVE" : "EXPIRED",
            resetAt,
            active
                ? "供应商五小时限额独立提示：已触发 5h 限额，预计重置时间 " + resetAt + "（与本单软上限独立计算）。"
                : "供应商五小时限额独立提示：曾触发 5h 限额，已过记录重置时间 " + resetAt + "（与本单软上限独立计算）。");
      }
    }
    return new ExternalHubModels.ProviderQuota5hInfo(
        true,
        "OBSERVED",
        resetAt,
        "供应商五小时限额独立提示：本单曾观测到 5h 限额回执（与本单软上限独立计算，不代决定充值或切换）。");
  }

  private static String formatUnconfirmedRef(ExternalHubModels.UsageTraceEntry entry) {
    String st = stageLabel(entry.stage());
    String aid = safe(entry.attemptId());
    String shortAid = aid.isEmpty() ? "" : (aid.length() > 8 ? aid.substring(0, 8) : aid);
    String kind = "scheduling".equals(entry.category()) ? "调度" : (st.isEmpty() ? "执行" : st);
    return shortAid.isEmpty() ? kind : (kind + "#" + shortAid);
  }

  static String stageLabel(String stage) {
    return switch (safe(stage)) {
      case "design" -> "设计";
      case "develop" -> "开发";
      case "review" -> "复核";
      case "orchestrate" -> "调度";
      default -> safe(stage);
    };
  }

  static String formatStepsZh(List<String> steps) {
    if (steps == null || steps.isEmpty()) return "后续步骤";
    List<String> out = new ArrayList<>(steps.size());
    for (String s : steps) {
      out.add(stageLabel(s));
    }
    return String.join(" → ", out);
  }

  static String formatNum(long n) {
    return String.format("%,d", n);
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }
}
