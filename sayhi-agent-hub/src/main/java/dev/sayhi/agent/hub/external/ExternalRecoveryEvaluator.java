package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SH-04 统一中断恢复只读诊断评估器。
 *
 * <p>基于 (projectId, runId, stage, nativeSessionId, attemptNo) 可信证据进行纯只读派生分类，
 * 绝不改写原始执行记录、绝不暴露密钥/本机路径/原始请求/未脱敏日志、绝不把缺证据或断线猜成未发送。
 */
final class ExternalRecoveryEvaluator {

  static final String CAT_TERMINAL_SUCCESS = "TERMINAL_SUCCESS";
  static final String CAT_TERMINAL_FAILED = "TERMINAL_FAILED";
  static final String CAT_REJECTED = "REJECTED";
  static final String CAT_AUTH_ERROR = "AUTH_ERROR";
  static final String CAT_QUOTA_EXHAUSTED = "QUOTA_EXHAUSTED";
  static final String CAT_NOT_SENT_CONFIRMED = "NOT_SENT_CONFIRMED";
  static final String CAT_DISPATCHED_NO_TERMINAL = "DISPATCHED_NO_TERMINAL";

  static final String ACTION_PROBE = "PROBE";
  static final String ACTION_RECONCILE = "RECONCILE";
  static final String ACTION_RETRY_STAGE = "RETRY_STAGE";

  private static final List<String> STAGES = List.of("design", "develop", "review");
  private static final Pattern UUID_RE =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
  private static final Pattern QUOTA_5H_RESET_RE =
      Pattern.compile(
          "(?:will\\s+reset\\s+at|reset(?:s)?\\s+at|available\\s+again\\s+at)\\s+"
              + "((\\d{4}-\\d{2}-\\d{2})[ T](\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)"
              + "(?: ?(Z|[+-]\\d{2}:?\\d{2}))?(?: [A-Za-z0-9_+.-]{1,16})?)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern ISO_RESET_RE =
      Pattern.compile(
          "^(\\d{4}-\\d{2}-\\d{2})[ T](\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)(?: ?(Z|[+-]\\d{2}:?\\d{2}))?(?: [A-Za-z0-9_+.-]{1,16})?$");
  private static final Pattern SECRET_RE =
      Pattern.compile(
          "sk-[A-Za-z0-9_-]{12,}|AKIA[0-9A-Z]{12,}|\\b(?:gh[pousr]_[A-Za-z0-9]{12,}|github_pat_[A-Za-z0-9_]{12,})"
              + "|\\bxox[baprs]-[A-Za-z0-9-]{12,}|\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}"
              + "|-----BEGIN [A-Z ]*PRIVATE KEY-----",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern ABS_PATH_RE =
      Pattern.compile("(?:/(?:Users|home|var|tmp|private|etc|opt|Library|Volumes|root)/[^\\s'\"`<>|;,()]+|[A-Za-z]:\\\\[^\\s'\"`<>|;,()]+)");
  private static final Set<String> UNKNOWN_CALL_CODES =
      Set.of(
          "LAUNCH_UNKNOWN",
          "SPAWN_UNKNOWN",
          "PROCESS_ALIVE",
          "PROCESS_IDENTITY",
          "RECEIPT_UNKNOWN",
          "ATTEMPT_UNKNOWN",
          "ATTEMPT_INTERRUPTED",
          "ATTEMPT_MISMATCH",
          "MANIFEST_UNKNOWN",
          "GATE_UNKNOWN");
  private static final Pattern REVIEW_FAILURE_RE =
      Pattern.compile("(?i)\\bCHANGES_REQUESTED\\b|(?m)^\\s*BLOCK\\s*:");
  private static final Pattern REVIEW_PASS_LINE_RE =
      Pattern.compile("(?m)^\\s*PASS\\s*$");
  private static final Pattern REVIEW_PASS_WORD_RE =
      Pattern.compile("\\bPASS\\b");
  private static final Pattern SHA256_RE =
      Pattern.compile("\\b[0-9a-fA-F]{64}\\b");

  private ExternalRecoveryEvaluator() {}

  record RuntimeContext(
      boolean readOnlyProject,
      boolean autonomyEnabled,
      boolean autonomyManagedProject,
      boolean neonOnlyRoute,
      boolean inMemoryBusy,
      boolean budgetAllowsStage) {
    RuntimeContext(
        boolean readOnlyProject,
        boolean autonomyEnabled,
        boolean autonomyManagedProject,
        boolean neonOnlyRoute,
        boolean inMemoryBusy) {
      this(readOnlyProject, autonomyEnabled, autonomyManagedProject, neonOnlyRoute, inMemoryBusy, true);
    }
  }

  static boolean isAllNeonRoute(boolean configNeonOnly, String routeSummary) {
    if (isMixedStageRoute(routeSummary)) return false;
    if (configNeonOnly) {
      return true;
    }
    String r = safe(routeSummary);
    return r.contains("design=agy/gemini-4-neon-high")
        && r.contains("develop=agy/gemini-4-neon-high")
        && r.contains("review=agy/gemini-4-neon-high");
  }

  static boolean isMixedStageRoute(String routeSummary) {
    String route = safe(routeSummary);
    return ExternalAutonomyRouteMatrix.WAITING_CONFIGURATION.equals(route) || route.contains(";revision=");
  }

  static boolean isProcessAlive(long pid, String expectedStartedAt) {
    if (pid <= 0) {
      return false;
    }
    Optional<ProcessHandle> found = ProcessHandle.of(pid);
    if (found.isEmpty() || !found.get().isAlive()) {
      return false;
    }
    String expected = safe(expectedStartedAt);
    if (expected.isEmpty()) {
      return true;
    }
    String actual = found.get().info().startInstant().map(Instant::toString).orElse("");
    return !actual.isEmpty() && expected.equals(actual);
  }

  static boolean isManifestPidAlive(JsonNode manifest) {
    if (manifest == null || manifest.path("activeAttemptId").asText("").isBlank()) {
      return false;
    }
    long pid = manifest.path("pid").asLong(0L);
    return pid > 0 && isProcessAlive(pid, "");
  }

  static boolean isLaunchPidAlive(JsonNode rawAutonomyState) {
    if (rawAutonomyState == null) {
      return false;
    }
    JsonNode launch = rawAutonomyState.path("launch");
    if (launch.path("action").asText("").isBlank() || launch.path("exited").asBoolean(false)) {
      return false;
    }
    long pid = launch.path("pid").asLong(0L);
    String startedAt = launch.path("processStartedAt").asText("");
    return pid > 0 && isProcessAlive(pid, startedAt);
  }

  static Instant parseFlexibleInstant(String raw) {
    String s = safe(raw);
    if (s.isEmpty()) {
      return null;
    }
    try {
      return Instant.parse(s);
    } catch (DateTimeException ignored) {
      // fall through
    }
    Matcher m = ISO_RESET_RE.matcher(s);
    if (!m.matches()) {
      return null;
    }
    try {
      LocalDate date = LocalDate.parse(m.group(1));
      LocalTime time = LocalTime.parse(m.group(2));
      String off = m.group(3);
      if (off == null || off.isBlank()) {
        return null;
      }
      String normOff = off.length() == 5 ? off.substring(0, 3) + ":" + off.substring(3) : off;
      return OffsetDateTime.of(date, time, ZoneOffset.of(normOff)).toInstant();
    } catch (DateTimeException ignored) {
      return null;
    }
  }

  static String extractQuotaResetText(String raw) {
    String s = safe(raw);
    if (s.isEmpty()) {
      return "";
    }
    if (ISO_RESET_RE.matcher(s).matches()) {
      return sanitizeText(s, 64);
    }
    Matcher m = QUOTA_5H_RESET_RE.matcher(s);
    if (m.find()) {
      return sanitizeText(m.group(1), 64);
    }
    return "";
  }

  static String sanitizeText(String raw, int maxLen) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    String cleaned = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
    cleaned = SECRET_RE.matcher(cleaned).replaceAll("[已脱敏凭据]");
    cleaned = ABS_PATH_RE.matcher(cleaned).replaceAll("[已脱敏路径]");
    StringBuilder sb = new StringBuilder(Math.min(cleaned.length(), maxLen));
    boolean prevSpace = false;
    for (int i = 0; i < cleaned.length(); i++) {
      char c = cleaned.charAt(i);
      if (Character.isISOControl(c)) {
        continue;
      }
      if (c == ' ') {
        if (prevSpace || sb.length() == 0) {
          continue;
        }
        prevSpace = true;
      } else {
        prevSpace = false;
      }
      sb.append(c);
      if (sb.length() >= maxLen) {
        break;
      }
    }
    return sb.toString().trim();
  }

  static ExternalHubModels.RecoveryView evaluate(
      String projectId,
      String runId,
      JsonNode manifest,
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> events,
      ExternalHubModels.Gate gate,
      ExternalHubModels.ReviewView review,
      List<ExternalHubModels.DecisionView> decisions,
      String runState,
      RuntimeContext runtime) {

    String decidedState = validDecisionState(decisions);
    boolean hasDecision = !decidedState.isEmpty();
    boolean autonomyPresent = autonomy != null && autonomy.present();
    String autoStatus = autonomyPresent ? safe(autonomy.status()).toLowerCase() : "";
    String autoReason = autonomyPresent ? safe(autonomy.reasonCode()).toUpperCase() : "";
    boolean explicitlyRejected =
        ExternalHubService.hasExplicitHumanRejection(manifest, decisions)
            || "HUMAN_REJECTED".equals(autoReason);
    String lowRunState = safe(runState).toLowerCase();
    String manifestState = manifest == null ? "" : safe(manifest.path("state").asText("")).toLowerCase();
    boolean completed =
        hasDecision
            || explicitlyRejected
            || "approved".equals(lowRunState)
            || "rejected".equals(lowRunState)
            || "completed".equals(lowRunState)
            || "discussion-complete".equals(lowRunState)
            || "approved".equals(manifestState)
            || "rejected".equals(manifestState);
    boolean gateReady =
        !completed
            && gate != null
            && gate.ready()
            && !gate.blocked()
            && (gate.problems() == null || gate.problems().isEmpty());

    boolean neonOnlyRoute = isAllNeonRoute(runtime.neonOnlyRoute(), autonomy == null ? "" : autonomy.route());
    String pauseId = rawAutonomyState == null ? "" : safe(rawAutonomyState.path("pauseId").asText(""));
    boolean launchNonEmpty =
        rawAutonomyState != null && !safe(rawAutonomyState.path("launch").path("action").asText("")).isEmpty();
    boolean processAlive =
        runtime.inMemoryBusy() || isManifestPidAlive(manifest) || isLaunchPidAlive(rawAutonomyState);

    // 已完成、已审批、人工明确拒绝或审批就绪：绝不展示误导性恢复或重试按钮。
    if (completed || gateReady) {
      return new ExternalHubModels.RecoveryView(
          false,
          false,
          completed,
          runtime.readOnlyProject(),
          neonOnlyRoute,
          false,
          "",
          manifest == null ? 0 : manifest.path("attemptSeq").asInt(0),
          "",
          CAT_TERMINAL_SUCCESS,
          explicitlyRejected ? "已人工拒绝并终结" : "已完成或待审批",
          "YES",
          explicitlyRejected
              ? "该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启"
              : (completed ? "工单已终结，无需恢复操作" : "当前补丁与独立复核已就绪，等待本人审批"),
          new ExternalHubModels.RecoveryEvidence("已定稿记录", "run=" + shortId(runId), "", "", false, ""),
          "NONE",
          "无需恢复",
          "NOT_APPLICABLE",
          "无需操作",
          "当前状态无需或不允许发起新的模型调用。",
          "",
          "",
          false,
          false,
          "",
          List.of());
    }

    // 正常排队/运行中（非暂停）：不展示中断恢复卡片。
    boolean normalRunning =
        ("queued".equals(autoStatus) || "launching".equals(autoStatus) || "running".equals(autoStatus))
            || ("running".equals(lowRunState) && processAlive && !"paused".equals(autoStatus));
    if (normalRunning && !"paused".equals(autoStatus)) {
      return new ExternalHubModels.RecoveryView(
          false,
          false,
          false,
          runtime.readOnlyProject(),
          neonOnlyRoute,
          processAlive,
          manifest == null ? "" : safe(manifest.path("currentStage").asText("")),
          manifest == null ? 0 : manifest.path("attemptSeq").asInt(0),
          manifest == null ? "" : safe(manifest.path("activeAttemptId").asText("")),
          CAT_DISPATCHED_NO_TERMINAL,
          "运行中",
          "UNKNOWN",
          "当前阶段正在执行中，请等待结束",
          new ExternalHubModels.RecoveryEvidence("进行中状态", "run=" + shortId(runId), "", "", false, ""),
          "NONE",
          "等待执行完成",
          "NOT_APPLICABLE",
          "运行中不可重复发起",
          "当前阶段正在运行，禁止重复发起调用。",
          "",
          "",
          false,
          false,
          "",
          List.of());
    }

    // 判断是否处于中断/受阻/暂停/失败状态
    boolean hasFailedOrInterruptedStage = false;
    if (stages != null) {
      for (ExternalHubModels.StageView sv : stages) {
        String st = safe(sv.status()).toLowerCase();
        if ("failed".equals(st)
            || "interrupted".equals(st)
            || "error".equals(st)
            || "changes-requested".equals(st)
            || "changes_requested".equals(st)
            || ("running".equals(st) && !processAlive)) {
          hasFailedOrInterruptedStage = true;
          break;
        }
      }
    }
    boolean hasStaleActiveAttempt =
        manifest != null && !safe(manifest.path("activeAttemptId").asText("")).isEmpty() && !processAlive;
    boolean interrupted =
        "paused".equals(autoStatus)
            || "failed".equals(lowRunState)
            || "interrupted".equals(lowRunState)
            || "changes-requested".equals(lowRunState)
            || "changes_requested".equals(lowRunState)
            || "blocked".equals(lowRunState)
            || hasFailedOrInterruptedStage
            || hasStaleActiveAttempt
            || launchNonEmpty;

    if (!interrupted) {
      return new ExternalHubModels.RecoveryView(
          false,
          false,
          false,
          runtime.readOnlyProject(),
          neonOnlyRoute,
          false,
          manifest == null ? "" : safe(manifest.path("currentStage").asText("")),
          manifest == null ? 0 : manifest.path("attemptSeq").asInt(0),
          "",
          CAT_DISPATCHED_NO_TERMINAL,
          "未中断",
          "NO",
          "工单当前未处于中断或失败状态",
          new ExternalHubModels.RecoveryEvidence("工单状态", "run=" + shortId(runId), "", "", false, ""),
          "NONE",
          "无需恢复",
          "NOT_APPLICABLE",
          "无需操作",
          "当前状态无需或不允许发起新的模型调用。",
          "",
          "",
          false,
          false,
          "",
          List.of());
    }

    // 1. 定位唯一受阻阶段、尝试编号、attemptId、原生会话 ID
    String stage = resolveTargetStage(manifest, rawAutonomyState, autonomy, stages);
    String stageLabel = stageLabel(stage);
    JsonNode manifestStage = manifest == null ? null : manifest.path("stages").path(stage);
    ExternalHubModels.StageView stageView = findStageView(stages, stage);
    int attemptNo = manifest == null ? 0 : Math.max(0, manifest.path("attemptSeq").asInt(0));
    String launchStage = rawAutonomyState == null ? "" : safe(rawAutonomyState.path("launch").path("stage").asText(""));
    String launchAttemptId =
        rawAutonomyState == null ? "" : safe(rawAutonomyState.path("launch").path("attemptId").asText(""));
    String manifestCurrentStage = manifest == null ? "" : safe(manifest.path("currentStage").asText(""));
    String manifestActiveAttemptId = manifest == null ? "" : safe(manifest.path("activeAttemptId").asText(""));
    String manifestStageAttemptId =
        manifestStage == null ? "" : safe(manifestStage.path("attemptId").asText(""));
    String stageViewAttemptId = stageView == null ? "" : safe(stageView.attemptId());
    boolean stageLaunchInFlight = launchNonEmpty && (launchStage.isEmpty() || stage.equals(launchStage));
    boolean activeAttemptTargetsStage =
        !manifestActiveAttemptId.isEmpty() && stage.equals(manifestCurrentStage);
    String attemptId =
        firstNonBlank(
            launchNonEmpty && stage.equals(launchStage) ? launchAttemptId : "",
            activeAttemptTargetsStage ? manifestActiveAttemptId : "",
            manifestStageAttemptId,
            stageViewAttemptId);
    if (attemptNo == 0 && !attemptId.isEmpty()) {
      attemptNo = 1;
    }

    boolean manifestStageMatchesAttempt =
        attemptId.isEmpty()
            || (!manifestStageAttemptId.isEmpty() && attemptId.equals(manifestStageAttemptId));
    boolean stageViewMatchesAttempt =
        attemptId.isEmpty()
            || (!stageViewAttemptId.isEmpty() && attemptId.equals(stageViewAttemptId));

    ExternalHubModels.EventView rawMatchedTerminal =
        findLatestLiveClientTerminal(events, stage, attemptId);
    String expectedClient =
        manifestStageMatchesAttempt && manifestStage != null
            ? safe(manifestStage.path("client").asText(""))
            : "";
    java.util.Set<String> liveClients = new java.util.HashSet<>();
    if (!expectedClient.isEmpty()) {
      liveClients.add(expectedClient);
    }
    java.util.Set<String> candidateSessionIds = new java.util.HashSet<>();
    if (manifestStageMatchesAttempt && manifestStage != null) {
      String msSession = safe(manifestStage.path("sessionId").asText(""));
      if (UUID_RE.matcher(msSession).matches()) {
        candidateSessionIds.add(msSession);
      }
    }
    if (stageViewMatchesAttempt && stageView != null) {
      String svSession = safe(stageView.sessionId());
      if (UUID_RE.matcher(svSession).matches()) {
        candidateSessionIds.add(svSession);
      }
    }
    if (rawMatchedTerminal != null && rawMatchedTerminal.nativeSession()) {
      String mtSession = safe(rawMatchedTerminal.sessionId());
      if (UUID_RE.matcher(mtSession).matches()) {
        candidateSessionIds.add(mtSession);
      }
    }
    if (events != null && !attemptId.isEmpty()) {
      for (ExternalHubModels.EventView ev : events) {
        if (ev == null || !"live".equals(ev.provenance()) || !stage.equals(ev.stage())) {
          continue;
        }
        if (!attemptId.equals(safe(ev.attemptId()))) {
          continue;
        }
        String src = safe(ev.source());
        if (!src.startsWith("cli:") || src.length() <= 4) {
          continue;
        }
        liveClients.add(src.substring(4));
        if (ev.nativeSession()) {
          String evSession = safe(ev.sessionId());
          if (UUID_RE.matcher(evSession).matches()) {
            candidateSessionIds.add(evSession);
          }
        }
      }
    }
    boolean liveIdentityConflict = liveClients.size() > 1 || candidateSessionIds.size() > 1;
    ExternalHubModels.EventView matchedTerminal = liveIdentityConflict ? null : rawMatchedTerminal;
    String nativeSessionId =
        !liveIdentityConflict && candidateSessionIds.size() == 1
            ? candidateSessionIds.iterator().next()
            : "";

    String stageStatus =
        firstNonBlank(
            manifestStageMatchesAttempt && manifestStage != null
                ? manifestStage.path("status").asText("")
                : "",
            stageViewMatchesAttempt && stageView != null ? stageView.status() : "")
            .toLowerCase();
    String stageTerminal =
        manifestStageMatchesAttempt && manifestStage != null
            ? safe(manifestStage.path("terminal").asText(""))
            : "";
    String stageReasonCode =
        firstNonBlank(
            manifestStageMatchesAttempt && manifestStage != null
                ? manifestStage.path("reasonCode").asText("")
                : "",
            stageViewMatchesAttempt && stageView != null ? stageView.reasonCode() : "")
            .toUpperCase();
    String terminalReasonCode =
        matchedTerminal == null ? "" : safe(matchedTerminal.reasonCode()).toUpperCase();

    // 检查是否已有绑定当前 (stage, attemptNo, attemptId) 的只读回查记录
    JsonNode probeNode = rawAutonomyState == null ? null : rawAutonomyState.path("recoveryProbe");
    boolean probeMatchesAttempt =
        probeNode != null
            && probeNode.isObject()
            && !safe(probeNode.path("probedAt").asText("")).isEmpty()
            && stage.equals(safe(probeNode.path("stage").asText("")))
            && probeNode.path("attemptNo").asInt(-1) == attemptNo
            && (attemptId.isEmpty()
                || attemptId.equals(safe(probeNode.path("attemptId").asText(""))))
            && !probeNode.path("processAlive").asBoolean(false);
    String probeCategory =
        probeMatchesAttempt ? safe(probeNode.path("recoveryCategory").asText("")).toUpperCase() : "";
    String probeCheckedAt = probeMatchesAttempt ? safe(probeNode.path("probedAt").asText("")) : "";
    String probeHint = probeMatchesAttempt ? sanitizeText(probeNode.path("recoveryHint").asText(""), 160) : "";
    String probeQuotaReset =
        probeMatchesAttempt ? extractQuotaResetText(probeNode.path("quotaResetAt").asText("")) : "";

    String quotaResetAt =
        firstNonBlank(
            manifestStageMatchesAttempt && manifestStage != null
                ? extractQuotaResetText(manifestStage.path("quotaResetAt").asText(""))
                : "",
            "review".equals(stage)
                    && manifestStageMatchesAttempt
                    && !UNKNOWN_CALL_CODES.contains(autoReason)
                    && !launchNonEmpty
                    && rawAutonomyState != null
                ? extractQuotaResetText(rawAutonomyState.path("reviewQuotaResetAt").asText(""))
                : "",
            probeQuotaReset,
            matchedTerminal == null ? "" : extractQuotaResetText(matchedTerminal.body()));

    String nativeSessionRef = nativeSessionId.isEmpty() ? "无原生会话" : "会话 " + shortId(nativeSessionId, 8);
    String attemptIdRef =
        attemptId.isEmpty()
            ? "尝试 #" + attemptNo
            : "尝试 #" + attemptNo + " (" + shortId(attemptId, 8) + ")";
    String eventRef =
        matchedTerminal != null && !safe(matchedTerminal.eventId()).isEmpty()
            ? " · 回执 " + shortId(matchedTerminal.eventId(), 8)
            : "";
    String safeLocation =
        "stage=" + stage + " · " + attemptIdRef + " · " + nativeSessionRef + eventRef;

    boolean unknownLatestOutcome = UNKNOWN_CALL_CODES.contains(autoReason) || launchNonEmpty;
    boolean manifestLagging =
        activeAttemptTargetsStage
            || (!manifestActiveAttemptId.isEmpty() && manifestActiveAttemptId.equals(attemptId))
            || !manifestStageMatchesAttempt
            || "running".equals(stageStatus)
            || "interrupted".equals(stageStatus)
            || stageLaunchInFlight;
    String currentPatchSha = gate == null ? "" : safe(gate.patchSha256());
    boolean reviewPassConfirmed =
        review != null
            && review.present()
            && "PASS".equalsIgnoreCase(safe(review.verdict()))
            && review.blocking() == 0;
    boolean reviewPatchMismatch =
        "review".equals(stage)
            && matchedTerminal != null
            && isReviewPatchMismatch(matchedTerminal.body(), currentPatchSha);
    boolean terminalReviewChanges =
        "review".equals(stage)
            && matchedTerminal != null
            && !reviewPatchMismatch
            && ("CHANGES_REQUESTED".equals(terminalReasonCode)
                || isReviewFailureText(matchedTerminal.title(), matchedTerminal.body()));
    boolean reviewChangesBlocked =
        "review".equals(stage)
            && (terminalReviewChanges
                || (!unknownLatestOutcome
                    && ("CHANGES_REQUESTED".equals(autoReason)
                        || "CHANGES_REQUESTED".equals(stageReasonCode)
                        || (manifestStageMatchesAttempt
                            && review != null
                            && review.present()
                            && ("CHANGES_REQUESTED".equalsIgnoreCase(review.verdict())
                                || review.blocking() > 0)))));
    boolean terminalEventSuccess =
        matchedTerminal != null
            && isSuccessfulTerminalEvent(matchedTerminal, currentPatchSha)
            && (!"review".equals(stage) || !reviewChangesBlocked);
    boolean stageDone =
        "done".equals(stageStatus)
            && (!"review".equals(stage)
                || (!reviewChangesBlocked && reviewPassConfirmed && !reviewPatchMismatch));

    boolean canWriteHub =
        !runtime.readOnlyProject() && runtime.autonomyEnabled() && runtime.autonomyManagedProject();
    String expectedRetryKey =
        UUID_RE.matcher(pauseId).matches()
            ? ("retry|" + runId + "|" + stage + "|" + attemptNo + "|" + pauseId)
            : "";
    boolean retryAlreadySubmitted =
        rawAutonomyState != null
            && !expectedRetryKey.isEmpty()
            && (expectedRetryKey.equals(safe(rawAutonomyState.path("lastRecoveryIdempotencyKey").asText("")))
                || expectedRetryKey.equals(safe(rawAutonomyState.path("lastConsumedRecoveryKey").asText(""))));
    boolean canRetryAutonomy =
        canWriteHub
            && rawAutonomyState != null
            && "paused".equals(autoStatus)
            && UUID_RE.matcher(pauseId).matches()
            && !retryAlreadySubmitted
            && !stageDone
            && !processAlive
            && !reviewChangesBlocked;

    // 2. 按严格顺序归类 7 态：已确证终态优先 → 确切专项错误优先 → 确证未发送 → 保守暂停兜底
    String category;
    String hasNativeResult;
    String shortReason;
    String evidenceType;
    String recommendedAction;
    String billingRisk;
    String recoveryHint = "";
    boolean probeRequiredBeforeRetry = false;
    List<String> allowedActions = new ArrayList<>();

    boolean isQuota =
        CAT_QUOTA_EXHAUSTED.equals(probeCategory)
            || (!unknownLatestOutcome
                && ("QUOTA_5H".equals(stageReasonCode)
                    || "QUOTA_EXHAUSTED".equals(stageReasonCode)
                    || "QUOTA_5H".equals(terminalReasonCode)
                    || "QUOTA_EXHAUSTED".equals(terminalReasonCode)
                    || "QUOTA_5H".equals(autoReason)
                    || "QUOTA_EXHAUSTED".equals(autoReason)));

    boolean isAuth =
        !isQuota
            && (CAT_AUTH_ERROR.equals(probeCategory)
                || (!unknownLatestOutcome
                    && ("AUTH_ERROR".equals(stageReasonCode)
                        || "AUTH_ERROR".equals(terminalReasonCode)
                        || "AUTH_ERROR".equals(autoReason))));

    boolean isRejected =
        !isQuota
            && !isAuth
            && (reviewChangesBlocked
                || CAT_REJECTED.equals(probeCategory)
                || (!unknownLatestOutcome
                    && ("DESIGN_READ_DENIED".equals(stageReasonCode)
                        || "DESIGN_READ_DENIED".equals(terminalReasonCode)
                        || "REJECTED".equals(stageReasonCode)
                        || "REJECTED".equals(terminalReasonCode)
                        || "REJECTED".equals(autoReason)
                        || "DESIGN_READ_DENIED".equals(autoReason))));

    boolean freshNextStageAfterReconcile =
        "STAGE_RECONCILED".equals(autoReason)
            && ("pending".equals(stageStatus) || stageStatus.isEmpty())
            && attemptId.isEmpty()
            && matchedTerminal == null
            && nativeSessionId.isEmpty()
            && !launchNonEmpty
            && !processAlive;

    boolean hasAutonomyFailureReason =
        "WORKTREE_FAILED".equals(autoReason)
            || "COLLECT_FAILED".equals(autoReason)
            || "PATCH_INVALID".equals(autoReason)
            || "RECEIPT_MISSING".equals(autoReason)
            || "RECEIPT_STALE".equals(autoReason)
            || "RECEIPT_INVALID".equals(autoReason)
            || "HANDOFF_MISSING".equals(autoReason);

    boolean terminalNotSentConfirmed =
        matchedTerminal != null
            && "terminal".equals(matchedTerminal.type())
            && !attemptId.isEmpty()
            && attemptId.equals(safe(matchedTerminal.attemptId()))
            && !reviewPatchMismatch
            && CAT_NOT_SENT_CONFIRMED.equals(terminalReasonCode)
            && !matchedTerminal.nativeSession()
            && safe(matchedTerminal.sessionId()).isEmpty()
            && !activeAttemptTargetsStage
            && !attemptId.equals(manifestActiveAttemptId)
            && !"running".equals(stageStatus)
            && stageTerminal.isEmpty()
            && !stageDone
            && !terminalEventSuccess
            && !reviewChangesBlocked
            && !isQuota
            && !isAuth
            && !isRejected
            && !hasAutonomyFailureReason
            && (probeCategory.isEmpty() || CAT_NOT_SENT_CONFIRMED.equals(probeCategory))
            && (stageReasonCode.isEmpty()
                || CAT_NOT_SENT_CONFIRMED.equals(stageReasonCode)
                || "SPAWN_FAILED".equals(stageReasonCode));

    boolean matchedTerminalMissingNative =
        matchedTerminal != null
            && "terminal".equals(matchedTerminal.type())
            && (CAT_DISPATCHED_NO_TERMINAL.equals(terminalReasonCode)
                || (manifestStageMatchesAttempt
                    && !"running".equals(stageStatus)
                    && !"pending".equals(stageStatus)
                    && stageTerminal.isEmpty()
                    && terminalReasonCode.isEmpty()));

    boolean budgetPaused =
        "paused".equals(autoStatus)
            && ExternalBudgetEvaluator.REASON_BUDGET_PAUSED.equals(autoReason)
            && !launchNonEmpty
            && !processAlive;

    boolean hasExplicitNotSentEvidence =
        freshNextStageAfterReconcile
            || budgetPaused
            || (!processAlive
                && !unknownLatestOutcome
                && !liveIdentityConflict
                && nativeSessionId.isEmpty()
                && (rawAutonomyState == null || rawAutonomyState.path("launch").path("pid").asLong(0L) <= 0L)
                && (terminalNotSentConfirmed
                    || (matchedTerminal == null
                        && ("SPAWN_FAILED".equals(autoReason)
                            || "CONFIGURATION".equals(autoReason)
                            || "NOT_SENT_CONFIRMED".equals(autoReason)
                            || "NOT_SENT_CONFIRMED".equals(stageReasonCode)))));

    boolean hasConfirmedTerminalFailure =
        !processAlive
            && (CAT_TERMINAL_FAILED.equals(probeCategory)
                || (!unknownLatestOutcome
                    && ((matchedTerminal != null
                            && !matchedTerminalMissingNative
                            && !terminalEventSuccess
                            && !reviewPatchMismatch
                            && !CAT_NOT_SENT_CONFIRMED.equals(terminalReasonCode))
                        || ("failed".equals(stageStatus)
                            && !stageTerminal.isEmpty()
                            && !CAT_DISPATCHED_NO_TERMINAL.equals(stageReasonCode))
                        || hasAutonomyFailureReason)));

    boolean isIntegrityMismatch =
        "CHUNK_MISSING".equals(autoReason)
            || "DIGEST_MISMATCH".equals(autoReason)
            || "HANDOFF_MISMATCH".equals(autoReason)
            || "CHUNK_MISSING".equals(stageReasonCode)
            || "DIGEST_MISMATCH".equals(stageReasonCode)
            || "HANDOFF_MISMATCH".equals(stageReasonCode);

    boolean isRevisionStopGate =
        "NO_NEW_DIFF".equals(autoReason)
            || "REPEATED_BLOCKER".equals(autoReason)
            || "MAX_REVISIONS_REACHED".equals(autoReason)
            || "REVIEW_ALREADY_DISPATCHED".equals(autoReason)
            || "BUDGET_EXHAUSTED".equals(autoReason);

    if (processAlive) {
      category = CAT_DISPATCHED_NO_TERMINAL;
      hasNativeResult = "UNKNOWN";
      shortReason = stageLabel + "阶段原有调用进程仍在运行，尚未产生终态，禁止重复发起";
      evidenceType = "运行中进程核验";
      recommendedAction = "NONE";
      billingRisk = "LOW_OR_UNKNOWN";
      recoveryHint = "检测到原调用进程仍存活，请等待其自行结束，切勿重复发起。";
    } else if (isIntegrityMismatch) {
      category = CAT_REJECTED;
      hasNativeResult = "UNKNOWN";
      String detailText = sanitizeText(autonomy == null ? "" : autonomy.detail(), 180);
      shortReason =
          !detailText.isEmpty()
              ? detailText
              : ("CHUNK_MISSING".equals(autoReason) || "CHUNK_MISSING".equals(stageReasonCode)
                  ? "检测到分片缺失或覆盖不完整（CHUNK_MISSING），已停止推进，请人工核对"
                  : ("DIGEST_MISMATCH".equals(autoReason) || "DIGEST_MISMATCH".equals(stageReasonCode)
                      ? "检测到补丁或复核摘要不符（DIGEST_MISMATCH），已停止推进，请人工核对"
                      : "检测到交接上下文错配（HANDOFF_MISMATCH），已停止推进，请人工核对"));
      evidenceType = "完整性与交接一致性校验拦截";
      recommendedAction = "NONE";
      billingRisk = "NOT_APPLICABLE";
      recoveryHint = "缺片、摘要不符或交接错配不会自动重试或放行审批，请核对修订版本、差异文件与回执后再处理。";
    } else if (isRevisionStopGate) {
      category = "BUDGET_EXHAUSTED".equals(autoReason) ? CAT_NOT_SENT_CONFIRMED : CAT_REJECTED;
      hasNativeResult = "NO";
      String detailText = sanitizeText(autonomy == null ? "" : autonomy.detail(), 180);
      shortReason =
          !detailText.isEmpty()
              ? detailText
              : switch (autoReason) {
                case "NO_NEW_DIFF" -> "自动修订未产生新差异（NO_NEW_DIFF），已停止重派";
                case "REPEATED_BLOCKER" -> "复核阻断项重复未收敛（REPEATED_BLOCKER），已停止自动修订";
                case "MAX_REVISIONS_REACHED" -> "已达到自动修订轮数上限（MAX_REVISIONS_REACHED），已停止自动重派";
                case "REVIEW_ALREADY_DISPATCHED" -> "当前补丁本轮已发起过复核请求（REVIEW_ALREADY_DISPATCHED），禁止重复发起";
                default -> "本单自动修订用量已达边界上限（BUDGET_EXHAUSTED），已停止自动重派";
              };
      evidenceType = "自动修订止损闸门";
      recommendedAction = "NONE";
      billingRisk = "NOT_APPLICABLE";
      recoveryHint = "已按止损策略停止自动重派并保留历史记录与用量，请人工查看修订谱系与阻断明细后再决定后续处理。";
    } else if (!reviewChangesBlocked && (stageDone || terminalEventSuccess)) {
      category = CAT_TERMINAL_SUCCESS;
      hasNativeResult = "YES";
      shortReason =
          stageDone
              ? stageLabel + "阶段已存在受信任成功结果，可只读补读并收口，无需重新调用模型"
              : "已观测到" + stageLabel + "阶段的受信任原生成功终态，仅需补读收口";
      evidenceType = stageDone ? "受信任阶段清单与产物" : "本地受信任原生终态事件";
      recommendedAction = "RECONCILE_READ_ONLY";
      billingRisk = "NONE";
      recoveryHint = "补读收口不会重新调用模型，已成功阶段保持锁定不进入重试。";
      if (canWriteHub && (manifestLagging || "paused".equals(autoStatus))) {
        allowedActions.add(ACTION_RECONCILE);
      }
    } else if (isQuota) {
      category = CAT_QUOTA_EXHAUSTED;
      hasNativeResult = "NO";
      evidenceType = "额度受限回执";
      recommendedAction = "WAIT_QUOTA_RESET";
      billingRisk = "HIGH_POSSIBLE_REBILL";
      Instant resetInstant = parseFlexibleInstant(quotaResetAt);
      boolean waitingResetWindow = resetInstant != null && Instant.now().isBefore(resetInstant);
      if (neonOnlyRoute) {
        shortReason = stageLabel + "阶段（全 Neon 路线）遇到额度受限已暂停，不会自动更换模型";
        recoveryHint =
            !quotaResetAt.isEmpty()
                ? "已知恢复时间："
                    + quotaResetAt
                    + (waitingResetWindow
                        ? "（尚未到达重置时刻，请等待额度恢复后再手动确认继续；全 Neon 路线绝不擅自换模型）。"
                        : "（已过记录重置时刻；全 Neon 路线将继续沿用原模型，确认后可单阶段重试）。")
                : "全 Neon 路线遇限额将保持暂停，不会自动更换其他模型；请等待额度恢复后再手动确认重试本阶段。";
      } else if (isMixedStageRoute(autonomy == null ? "" : autonomy.route())) {
        shortReason = stageLabel + "阶段（混合执行路线）遇到额度受限已暂停，不会自动更换模型或连发";
        recoveryHint =
            !quotaResetAt.isEmpty()
                ? "已知恢复时间："
                    + quotaResetAt
                    + (waitingResetWindow
                        ? "（尚未到达重置时刻，请等待额度恢复后再由本人显式确认继续；混合执行路线绝不擅自换模型或连发）。"
                        : "（已过记录重置时刻；确认后可沿当前阶段配置单阶段重试）。")
                : "混合执行路线遇限额将保持暂停，不会自动更换其他模型或连发；请等待额度恢复后再由本人显式确认重试本阶段。";
      } else {
        shortReason = stageLabel + "阶段遇到额度受限已暂停（不满足自动切换条件或切换已用尽）";
        recoveryHint =
            !quotaResetAt.isEmpty()
                ? "已知重置时间："
                    + quotaResetAt
                    + (waitingResetWindow
                        ? "（尚未到达重置时刻；其他路线仅在确切 5h 额度回执且配置允许时沿用既有切换，请等待恢复）。"
                        : "（已过记录重置时刻，可由本人确认后单阶段重试）。")
                : "请等待额度恢复并核查配额后再由本人确认重试本阶段。";
      }
      if (canWriteHub && manifestLagging && matchedTerminal != null) {
        allowedActions.add(ACTION_RECONCILE);
      } else if (canRetryAutonomy && !waitingResetWindow) {
        allowedActions.add(ACTION_RETRY_STAGE);
      }
    } else if (isAuth) {
      category = CAT_AUTH_ERROR;
      hasNativeResult = "NO";
      shortReason = stageLabel + "阶段因客户端登录或鉴权异常中断，已暂停";
      evidenceType = "登录/鉴权异常回执";
      recommendedAction = "FIX_AUTH_THEN_RETRY";
      billingRisk = "HIGH_POSSIBLE_REBILL";
      recoveryHint = "请先在本机对应客户端完成重新登录并验证鉴权有效，再由本人确认重试本阶段。";
      if (canWriteHub && manifestLagging && matchedTerminal != null) {
        allowedActions.add(ACTION_RECONCILE);
      } else if (canRetryAutonomy) {
        allowedActions.add(ACTION_RETRY_STAGE);
      }
    } else if (isRejected) {
      category = CAT_REJECTED;
      if (reviewChangesBlocked) {
        hasNativeResult = "YES";
        shortReason = "独立复核明确返回需修改（CHANGES_REQUESTED），不能对同一份补丁直接重试";
        evidenceType = "独立复核退回回执";
        recommendedAction = "NONE";
        billingRisk = "NOT_APPLICABLE";
        recoveryHint = "请查看复核意见、修改代码并登记新补丁后再发起独立复核；本单保留历史记录与用量。";
      } else {
        hasNativeResult = "NO";
        shortReason =
            "DESIGN_READ_DENIED".equals(stageReasonCode) || "DESIGN_READ_DENIED".equals(autoReason)
                ? "设计阶段因只读工具权限被拒未通过（若自动接续 1/1 已用尽则保持暂停）"
                : stageLabel + "阶段请求被权限或策略明确拒绝";
        evidenceType = "权限/策略拒绝回执";
        recommendedAction = "MANUAL_RISK_RETRY";
        billingRisk = "HIGH_POSSIBLE_REBILL";
        recoveryHint = "请核查拒绝原因；保留既有设计拒权一次自动接续记录，如需继续须由本人确认后单阶段重试。";
        if (canWriteHub && manifestLagging && matchedTerminal != null) {
          allowedActions.add(ACTION_RECONCILE);
        } else if (canRetryAutonomy) {
          allowedActions.add(ACTION_RETRY_STAGE);
        }
      }
    } else if (budgetPaused) {
      category = CAT_NOT_SENT_CONFIRMED;
      hasNativeResult = "NO";
      String detailText = sanitizeText(autonomy == null ? "" : autonomy.detail(), 160);
      shortReason =
          detailText.isEmpty()
              ? "本单预算余额不足，已在下发" + stageLabel + "阶段前暂停（未发起新的模型调用）"
              : detailText;
      evidenceType = "下发前预算闸门拦截";
      if (runtime.budgetAllowsStage()) {
        recommendedAction = "MANUAL_RISK_RETRY";
        billingRisk = "HIGH_POSSIBLE_REBILL";
        recoveryHint =
            "本单预算调整后已满足「"
                + stageLabel
                + "」阶段下发条件；沿用 SH-04 本人确认要求，确认后可继续当前阶段（已完成阶段不重跑）。";
        if (canRetryAutonomy) {
          allowedActions.add(ACTION_RETRY_STAGE);
        }
      } else {
        recommendedAction = "NONE";
        billingRisk = "NOT_APPLICABLE";
        recoveryHint =
            "当前剩余额度仍不足以发起「"
                + stageLabel
                + "」阶段，请先在上方预算卡片中明确调整本单软上限或复核预留，随后再由本人确认恢复。";
      }
    } else if (hasExplicitNotSentEvidence) {
      category = CAT_NOT_SENT_CONFIRMED;
      hasNativeResult = "NO";
      shortReason =
          freshNextStageAfterReconcile
              ? "上一阶段已补读原生结果并收口；当前" + stageLabel + "阶段尚未发起任何调用"
              : "CONFIGURATION".equals(autoReason)
                  ? "调度前置配置校验未通过，请求尚未发送即被阻断"
                  : "有明确证据表明请求在启动客户端前被阻断（未发起外部模型调用）";
      evidenceType = freshNextStageAfterReconcile ? "收口后待启动阶段" : "发包前阻断记录";
      recommendedAction = "MANUAL_RISK_RETRY";
      billingRisk = "LOW_OR_UNKNOWN";
      recoveryHint =
          freshNextStageAfterReconcile
              ? "已确认上一阶段产物与用量完整保留；确认后可继续发起" + stageLabel + "阶段。"
              : "请先核对本机配置与可执行文件；确认无误后可针对本阶段发起重试。";
      if (canRetryAutonomy && !"CONFIGURATION".equals(autoReason)) {
        allowedActions.add(ACTION_RETRY_STAGE);
      }
    } else if (hasConfirmedTerminalFailure) {
      category = CAT_TERMINAL_FAILED;
      hasNativeResult = "NO";
      String detailReason =
          sanitizeText(
              firstNonBlank(
                  manifestStage == null ? "" : manifestStage.path("reason").asText(""),
                  autonomy == null ? "" : autonomy.detail()),
              120);
      shortReason =
          detailReason.isEmpty()
              ? stageLabel + "阶段已收到失败终态，未产出有效结果"
              : stageLabel + "阶段失败终态：" + detailReason;
      evidenceType = matchedTerminal != null ? "本地受信任失败终态回执" : "阶段失败记录";
      recommendedAction = "MANUAL_RISK_RETRY";
      billingRisk = "HIGH_POSSIBLE_REBILL";
      recoveryHint = "仅可对当前单个失败阶段发起风险重试，已成功阶段不会重跑。";
      if (canWriteHub && manifestLagging && matchedTerminal != null && !matchedTerminalMissingNative) {
        allowedActions.add(ACTION_RECONCILE);
      } else if (canRetryAutonomy) {
        allowedActions.add(ACTION_RETRY_STAGE);
      }
    } else {
      // 保守兜底：断线、进程异常退出、缺终态或旧记录缺字段一律归入 DISPATCHED_NO_TERMINAL，绝不当未发送。
      category = CAT_DISPATCHED_NO_TERMINAL;
      hasNativeResult = "UNKNOWN";
      probeRequiredBeforeRetry = true;
      if (probeMatchesAttempt) {
        shortReason =
            stageLabel + "阶段已只读回查原会话，仍未见有效终态（断线或进程退出不等于未调用）";
        evidenceType = "已回查原会话（仍缺终态）";
        recommendedAction = "MANUAL_RISK_RETRY";
        billingRisk = "HIGH_POSSIBLE_REBILL";
        recoveryHint =
            !probeHint.isEmpty()
                ? probeHint
                : "原调用可能已在供应商侧执行或计费；确认风险后方可仅重试当前阶段。";
        if (canWriteHub) {
          allowedActions.add(ACTION_PROBE);
          if (canRetryAutonomy) {
            allowedActions.add(ACTION_RETRY_STAGE);
          }
        }
      } else {
        shortReason =
            stageLabel + "阶段已发起但未见终态（断线、进程退出或证据不足不等于未调用），已保持暂停";
        evidenceType = launchNonEmpty ? "未闭环调度发起记录" : "证据不足 / 缺失终态回执";
        recommendedAction = "PROBE_NATIVE_SESSION";
        billingRisk = "LOW_OR_UNKNOWN";
        recoveryHint = "请先执行“回查原会话”（只读、不重新调用模型），核实是否有原生结果后再决定是否重试。";
        if (canWriteHub) {
          allowedActions.add(ACTION_PROBE);
        }
      }
    }

    if (retryAlreadySubmitted && !runtime.readOnlyProject()) {
      allowedActions = List.of();
      recommendedAction = "NONE";
      recoveryHint = "已提交针对当前阶段的重试请求，等待 Hub 调度器核验接单，请勿重复提交。";
    }

    // 只读历史项目硬拦截：不可写、不可补读改写、不可重派。
    if (runtime.readOnlyProject()) {
      allowedActions = List.of();
      recommendedAction = "NONE";
      billingRisk = "NOT_APPLICABLE";
      recoveryHint = "当前为只读历史项目，不可写入、不可收口、不可重派；仅展示脱敏恢复诊断。";
    }

    return new ExternalHubModels.RecoveryView(
        true,
        true,
        false,
        runtime.readOnlyProject(),
        neonOnlyRoute,
        processAlive,
        stage,
        attemptNo,
        attemptId,
        category,
        categoryLabel(category),
        hasNativeResult,
        shortReason,
        new ExternalHubModels.RecoveryEvidence(
            evidenceType,
            safeLocation,
            nativeSessionRef,
            attemptIdRef,
            probeMatchesAttempt,
            probeCheckedAt),
        recommendedAction,
        recommendedActionLabel(recommendedAction),
        billingRisk,
        billingRiskLabel(billingRisk),
        billingNotice(billingRisk),
        recoveryHint,
        CAT_QUOTA_EXHAUSTED.equals(category) ? quotaResetAt : "",
        probeRequiredBeforeRetry,
        probeMatchesAttempt,
        pauseId,
        List.copyOf(allowedActions));
  }

  private static String resolveTargetStage(
      JsonNode manifest,
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      List<ExternalHubModels.StageView> stages) {
    if (rawAutonomyState != null) {
      String launchStage = safe(rawAutonomyState.path("launch").path("stage").asText(""));
      if (STAGES.contains(launchStage)) {
        return launchStage;
      }
    }
    if (autonomy != null
        && autonomy.present()
        && STAGES.contains(safe(autonomy.currentStage()))) {
      return safe(autonomy.currentStage());
    }
    if (stages != null) {
      for (ExternalHubModels.StageView sv : stages) {
        String st = safe(sv.status()).toLowerCase();
        if ("interrupted".equals(st)
            || "failed".equals(st)
            || "error".equals(st)
            || "changes-requested".equals(st)
            || "changes_requested".equals(st)
            || "running".equals(st)) {
          if (STAGES.contains(sv.stage())) {
            return sv.stage();
          }
        }
      }
    }
    if (manifest != null) {
      String cur = safe(manifest.path("currentStage").asText(""));
      if (STAGES.contains(cur)) {
        return cur;
      }
      for (String s : STAGES) {
        if (!"done".equalsIgnoreCase(manifest.path("stages").path(s).path("status").asText(""))) {
          return s;
        }
      }
    }
    return "design";
  }

  private static ExternalHubModels.StageView findStageView(
      List<ExternalHubModels.StageView> stages, String stage) {
    if (stages == null) {
      return null;
    }
    for (ExternalHubModels.StageView sv : stages) {
      if (stage.equals(sv.stage())) {
        return sv;
      }
    }
    return null;
  }

  private static ExternalHubModels.EventView findLatestLiveClientTerminal(
      List<ExternalHubModels.EventView> events, String stage, String attemptId) {
    if (events == null || events.isEmpty() || attemptId == null || attemptId.isEmpty()) {
      return null;
    }
    ExternalHubModels.EventView best = null;
    for (ExternalHubModels.EventView ev : events) {
      if (ev == null) {
        continue;
      }
      if (!"live".equals(ev.provenance())) {
        continue;
      }
      if (!"terminal".equals(ev.type()) && !"review".equals(ev.type())) {
        continue;
      }
      if (!stage.equals(ev.stage())) {
        continue;
      }
      String src = safe(ev.source());
      if ("hub-autonomy".equals(src)
          || "codex-dispatch".equals(src)
          || src.startsWith("review-part|")) {
        continue;
      }
      if (!attemptId.equals(safe(ev.attemptId()))) {
        continue;
      }
      if (CAT_DISPATCHED_NO_TERMINAL.equalsIgnoreCase(safe(ev.reasonCode()))) {
        continue;
      }
      if (best == null || safe(ev.time()).compareTo(safe(best.time())) >= 0) {
        best = ev;
      }
    }
    return best;
  }

  private static boolean isReviewFailureText(String title, String body) {
    return REVIEW_FAILURE_RE.matcher(safe(title)).find()
        || REVIEW_FAILURE_RE.matcher(safe(body)).find();
  }

  private static boolean isReviewPatchMismatch(String body, String currentPatchSha) {
    String expected = safe(currentPatchSha);
    if (expected.isEmpty()) {
      return false;
    }
    String text = safe(body);
    if (text.isEmpty() || !SHA256_RE.matcher(text).find()) {
      return false;
    }
    return !text.toLowerCase().contains(expected.toLowerCase());
  }

  private static boolean isSuccessfulTerminalEvent(
      ExternalHubModels.EventView ev, String currentPatchSha) {
    if (ev == null) {
      return false;
    }
    if (!safe(ev.reasonCode()).isEmpty()) {
      return false;
    }
    String title = safe(ev.title());
    String body = safe(ev.body());
    if ("review".equals(ev.type())
        || "review".equals(ev.stage())
        || "全量分片复核终态".equals(title)) {
      if (isReviewFailureText(title, body) || isReviewPatchMismatch(body, currentPatchSha)) {
        return false;
      }
      return REVIEW_PASS_WORD_RE.matcher(title).find()
          || REVIEW_PASS_LINE_RE.matcher(body).find()
          || ("全量分片复核终态".equals(title) && REVIEW_PASS_WORD_RE.matcher(body).find());
    }
    return title.startsWith("阶段完成：");
  }

  private static String validDecisionState(List<ExternalHubModels.DecisionView> decisions) {
    if (decisions == null) {
      return "";
    }
    String out = "";
    for (ExternalHubModels.DecisionView d : decisions) {
      if (d != null && d.valid()) {
        if ("approve".equals(d.decision())) {
          out = "approved";
        } else if ("reject".equals(d.decision())) {
          out = "rejected";
        }
      }
    }
    return out;
  }

  private static String stageLabel(String stage) {
    return switch (safe(stage)) {
      case "design" -> "设计";
      case "develop" -> "开发";
      case "review" -> "复核";
      default -> safe(stage);
    };
  }

  private static String categoryLabel(String category) {
    return switch (safe(category)) {
      case CAT_TERMINAL_SUCCESS -> "已有原生成功终态";
      case CAT_TERMINAL_FAILED -> "明确失败终态";
      case CAT_REJECTED -> "明确拒绝";
      case CAT_AUTH_ERROR -> "登录或鉴权异常";
      case CAT_QUOTA_EXHAUSTED -> "额度受限";
      case CAT_NOT_SENT_CONFIRMED -> "已证实未发送";
      default -> "已发起未见终态（断线/退出/缺证据）";
    };
  }

  private static String recommendedActionLabel(String action) {
    return switch (safe(action)) {
      case "RECONCILE_READ_ONLY" -> "补读原生结果并收口（不重新调用模型）";
      case "PROBE_NATIVE_SESSION" -> "先只读回查原会话（不重新调用模型）";
      case "WAIT_QUOTA_RESET" -> "暂停等待额度恢复";
      case "FIX_AUTH_THEN_RETRY" -> "重新登录后再单阶段重试";
      case "MANUAL_RISK_RETRY" -> "核查并确认计费风险后单阶段重试";
      default -> "保持暂停 / 无需恢复操作";
    };
  }

  private static String billingRiskLabel(String risk) {
    return switch (safe(risk)) {
      case "NONE" -> "无额外消耗";
      case "LOW_OR_UNKNOWN" -> "暂不重发，须先核查";
      case "HIGH_POSSIBLE_REBILL" -> "可能再次消耗额度";
      default -> "不可操作 / 无计费动作";
    };
  }

  private static String billingNotice(String risk) {
    return switch (safe(risk)) {
      case "NONE" -> "只读回查或补读收口不会重新调用模型，不产生新的模型请求。";
      case "LOW_OR_UNKNOWN" -> "断线、进程退出或证据不足不等于未调用，系统无法保证供应商侧未计费。";
      case "HIGH_POSSIBLE_REBILL" -> "单阶段重试会发起新的模型调用，可能再次消耗额度；系统无法提供供应商侧不重复计费的保证。";
      default -> "当前状态不允许或无需发起新的模型调用。";
    };
  }

  private static String shortId(String s, int n) {
    String v = safe(s);
    return v.length() <= n ? v : v.substring(0, n);
  }

  private static String shortId(String s) {
    return shortId(s, 12);
  }

  private static String firstNonBlank(String... values) {
    if (values == null) {
      return "";
    }
    for (String v : values) {
      if (v != null && !v.isBlank()) {
        return v.trim();
      }
    }
    return "";
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }
}
