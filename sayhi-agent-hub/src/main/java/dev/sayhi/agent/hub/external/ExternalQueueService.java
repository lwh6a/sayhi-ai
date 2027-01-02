package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 长任务顺序队列调度与只读视图服务（SH-03）。
 *
 * <p>核心边界：
 * <ul>
 *   <li>默认关闭，仅显式开启或单次明确领取时工作；草稿/浏览/刷新/重启绝不触发模型调用；</li>
 *   <li>仅在配置的主项目和已授权仓库领取，历史项目严禁执行；</li>
 *   <li>每个仓库默认最多一个活跃写任务，绝不与已有单工单争抢同一仓库，也不让受阻项堵住其他独立候选；</li>
 *   <li>依赖上单合入时必须核对实际合入证据与匹配基线，A 待审批或仅同意不足以放行，绝不猜测或偷偷改基线；</li>
 *   <li>预算在真实发起前强制检查，未支持的精确费用限制一律明示并阻断（fail-closed）；</li>
 *   <li>先持久化 CLAIMING 关联再写入既有 autonomy/requests；重启对已确认请求只回查，无法确认时停在 NEEDS_RECONCILE。</li>
 * </ul>
 */
@Service
public class ExternalQueueService {

  private static final Logger LOG = LoggerFactory.getLogger(ExternalQueueService.class);
  private static final Pattern HEX_SHA = Pattern.compile("^[a-f0-9]{40,64}$");
  private static final Pattern HEX_PREFIX = Pattern.compile("^[a-f0-9]{7,64}$");
  private static final Pattern UUID_RE =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
  private static final Pattern SECRET_RE =
      Pattern.compile(
          "sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{12,}|\\b(?:gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{16,})"
              + "|\\bxox[baprs]-[A-Za-z0-9-]{16,}|\\bBearer\\s+[A-Za-z0-9._~+/=-]{12,}"
              + "|-----BEGIN [A-Z ]*PRIVATE KEY-----",
          Pattern.CASE_INSENSITIVE);
  private static final long GIT_TIMEOUT_SECONDS = 5L;

  private final ObjectMapper mapper;
  private final ExternalHubService hubService;
  private final ExternalAutonomyService autonomyService;
  private final ExternalQueueStore store;
  private final boolean configQueueEnabled;
  private final boolean allowedReposConfigured;
  private final Map<String, Path> configuredAllowedRepos;
  private final long maxProjectTokens;

  public ExternalQueueService(
      ObjectMapper mapper,
      ExternalHubService hubService,
      ExternalAutonomyService autonomyService,
      boolean configQueueEnabled,
      String allowedReposConfig,
      long maxProjectTokens) {
    this.mapper = mapper;
    this.hubService = hubService;
    this.autonomyService = autonomyService;
    Path root = hubService != null ? hubService.root() : null;
    this.store = new ExternalQueueStore(root, mapper);
    this.configQueueEnabled = configQueueEnabled;
    this.allowedReposConfigured =
        allowedReposConfig != null && !allowedReposConfig.replace(",", "").isBlank();
    this.configuredAllowedRepos = parseAllowedRepos(allowedReposConfig);
    this.maxProjectTokens = Math.max(0L, maxProjectTokens);
  }

  @Autowired
  public ExternalQueueService(
      ObjectMapper mapper,
      ExternalHubService hubService,
      ExternalAutonomyService autonomyService,
      @Value("${sayhi.hub.queue.enabled:false}") boolean configQueueEnabled,
      @Value("${sayhi.hub.queue.allowed-repos:}") String allowedReposConfig,
      @Value("${sayhi.hub.queue.max-project-tokens:0}") long maxProjectTokens,
      @Value("${sayhi.hub.mode:off}") String ignoredMode) {
    this(
        mapper,
        hubService,
        autonomyService,
        configQueueEnabled,
        allowedReposConfig,
        maxProjectTokens);
  }

  private static Map<String, Path> parseAllowedRepos(String raw) {
    if (raw == null || raw.isBlank()) {
      return Map.of();
    }
    Map<String, Path> out = new LinkedHashMap<>();
    for (String entry : raw.split(",")) {
      String part = entry == null ? "" : entry.trim();
      if (part.isEmpty()) continue;
      String alias = "";
      String pathStr = part;
      int eq = part.indexOf('=');
      if (eq > 0 && eq < part.length() - 1) {
        alias = part.substring(0, eq).trim();
        pathStr = part.substring(eq + 1).trim();
      }
      try {
        Path p = Paths.get(pathStr);
        if (!p.isAbsolute()) continue;
        Path real = p.toRealPath();
        if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) continue;
        out.put(real.toString(), real);
        if (!alias.isEmpty() && ExternalQueueStore.isValidId(alias)) {
          out.put(alias, real);
        }
      } catch (Exception ignored) {
        // 不可解析仓库直接忽略，绝不放宽白名单
      }
    }
    return Map.copyOf(out);
  }

  // ---------- 定时接力调度 ----------

  @Scheduled(fixedDelayString = "${sayhi.hub.autonomy.poll-ms:2000}", initialDelay = 1500)
  public void tick() {
    if (!store.isAvailable() || hubService == null || !hubService.isEnabled()) {
      return;
    }
    if (autonomyService == null || !autonomyService.isEnabled()) {
      return;
    }
    String allowedProject = autonomyService.allowedProject();
    if (!ExternalQueueStore.isValidId(allowedProject)) {
      return;
    }
    autonomyService.withSchedulerLock(
        () -> {
          reconcileAndClaimProject(allowedProject);
          return null;
        });
  }

  private void consumeClaimOnce(
      ExternalQueueModels.QueueControlState control, boolean effectiveEnabled, String now)
      throws IOException {
    if (!control.claimOncePending()) {
      return;
    }
    store.saveControlState(
        new ExternalQueueModels.QueueControlState(
            ExternalQueueModels.SCHEMA_VERSION,
            control.projectId(),
            effectiveEnabled,
            control.paused(),
            control.pausedAt(),
            control.pausedReason(),
            false,
            "",
            control.revision() + 1L,
            now));
  }

  /**
   * 对指定项目执行一次“恢复回查 + 条件重评 + 至多领取 1 项”（在项目队列锁内占位，锁外写入既有请求渠道）。
   * 仅作用于受允许的主项目；未显式开启或已暂停时只做只读同步/恢复，绝不领取新任务。
   */
  public Optional<ExternalQueueModels.QueueTaskRecord> reconcileAndClaimProject(String projectId) {
    if (!store.isAvailable() || !ExternalQueueStore.isValidId(projectId)) {
      return Optional.empty();
    }
    Optional<JsonNode> projectJsonOpt = hubService.readProjectRecord(projectId);
    if (projectJsonOpt.isEmpty()) {
      return Optional.empty();
    }
    JsonNode projectJson = projectJsonOpt.get();
    boolean historical = isHistoricalProject(projectId, projectJson);

    // 在项目级协作锁内严格按 WAL 顺序执行：
    // 阶段 A 写前持久化 CLAIMING → 阶段 B 写入既有 manifest + autonomy/requests → 阶段 C 核实回执转 RUNNING（未确认则停在 NEEDS_RECONCILE）。
    // 整个过程只涉及毫秒级本地 JSON 原子写盘，不执行模型或子进程，既防多实例/撤回/暂停竞态又保证崩溃可恢复。
    return store.tryWithProjectLock(
        projectId,
        () -> {
          ExternalQueueModels.QueueControlState control = store.readControlState(projectId);
          boolean effectiveEnabled =
              control.revision() > 0L ? control.enabled() : configQueueEnabled;
          List<ExternalQueueModels.QueueTaskRecord> tasks = store.listTasks(projectId);
          if (tasks.isEmpty()) {
            consumeClaimOnce(control, effectiveEnabled, Instant.now().toString());
            return null;
          }
          Map<String, ExternalQueueModels.QueueTaskRecord> byId = new LinkedHashMap<>();
          for (ExternalQueueModels.QueueTaskRecord t : tasks) {
            byId.put(t.taskId(), t);
          }

          // 1) 同步已确认执行任务与恢复未确认的 CLAIMING 任务（无超时猜测、绝不重跑收费步骤）
          for (String tid : List.copyOf(byId.keySet())) {
            ExternalQueueModels.QueueTaskRecord cur = byId.get(tid);
            ExternalQueueModels.QueueTaskRecord synced =
                syncOrRecoverTask(projectId, cur, projectJson, historical);
            if (!synced.equals(cur)) {
              store.saveTask(synced);
              byId.put(tid, synced);
            }
          }

          // 历史项目或非受信主项目：显式把 QUEUED 标为 BLOCKED，绝不领取
          if (historical || !isExecutableProject(projectId, projectJson)) {
            for (String tid : List.copyOf(byId.keySet())) {
              ExternalQueueModels.QueueTaskRecord cur = byId.get(tid);
              if (ExternalQueueModels.STATUS_QUEUED.equals(cur.status())
                  || ExternalQueueModels.STATUS_BLOCKED.equals(cur.status())) {
                ExternalQueueModels.QueueTaskRecord blocked =
                    markBlocked(
                        cur,
                        "HISTORICAL_PROJECT",
                        "历史项目或非主授权项目禁止执行队列任务",
                        false,
                        "");
                if (!blocked.equals(cur)) {
                  store.saveTask(blocked);
                  byId.put(tid, blocked);
                }
              }
            }
            consumeClaimOnce(control, effectiveEnabled, Instant.now().toString());
            return null;
          }

          boolean canClaimNow =
              !control.paused() && (effectiveEnabled || control.claimOncePending());

          // 2) 评估每个 QUEUED / BLOCKED 项的前置条件（权限、仓库、依赖合入证据、基线、预算）
          Set<String> busyRepos = collectBusyRepos(projectId, projectJson, byId.values());
          List<EvaluatedCandidate> readyCandidates = new ArrayList<>();
          Long cachedProjectTokens = null;

          for (String tid : List.copyOf(byId.keySet())) {
            ExternalQueueModels.QueueTaskRecord cur = byId.get(tid);
            if (!ExternalQueueModels.STATUS_QUEUED.equals(cur.status())
                && !ExternalQueueModels.STATUS_BLOCKED.equals(cur.status())) {
              continue;
            }
            if (maxProjectTokens > 0 && cachedProjectTokens == null) {
              cachedProjectTokens = observeProjectTokens(projectId);
            }
            EligibilityCheck check =
                evaluateTaskEligibility(
                    projectId, cur, projectJson, byId, cachedProjectTokens);
            if (!check.eligible()) {
              ExternalQueueModels.QueueTaskRecord blocked =
                  markBlocked(
                      cur,
                      check.blockCode(),
                      check.blockReason(),
                      check.needsUserAction(),
                      check.userActionHint());
              if (!blocked.equals(cur)) {
                store.saveTask(blocked);
                byId.put(tid, blocked);
              }
              continue;
            }
            // 前置条件已全部满足：从 BLOCKED 恢复为 QUEUED
            ExternalQueueModels.QueueTaskRecord ready = cur;
            if (ExternalQueueModels.STATUS_BLOCKED.equals(cur.status())
                || !safe(cur.blockCode()).isEmpty()) {
              ready = clearBlockedToQueued(cur);
              store.saveTask(ready);
              byId.put(tid, ready);
            }
            if (!busyRepos.contains(check.repoCanonicalKey())) {
              readyCandidates.add(
                  new EvaluatedCandidate(ready, check.repoCanonicalKey(), check.headCommit()));
            }
          }

          if (!canClaimNow || readyCandidates.isEmpty()) {
            consumeClaimOnce(control, effectiveEnabled, Instant.now().toString());
            return null;
          }

          // 3) 防队头阻塞 + 确定性排序：优先级（high > normal > low）→ 入队时间 FIFO → taskId
          readyCandidates.sort(
              Comparator.comparingInt(
                      (EvaluatedCandidate c) -> priorityRank(c.task().priority()))
                  .thenComparing(c -> safe(c.task().enqueuedAt()))
                  .thenComparing(c -> safe(c.task().createdAt()))
                  .thenComparing(c -> c.task().taskId()));

          EvaluatedCandidate winner = readyCandidates.get(0);
          ExternalQueueModels.QueueTaskRecord target = winner.task();
          int nextAttemptSeq = target.attemptSeq() + 1;
          String runId =
              safe(target.runId()).isEmpty()
                  ? deterministicRunId(projectId, target.taskId(), nextAttemptSeq)
                  : target.runId();
          String requestId =
              "queue:" + projectId + ":" + target.taskId() + ":" + nextAttemptSeq;
          String claimToken = UUID.randomUUID().toString();
          String now = Instant.now().toString();

          // 阶段 A：先持久化 CLAIMING 领取关联（早于写入既有渠道，崩溃后可精准核对）
          ExternalQueueModels.QueueTaskRecord claiming =
              new ExternalQueueModels.QueueTaskRecord(
                  ExternalQueueModels.SCHEMA_VERSION,
                  target.taskId(),
                  target.submitKey(),
                  target.projectId(),
                  target.repoKey(),
                  target.title(),
                  target.goal(),
                  target.scope(),
                  target.dependsOn(),
                  target.priority(),
                  target.deliverables(),
                  target.budget(),
                  target.baseVersion(),
                  target.specHash(),
                  ExternalQueueModels.STATUS_CLAIMING,
                  "",
                  "",
                  false,
                  "",
                  target.enqueuedAt(),
                  claimToken,
                  requestId,
                  runId,
                  now,
                  "",
                  false,
                  winner.headCommit(),
                  target.mergeEvidence(),
                  nextAttemptSeq,
                  target.createdAt(),
                  now,
                  "",
                  "",
                  target.revision() + 1L);
          store.saveTask(claiming);

          // 若由单次明确领取触发，锁内立即消费令牌，避免重复领取多单
          consumeClaimOnce(control, effectiveEnabled, now);

          // 阶段 B：交由既有持久化渠道（标准 manifest + autonomy/requests/<P>/<R>.json）
          boolean dispatched = false;
          String dispatchError = "";
          try {
            dispatchToExistingAutonomyChannel(claiming);
            dispatched = true;
          } catch (Exception e) {
            dispatchError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.warn(
                "Queue dispatch uncertain for project={} task={} run={} ({})",
                projectId,
                claiming.taskId(),
                claiming.runId(),
                dispatchError);
          }

          // 阶段 C：确认回执并推进 RUNNING；若无法确认则停在 NEEDS_RECONCILE，绝不回滚重跑
          String doneTime = Instant.now().toString();
          ExternalQueueModels.QueueTaskRecord updated;
          if (dispatched && verifyDispatchedReceiptOnDisk(projectId, runId, requestId)) {
            updated =
                new ExternalQueueModels.QueueTaskRecord(
                    ExternalQueueModels.SCHEMA_VERSION,
                    claiming.taskId(),
                    claiming.submitKey(),
                    claiming.projectId(),
                    claiming.repoKey(),
                    claiming.title(),
                    claiming.goal(),
                    claiming.scope(),
                    claiming.dependsOn(),
                    claiming.priority(),
                    claiming.deliverables(),
                    claiming.budget(),
                    claiming.baseVersion(),
                    claiming.specHash(),
                    ExternalQueueModels.STATUS_RUNNING,
                    "",
                    "",
                    false,
                    "",
                    claiming.enqueuedAt(),
                    claiming.claimToken(),
                    claiming.requestId(),
                    claiming.runId(),
                    claiming.claimedAt(),
                    doneTime,
                    true,
                    claiming.baseCommitAtClaim(),
                    claiming.mergeEvidence(),
                    claiming.attemptSeq(),
                    claiming.createdAt(),
                    doneTime,
                    "",
                    "",
                    claiming.revision() + 1L);
          } else {
            updated =
                markNeedsReconcile(
                    claiming,
                    "DISPATCH_UNCONFIRMED",
                    "领取占位后未能确认下游已完整受理（"
                        + (dispatchError.isBlank() ? "回执核验未通过" : dispatchError)
                        + "）；已停在待人工核对，绝不超时猜测或重跑收费步骤。");
          }
          store.saveTask(updated);
          return updated;
        });
  }

  // ---------- 严格只读队列视图（绝不写盘、绝不触发执行、绝不越权） ----------

  public ExternalQueueModels.QueueView queueView(String filterProjectId) {
    hubService.requireQueueProjectAccess(filterProjectId);
    String filterPid = filterProjectId == null ? "" : filterProjectId.trim();
    List<ExternalHubModels.ProjectView> authorizedProjects = hubService.listProjects();
    List<ExternalHubModels.ProjectView> targets = new ArrayList<>();
    for (ExternalHubModels.ProjectView p : authorizedProjects) {
      if (filterPid.isEmpty() || filterPid.equals(p.projectId())) {
        targets.add(p);
      }
    }

    List<ExternalQueueModels.QueueProjectStateView> projectStates = new ArrayList<>();
    List<ExternalQueueModels.QueueItemView> items = new ArrayList<>();
    int draftCount = 0;
    int queuedCount = 0;
    int runningCount = 0;
    int blockedCount = 0;
    int needsUserCount = 0;
    int completedCount = 0;
    int withdrawnCount = 0;

    for (ExternalHubModels.ProjectView proj : targets) {
      String pid = proj.projectId();
      if (!hubService.isAllowedProject(pid)) {
        continue;
      }
      Optional<JsonNode> projectJsonOpt = hubService.readProjectRecord(pid);
      JsonNode projectJson = projectJsonOpt.orElse(null);
      boolean primary = isPrimaryProject(pid);
      boolean historical = isHistoricalProject(pid, projectJson);
      boolean executable = !historical && isExecutableProject(pid, projectJson);
      ExternalQueueModels.QueueControlState ctrl = store.readControlState(pid);
      boolean effectiveEnabled =
          executable && (ctrl.revision() > 0L ? ctrl.enabled() : configQueueEnabled);

      String projectStatusLabel;
      if (historical || !executable) {
        projectStatusLabel = "历史/只读项目（禁止执行队列）";
      } else if (autonomyService == null || !autonomyService.isEnabled()) {
        projectStatusLabel = "自主调度未启用（队列只读）";
      } else if (ctrl.paused()) {
        projectStatusLabel = "已暂停领取新任务";
      } else if (effectiveEnabled) {
        projectStatusLabel = "队列已开启（顺序领取中）";
      } else if (ctrl.claimOncePending()) {
        projectStatusLabel = "已请求单次领取下一条";
      } else {
        projectStatusLabel = "队列默认关闭（未开启自动领取）";
      }

      List<ExternalQueueModels.QueueTaskRecord> rawTasks = store.listTasks(pid);
      if (!rawTasks.isEmpty() || primary || ctrl.enabled() || ctrl.paused()) {
        projectStates.add(
            new ExternalQueueModels.QueueProjectStateView(
                pid,
                safe(proj.name()).isEmpty() ? pid : proj.name(),
                primary,
                historical,
                executable,
                effectiveEnabled,
                ctrl.paused(),
                safe(ctrl.pausedReason()),
                ctrl.claimOncePending(),
                projectStatusLabel,
                safe(ctrl.updatedAt())));
      }
      if (rawTasks.isEmpty()) {
        continue;
      }

      Map<String, ExternalQueueModels.QueueTaskRecord> effectiveMap = new LinkedHashMap<>();
      for (ExternalQueueModels.QueueTaskRecord raw : rawTasks) {
        effectiveMap.put(
            raw.taskId(), syncOrRecoverTask(pid, raw, projectJson, historical));
      }

      Long cachedProjectTokens = null;
      for (ExternalQueueModels.QueueTaskRecord task : effectiveMap.values()) {
        ExternalQueueModels.QueueTaskRecord evaluated = task;
        List<ExternalQueueModels.QueueDependencyView> depViews =
            buildDependencyViews(pid, task, projectJson, effectiveMap);
        if (ExternalQueueModels.STATUS_QUEUED.equals(task.status())
            || ExternalQueueModels.STATUS_BLOCKED.equals(task.status())) {
          if (historical || !executable) {
            evaluated =
                markBlocked(
                    task, "HISTORICAL_PROJECT", "历史项目禁止执行队列任务", false, "");
          } else {
            if (maxProjectTokens > 0 && cachedProjectTokens == null) {
              cachedProjectTokens = observeProjectTokens(pid);
            }
            EligibilityCheck check =
                evaluateTaskEligibility(pid, task, projectJson, effectiveMap, cachedProjectTokens);
            if (!check.eligible()) {
              evaluated =
                  markBlocked(
                      task,
                      check.blockCode(),
                      check.blockReason(),
                      check.needsUserAction(),
                      check.userActionHint());
            } else if (ExternalQueueModels.STATUS_BLOCKED.equals(task.status())) {
              evaluated = clearBlockedToQueued(task);
            }
          }
        }

        ExternalQueueModels.QueueItemView view =
            toItemView(proj, historical, evaluated, depViews, projectJson);
        items.add(view);
        switch (view.status()) {
          case ExternalQueueModels.STATUS_DRAFT -> draftCount += 1;
          case ExternalQueueModels.STATUS_QUEUED -> queuedCount += 1;
          case ExternalQueueModels.STATUS_CLAIMING, ExternalQueueModels.STATUS_RUNNING ->
              runningCount += 1;
          case ExternalQueueModels.STATUS_BLOCKED, ExternalQueueModels.STATUS_BUDGET_PAUSED -> blockedCount += 1;
          case ExternalQueueModels.STATUS_COMPLETED, ExternalQueueModels.STATUS_APPROVED ->
              completedCount += 1;
          case ExternalQueueModels.STATUS_WITHDRAWN -> withdrawnCount += 1;
          default -> {}
        }
        if (view.needsUserAction()) {
          needsUserCount += 1;
        }
      }
    }

    items.sort(
        Comparator.comparingInt((ExternalQueueModels.QueueItemView it) -> displayRank(it.status()))
            .thenComparingInt(it -> priorityRank(it.priority()))
            .thenComparing(it -> safe(it.enqueuedAt()))
            .thenComparing(ExternalQueueModels.QueueItemView::taskId));

    ExternalQueueModels.QueueCounts counts =
        new ExternalQueueModels.QueueCounts(
            draftCount,
            queuedCount,
            runningCount,
            blockedCount,
            needsUserCount,
            completedCount,
            withdrawnCount,
            items.size());

    return new ExternalQueueModels.QueueView(
        Instant.now().toString(),
        hubService.primaryProjectId(),
        autonomyService != null && autonomyService.isEnabled(),
        projectStates,
        counts,
        items);
  }

  // ---------- 状态回查与崩溃恢复（绝不超时猜测重试） ----------

  private ExternalQueueModels.QueueTaskRecord syncOrRecoverTask(
      String projectId,
      ExternalQueueModels.QueueTaskRecord task,
      JsonNode projectJson,
      boolean historical) {
    String status = safe(task.status());
    if (ExternalQueueModels.STATUS_DRAFT.equals(status)
        || ExternalQueueModels.STATUS_WITHDRAWN.equals(status)) {
      return task; // 草稿与已撤回项绝不自动激活或改变
    }

    // 1) 未确认的 CLAIMING 崩溃恢复：仅回查磁盘既有回执，绝不超时重跑
    if (ExternalQueueModels.STATUS_CLAIMING.equals(status) && !task.dispatchConfirmed()) {
      String rid = safe(task.runId());
      if (!rid.isEmpty() && verifyDispatchedReceiptOnDisk(projectId, rid, task.requestId())) {
        ExternalQueueModels.QueueTaskRecord confirmed =
            new ExternalQueueModels.QueueTaskRecord(
                ExternalQueueModels.SCHEMA_VERSION,
                task.taskId(),
                task.submitKey(),
                task.projectId(),
                task.repoKey(),
                task.title(),
                task.goal(),
                task.scope(),
                task.dependsOn(),
                task.priority(),
                task.deliverables(),
                task.budget(),
                task.baseVersion(),
                task.specHash(),
                ExternalQueueModels.STATUS_RUNNING,
                "",
                "",
                false,
                "",
                task.enqueuedAt(),
                task.claimToken(),
                task.requestId(),
                task.runId(),
                task.claimedAt(),
                safe(task.dispatchedAt()).isEmpty() ? Instant.now().toString() : task.dispatchedAt(),
                true,
                task.baseCommitAtClaim(),
                task.mergeEvidence(),
                task.attemptSeq(),
                task.createdAt(),
                Instant.now().toString(),
                "",
                "",
                task.revision() + 1L);
        return syncConfirmedRunStatus(projectId, confirmed, projectJson);
      }
      return markNeedsReconcile(
          task,
          "CLAIM_INTERRUPTED",
          "上次领取占位后进程中断，无法确认下游是否已收到请求（run="
              + shortId(task.runId())
              + "）；已停在人工核对，不会自动重跑收费步骤。");
    }

    // 2) 已确认派发过的任务：只回查原工单、审批与合入证据
    if (task.dispatchConfirmed()
        && !safe(task.runId()).isEmpty()
        && (ExternalQueueModels.STATUS_RUNNING.equals(status)
            || ExternalQueueModels.STATUS_AWAITING_APPROVAL.equals(status)
            || ExternalQueueModels.STATUS_APPROVED.equals(status)
            || ExternalQueueModels.STATUS_COMPLETED.equals(status)
            || ExternalQueueModels.STATUS_FAILED.equals(status)
            || ExternalQueueModels.STATUS_BUDGET_PAUSED.equals(status)
            || ExternalQueueModels.STATUS_ABORTED.equals(status)
            || ExternalQueueModels.STATUS_REJECTED.equals(status))) {
      return syncConfirmedRunStatus(projectId, task, projectJson);
    }

    return task;
  }

  private ExternalQueueModels.QueueTaskRecord syncConfirmedRunStatus(
      String projectId, ExternalQueueModels.QueueTaskRecord task, JsonNode projectJson) {
    String runId = safe(task.runId());
    if (!UUID_RE.matcher(runId).matches()) {
      return task;
    }
    ExternalHubModels.RunDetail detail;
    try {
      detail = hubService.detail(projectId, runId, null);
    } catch (ResponseStatusException e) {
      return task;
    }

    String decided = latestValidDecision(detail.decisions());
    ExternalHubModels.AutonomyView auto = detail.control().autonomy();
    String runState = detail.run() == null ? "" : safe(detail.control().state()).toLowerCase();
    boolean gateReady =
        detail.gate() != null
            && detail.gate().ready()
            && !detail.gate().blocked()
            && (detail.gate().problems() == null || detail.gate().problems().isEmpty());

    String nextStatus = task.status();
    String blockCode = "";
    String blockReason = "";
    boolean needsUser = false;
    String hint = "";

    if ("approved".equals(decided) || "approved".equals(runState)) {
      boolean mergeVerified =
          isMergeEvidenceVerified(
              projectId, task, projectJson, ExternalQueueModels.STATUS_APPROVED);
      if (mergeVerified) {
        nextStatus = ExternalQueueModels.STATUS_COMPLETED;
      } else {
        nextStatus = ExternalQueueModels.STATUS_APPROVED;
        needsUser = false;
        hint = "已同意，等待合入主基线并登记合入证据后才放行依赖项";
      }
    } else if ("rejected".equals(decided) || "rejected".equals(runState)) {
      nextStatus = ExternalQueueModels.STATUS_REJECTED;
      blockCode = "USER_REJECTED";
      blockReason = "该工单已被本人驳回";
      needsUser = false;
    } else if (gateReady
        || "awaiting_user".equals(runState)
        || "awaiting-approval".equals(runState)
        || (auto != null && auto.present() && "awaiting_user".equals(auto.status()))) {
      nextStatus = ExternalQueueModels.STATUS_AWAITING_APPROVAL;
      needsUser = true;
      hint = "已完成独立复核，请点开原工单核对差异并由本人审批";
    } else if (isRunActive(projectId, runId, runState, auto)) {
      nextStatus = ExternalQueueModels.STATUS_RUNNING;
    } else if (auto != null && auto.present() && "paused".equals(auto.status())) {
      if (ExternalBudgetEvaluator.REASON_BUDGET_PAUSED.equals(auto.reasonCode())) {
        nextStatus = ExternalQueueModels.STATUS_BUDGET_PAUSED;
        blockCode = ExternalBudgetEvaluator.REASON_BUDGET_PAUSED;
        blockReason =
            safe(auto.detail()).isEmpty()
                ? "本单软预算余额不足，已暂停下一次调用（不占用队列执行槽）"
                : auto.detail();
        needsUser = true;
        hint = "本单预算不足已暂停下一次调用，请打开原工单查看差额并明确调整本单预算后确认恢复";
      } else {
        nextStatus = ExternalQueueModels.STATUS_FAILED;
        blockCode = safe(auto.reasonCode()).isEmpty() ? "RUN_PAUSED" : auto.reasonCode();
        blockReason =
            "关联工单已暂停"
                + (safe(auto.detail()).isEmpty() ? "" : "：" + auto.detail());
        needsUser = true;
        hint = "关联工单已暂停，请打开原工单核查后按需使用原单恢复命令";
      }
    } else if ("aborted".equals(runState) || "canceled".equals(runState) || "cancelled".equals(runState)) {
      nextStatus = ExternalQueueModels.STATUS_ABORTED;
      blockCode = "RUN_ABORTED";
      blockReason = "关联工单已中止";
    } else if ("failed".equals(runState)
        || "interrupted".equals(runState)
        || "changes_requested".equals(runState)
        || "changes-requested".equals(runState)) {
      nextStatus = ExternalQueueModels.STATUS_FAILED;
      blockCode = "RUN_FAILED";
      blockReason =
          "changes_requested".equals(runState) || "changes-requested".equals(runState)
              ? "独立复核要求修改，等待人工处理"
              : "关联工单执行未完成或已中断";
      needsUser = true;
      hint = "请打开原工单查看执行结果或复核意见";
    } else {
      nextStatus = ExternalQueueModels.STATUS_RUNNING;
    }

    if (nextStatus.equals(task.status())
        && blockCode.equals(safe(task.blockCode()))
        && blockReason.equals(safe(task.blockReason()))
        && needsUser == task.needsUserAction()
        && hint.equals(safe(task.userActionHint()))) {
      return task;
    }
    return new ExternalQueueModels.QueueTaskRecord(
        ExternalQueueModels.SCHEMA_VERSION,
        task.taskId(),
        task.submitKey(),
        task.projectId(),
        task.repoKey(),
        task.title(),
        task.goal(),
        task.scope(),
        task.dependsOn(),
        task.priority(),
        task.deliverables(),
        task.budget(),
        task.baseVersion(),
        task.specHash(),
        nextStatus,
        blockCode,
        blockReason,
        needsUser,
        hint,
        task.enqueuedAt(),
        task.claimToken(),
        task.requestId(),
        task.runId(),
        task.claimedAt(),
        task.dispatchedAt(),
        task.dispatchConfirmed(),
        task.baseCommitAtClaim(),
        task.mergeEvidence(),
        task.attemptSeq(),
        task.createdAt(),
        Instant.now().toString(),
        safe(task.withdrawnAt()),
        safe(task.withdrawReason()),
        task.revision() + 1L);
  }

  // ---------- 权限、仓库、依赖合入证据、基线与预算核验 ----------

  private record RepoResolution(boolean ok, Path repoRoot, String canonicalKey, String error) {}

  private record GitHeadInfo(boolean ok, String commit, String branch, String error) {}

  private record EligibilityCheck(
      boolean eligible,
      String repoCanonicalKey,
      String headCommit,
      String blockCode,
      String blockReason,
      boolean needsUserAction,
      String userActionHint) {
    static EligibilityCheck ok(String repoKey, String headCommit) {
      return new EligibilityCheck(true, repoKey, headCommit, "", "", false, "");
    }

    static EligibilityCheck blocked(
        String code, String reason, boolean needsUser, String hint) {
      return new EligibilityCheck(false, "", "", code, reason, needsUser, hint);
    }
  }

  private record EvaluatedCandidate(
      ExternalQueueModels.QueueTaskRecord task, String repoCanonicalKey, String headCommit) {}

  private boolean isPrimaryProject(String pid) {
    String primary = hubService.primaryProjectId();
    return !primary.isBlank() && primary.equals(pid);
  }

  private boolean isHistoricalProject(String pid, JsonNode projectJson) {
    if (projectJson != null) {
      if (projectJson.path("historical").asBoolean(false)
          || projectJson.path("archived").asBoolean(false)
          || projectJson.path("readOnly").asBoolean(false)) {
        return true;
      }
    }
    if (hubService.isExtraProject(pid) && !isPrimaryProject(pid)) {
      return true;
    }
    String primary = hubService.primaryProjectId();
    if (!primary.isBlank() && !primary.equals(pid)) {
      return true;
    }
    if (autonomyService != null
        && !autonomyService.allowedProject().isBlank()
        && !autonomyService.allowedProject().equals(pid)) {
      return true;
    }
    return false;
  }

  private boolean isExecutableProject(String pid, JsonNode projectJson) {
    if (isHistoricalProject(pid, projectJson)) {
      return false;
    }
    if (autonomyService == null || autonomyService.allowedProject().isBlank()) {
      return isPrimaryProject(pid);
    }
    return autonomyService.allowedProject().equals(pid);
  }

  private RepoResolution resolveAuthorizedRepo(
      String projectId, ExternalQueueModels.QueueTaskRecord task, JsonNode projectJson) {
    if (projectJson == null) {
      return new RepoResolution(false, null, "", "项目未登记，无法核对仓库授权");
    }
    String projectRootStr = projectJson.path("root").asText("").trim();
    if (projectRootStr.isEmpty()) {
      return new RepoResolution(false, null, "", "项目缺少登记仓库路径");
    }
    Path projectRealRoot;
    try {
      Path p = Paths.get(projectRootStr);
      if (!p.isAbsolute()) {
        return new RepoResolution(false, null, "", "项目仓库路径不是绝对路径");
      }
      projectRealRoot = p.toRealPath();
      if (!Files.isDirectory(projectRealRoot, LinkOption.NOFOLLOW_LINKS)) {
        return new RepoResolution(false, null, "", "项目仓库目录不可用");
      }
    } catch (Exception e) {
      return new RepoResolution(false, null, "", "项目仓库路径不可解析");
    }

    if (allowedReposConfigured && !configuredAllowedRepos.containsValue(projectRealRoot)) {
      return new RepoResolution(false, null, "", "主项目仓库未在已授权仓库白名单中");
    }

    String requested = safe(task.repoKey());
    if (!requested.isEmpty()) {
      Path configured = configuredAllowedRepos.get(requested);
      if (configured != null) {
        if (configured.equals(projectRealRoot)) {
          return new RepoResolution(true, projectRealRoot, projectRealRoot.toString(), "");
        }
        return new RepoResolution(
            false, null, "", "目标仓库「" + requested + "」与项目登记仓库不一致");
      }
    }
    if (requested.isEmpty()
        || requested.equals(projectId)
        || "default".equalsIgnoreCase(requested)
        || "main".equalsIgnoreCase(requested)) {
      return new RepoResolution(true, projectRealRoot, projectRealRoot.toString(), "");
    }

    try {
      Path p = Paths.get(requested);
      if (p.isAbsolute()) {
        Path real = p.toRealPath();
        if (real.equals(projectRealRoot)) {
          return new RepoResolution(true, projectRealRoot, projectRealRoot.toString(), "");
        }
        return new RepoResolution(
            false, null, "", "目标仓库「" + requested + "」与项目登记仓库不一致");
      }
    } catch (Exception ignored) {
      // 无法解析则拒绝
    }
    return new RepoResolution(false, null, "", "目标仓库「" + requested + "」未在项目已授权仓库范围内");
  }

  private EligibilityCheck evaluateTaskEligibility(
      String projectId,
      ExternalQueueModels.QueueTaskRecord task,
      JsonNode projectJson,
      Map<String, ExternalQueueModels.QueueTaskRecord> allTasks,
      Long cachedProjectTokens) {
    // 1) 凭据检查
    if (hasSecretInTask(task)) {
      return EligibilityCheck.blocked(
          "SECRET_DETECTED", "任务描述疑似包含凭据，拒绝发起调用", true, "请撤回后清理敏感内容再重建任务");
    }

    // 2) 仓库授权校验
    RepoResolution repo = resolveAuthorizedRepo(projectId, task, projectJson);
    if (!repo.ok()) {
      return EligibilityCheck.blocked(
          "REPO_UNAUTHORIZED", repo.error(), true, "请核对项目与授权仓库配置");
    }

    // 3) 循环依赖检查
    if (hasDependencyCycle(task.taskId(), allTasks)) {
      return EligibilityCheck.blocked(
          "DEPENDENCY_CYCLE", "检测到前置依赖成环，已阻止执行", true, "请撤回并修正依赖关系");
    }

    // 4) 仓库当前基线读取（只读、绝不改基线）
    GitHeadInfo head = readRepoGitHead(repo.repoRoot());
    if (!head.ok()) {
      return EligibilityCheck.blocked(
          "BASE_VERSION_UNVERIFIED",
          "无法核对仓库当前基准版本（" + head.error() + "），已阻止执行",
          true,
          "请核对仓库 Git 状态");
    }

    // 5) 前置依赖与可核对合入证据校验（A 待审批或仅同意绝不放行 B）
    List<ExternalQueueModels.DependencySpec> deps =
        task.dependsOn() == null ? List.of() : task.dependsOn();
    for (ExternalQueueModels.DependencySpec dep : deps) {
      if (dep == null || safe(dep.taskId()).isEmpty()) continue;
      String depId = dep.taskId().trim();
      String req = dep.normalizedRequire();
      ExternalQueueModels.QueueTaskRecord depTask = allTasks.get(depId);
      if (depTask == null) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_MISSING", "前置任务「" + depId + "」不存在，无法放行", true, "请核对依赖标识或撤回本任务");
      }
      String ds = safe(depTask.status());
      if (ExternalQueueModels.STATUS_WITHDRAWN.equals(ds)) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_WITHDRAWN",
            "前置任务「" + depId + "」已撤回，本任务已阻塞并释放执行位",
            true,
            "请决定撤回本任务或重新创建前置任务");
      }
      if (ExternalQueueModels.STATUS_FAILED.equals(ds)
          || ExternalQueueModels.STATUS_ABORTED.equals(ds)
          || ExternalQueueModels.STATUS_REJECTED.equals(ds)) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_FAILED",
            "前置任务「" + depId + "」" + statusLabel(ds) + "，本任务已阻塞并释放执行位",
            true,
            "请先处理前置任务后再继续");
      }
      if (ExternalQueueModels.STATUS_AWAITING_APPROVAL.equals(ds)) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_AWAITING_APPROVAL",
            "前置任务「" + depId + "」正在等待本人审批，尚未实际合入，不能放行",
            false,
            "");
      }
      if (ExternalQueueModels.STATUS_DRAFT.equals(ds)
          || ExternalQueueModels.STATUS_QUEUED.equals(ds)
          || ExternalQueueModels.STATUS_BLOCKED.equals(ds)
          || ExternalQueueModels.STATUS_BUDGET_PAUSED.equals(ds)
          || ExternalQueueModels.STATUS_CLAIMING.equals(ds)
          || ExternalQueueModels.STATUS_RUNNING.equals(ds)
          || ExternalQueueModels.STATUS_NEEDS_RECONCILE.equals(ds)) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_PENDING",
            "等待前置任务「" + depId + "」（当前：" + statusLabel(ds) + "）完成"
                + (ExternalQueueModels.DEP_MERGED.equals(req) ? "并实际合入" : ""),
            false,
            "");
      }
      if (!ExternalQueueModels.STATUS_APPROVED.equals(ds)
          && !ExternalQueueModels.STATUS_COMPLETED.equals(ds)) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_UNKNOWN_STATUS",
            "前置任务「" + depId + "」状态未知或不受支持（" + (ds.isEmpty() ? "空" : ds) + "），已阻止放行",
            true,
            "请核对前置任务状态后再继续");
      }
      if (ExternalQueueModels.DEP_MERGED.equals(req)
          && !isMergeEvidenceVerified(projectId, depTask, projectJson)) {
        return EligibilityCheck.blocked(
            "DEPENDENCY_NOT_MERGED",
            "前置任务「" + depId + "」尚无与当前分支及领取基准匹配的可核对实际合入证据，不能放行",
            true,
            "合入代码后请通过 CLI 登记严格晚于并包含领取基准的合入提交");
      }
    }

    // 6) 基准版本匹配校验（严禁偷偷改写基线）
    ExternalQueueModels.BaseVersionSpec bv = task.baseVersion();
    String expectedBranch = bv == null ? "" : safe(bv.branch());
    String expectedCommit = bv == null ? "" : safe(bv.commit()).toLowerCase();
    if (expectedBranch.isEmpty() && expectedCommit.isEmpty()) {
      return EligibilityCheck.blocked(
          "BASE_VERSION_MISSING",
          "任务未声明基准版本（分支或提交哈希），为避免错基线执行已阻止",
          true,
          "请撤回并补充基准版本后重新入队");
    }
    if (!expectedBranch.isEmpty()) {
      if (head.branch().isEmpty() || !expectedBranch.equals(head.branch())) {
        return EligibilityCheck.blocked(
            "BASE_VERSION_CHANGED",
            "仓库当前分支已变化（期望 "
                + expectedBranch
                + "，当前 "
                + (head.branch().isEmpty() ? "游离 HEAD" : head.branch())
                + "），未自动改写基线",
            true,
            "请核对仓库分支或显式更新任务基线");
      }
    }
    if (!expectedCommit.isEmpty()) {
      if (!HEX_PREFIX.matcher(expectedCommit).matches()) {
        return EligibilityCheck.blocked(
            "BASE_VERSION_INVALID",
            "任务声明的基准提交格式无效（" + expectedCommit + "）",
            true,
            "请使用 7~64 位小写提交哈希");
      }
      if (!head.commit().startsWith(expectedCommit)) {
        return EligibilityCheck.blocked(
            "BASE_VERSION_CHANGED",
            "仓库基准提交已变化（期望 "
                + shortId(expectedCommit)
                + "，当前 "
                + shortId(head.commit())
                + "），绝不偷偷改基线，已阻止执行",
            true,
            "请人工核对基线变化后显式更新任务基准版本");
      }
    }

    // 7) 预算前置检查（未支持项一律 fail-closed 明示并阻止）
    EligibilityCheck budgetCheck = checkBudgetBeforeClaim(projectId, task, cachedProjectTokens);
    if (!budgetCheck.eligible()) {
      return budgetCheck;
    }

    return EligibilityCheck.ok(repo.canonicalKey(), head.commit());
  }

  private EligibilityCheck checkBudgetBeforeClaim(
      String projectId, ExternalQueueModels.QueueTaskRecord task, Long cachedProjectTokens) {
    ExternalQueueModels.BudgetSpec b = task.budget();
    if (b != null && !safe(b.costLimit()).isEmpty()) {
      return EligibilityCheck.blocked(
          "BUDGET_UNSUPPORTED",
          "任务声明了精确费用上限（"
              + b.costLimit().trim()
              + "），但当前底层仅观测客户端回执 Token、不支持精确金额估算或硬截断；为避免静默突破已阻止执行",
          true,
          "请改用受支持的运行次数上限（maxRuns）或项目级累计已观测 Token 阈值，或移除金额上限后再确认");
    }
    if (b != null && b.maxRuns() != null) {
      if (b.maxRuns() <= 0 || task.attemptSeq() >= b.maxRuns()) {
        return EligibilityCheck.blocked(
            "BUDGET_EXCEEDED",
            "任务运行次数已达到配置的预算上限（" + task.attemptSeq() + "/" + b.maxRuns() + "），已阻止发起",
            true,
            "如需继续请人工核对已消耗用量后新建任务");
      }
    }
    if (b != null && b.maxTokens() != null) {
      return EligibilityCheck.blocked(
          "BUDGET_UNSUPPORTED",
          "任务声明了单任务 Token 上限（"
              + b.maxTokens()
              + "），但当前底层不支持单任务运行中 Token 硬截断，仅支持项目级累计已观测 Token 阈值（sayhi.hub.queue.max-project-tokens）与运行次数上限（maxRuns）；为避免静默突破已阻止执行",
          true,
          "请改用运行次数上限（maxRuns）或项目级 Token 阈值，或撤回并移除单任务 Token 上限");
    }
    if (b != null && b.softLimitTokens() != null) {
      long soft = b.softLimitTokens();
      long reserve = b.reviewReserveTokens() == null ? 0L : b.reviewReserveTokens();
      if (soft <= 0L || soft > ExternalBudgetStore.MAX_BUDGET_TOKENS || reserve < 0L || reserve > soft) {
        return EligibilityCheck.blocked(
            "BUDGET_INVALID",
            "任务声明的单单软上限或复核预留无效（软上限=" + soft + "，复核预留=" + reserve + "），已阻止领取",
            true,
            "请撤回并修正 --soft-budget-tokens / --review-reserve-tokens");
      }
      if (soft - reserve <= 0L) {
        return EligibilityCheck.blocked(
            "BUDGET_INSUFFICIENT",
            "任务声明的软上限（" + soft + "）扣除复核预留（" + reserve + "）后非复核可用量为 0，已暂停领取以保护复核预留",
            true,
            "请撤回并调高软上限或降低复核预留后重新入队");
      }
    }
    if (maxProjectTokens > 0L) {
      long projectUsed =
          cachedProjectTokens != null ? cachedProjectTokens : observeProjectTokens(projectId);
      if (projectUsed >= maxProjectTokens) {
        return EligibilityCheck.blocked(
            "BUDGET_EXCEEDED",
            "项目累计已观测 Token（" + projectUsed + "）已达上限（" + maxProjectTokens + "），已阻止发起并释放执行位",
            true,
            "请核对项目用量或调整上限后再恢复");
      }
    }
    return EligibilityCheck.ok("", "");
  }

  private long observeRunTokens(String projectId, String runId) {
    try {
      ExternalHubModels.RunDetail detail = hubService.detail(projectId, runId, null);
      if (detail.usage() != null
          && detail.usage().ledger() != null
          && detail.usage().ledger().total() != null) {
        return Math.max(0L, detail.usage().ledger().total().totalTokens());
      }
    } catch (RuntimeException ignored) {
      // 无记录视作 0
    }
    return 0L;
  }

  private long observeProjectTokens(String projectId) {
    long total = 0L;
    try {
      List<ExternalHubModels.RunSummary> runs = hubService.listRuns(projectId);
      for (ExternalHubModels.RunSummary r : runs) {
        total += observeRunTokens(projectId, r.runId());
      }
    } catch (RuntimeException ignored) {
      // 忽略异常
    }
    return total;
  }

  private boolean isMergeEvidenceVerified(
      String projectId, ExternalQueueModels.QueueTaskRecord task, JsonNode projectJson) {
    return isMergeEvidenceVerified(
        projectId, task, projectJson, task == null ? "" : task.status());
  }

  private boolean isMergeEvidenceVerified(
      String projectId,
      ExternalQueueModels.QueueTaskRecord task,
      JsonNode projectJson,
      String effectiveStatus) {
    RepoResolution repo = resolveAuthorizedRepo(projectId, task, projectJson);
    if (!repo.ok()) return false;
    GitHeadInfo head = readRepoGitHead(repo.repoRoot());
    if (!head.ok()) return false;
    return isMergeEvidenceVerifiedOnRepo(task, effectiveStatus, repo.repoRoot(), head);
  }

  /**
   * 可核对的实际合入证据校验：
   * 1. 状态须为已审批或已完成，且领取基准、合入提交与当前 HEAD 均为有效 40~64 位 hex；
   * 2. 若声明了基准分支或登记了合入分支，须与仓库当前分支一致（游离 HEAD 不放行）；
   * 3. 合入提交须严格晚于并包含领取基准，且等于当前 HEAD 或为其祖先。
   */
  private boolean isMergeEvidenceVerifiedOnRepo(
      ExternalQueueModels.QueueTaskRecord task, Path repoRoot, GitHeadInfo head) {
    return isMergeEvidenceVerifiedOnRepo(
        task, task == null ? "" : task.status(), repoRoot, head);
  }

  private boolean isMergeEvidenceVerifiedOnRepo(
      ExternalQueueModels.QueueTaskRecord task,
      String effectiveStatus,
      Path repoRoot,
      GitHeadInfo head) {
    if (task == null || task.mergeEvidence() == null || head == null || !head.ok()) {
      return false;
    }
    String st = safe(effectiveStatus);
    if (!ExternalQueueModels.STATUS_APPROVED.equals(st)
        && !ExternalQueueModels.STATUS_COMPLETED.equals(st)) {
      return false;
    }
    String mergedSha = safe(task.mergeEvidence().commitSha()).toLowerCase();
    String claimBase = safe(task.baseCommitAtClaim()).toLowerCase();
    String headSha = safe(head.commit()).toLowerCase();
    if (!HEX_SHA.matcher(mergedSha).matches()
        || !HEX_SHA.matcher(claimBase).matches()
        || !HEX_SHA.matcher(headSha).matches()) {
      return false;
    }
    String headBranch = safe(head.branch());
    String evidenceBranch = safe(task.mergeEvidence().branch());
    String baseBranch = task.baseVersion() == null ? "" : safe(task.baseVersion().branch());
    if ((!evidenceBranch.isEmpty() && !evidenceBranch.equals(headBranch))
        || (!baseBranch.isEmpty() && !baseBranch.equals(headBranch))) {
      return false;
    }
    if (claimBase.equals(mergedSha) || !isGitAncestor(repoRoot, claimBase, mergedSha)) {
      return false;
    }
    return mergedSha.equals(headSha) || isGitAncestor(repoRoot, mergedSha, headSha);
  }

  private boolean isGitAncestor(Path repoRoot, String ancestorSha, String headSha) {
    String gitBin = autonomyService == null ? "" : safe(autonomyService.gitBin());
    if (gitBin.isEmpty()) {
      return false;
    }
    Path binPath = Paths.get(gitBin);
    if (!binPath.isAbsolute() || !Files.isRegularFile(binPath)) {
      return false;
    }
    String nullDev = System.getProperty("os.name", "").toLowerCase().contains("win") ? "NUL" : "/dev/null";
    List<String> cmd =
        List.of(
            gitBin,
            "-C",
            repoRoot.toString(),
            "-c",
            "core.hooksPath=" + nullDev,
            "-c",
            "core.fsmonitor=false",
            "-c",
            "core.attributesFile=" + nullDev,
            "merge-base",
            "--is-ancestor",
            ancestorSha,
            headSha);
    Process process = null;
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd);
      pb.environment().keySet().removeIf(k -> k.toUpperCase().startsWith("GIT_"));
      pb.environment().put("GIT_TERMINAL_PROMPT", "0");
      pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
      pb.environment().put("GIT_CONFIG_GLOBAL", nullDev);
      pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
      pb.redirectError(ProcessBuilder.Redirect.DISCARD);
      process = pb.start();
      boolean finished = process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (!finished) {
        process.destroyForcibly();
        return false;
      }
      return process.exitValue() == 0;
    } catch (Exception e) {
      if (process != null) {
        process.destroyForcibly();
      }
      return false;
    }
  }

  /**
   * 纯文件只读解析 Git 仓库当前 HEAD（支持普通 .git 目录与 worktree .git 指针、packed-refs），
   * 拒绝符号链接，零副作用，离线目录也可核对。
   */
  private static GitHeadInfo readRepoGitHead(Path repoRoot) {
    try {
      Path dotGit = repoRoot.resolve(".git");
      if (!Files.exists(dotGit, LinkOption.NOFOLLOW_LINKS) || isSymlink(dotGit)) {
        return new GitHeadInfo(false, "", "", "缺少可信 .git");
      }
      Path gitDir;
      Path commonDir;
      if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) {
        gitDir = dotGit.toRealPath();
        commonDir = gitDir;
      } else if (Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
        String content = Files.readString(dotGit, StandardCharsets.UTF_8).trim();
        if (!content.startsWith("gitdir:")) {
          return new GitHeadInfo(false, "", "", ".git 指针格式无效");
        }
        String target = content.substring("gitdir:".length()).trim();
        gitDir = repoRoot.resolve(target).toRealPath();
        Path commonFile = gitDir.resolve("commondir");
        if (Files.isRegularFile(commonFile, LinkOption.NOFOLLOW_LINKS) && !isSymlink(commonFile)) {
          commonDir = gitDir.resolve(Files.readString(commonFile, StandardCharsets.UTF_8).trim()).toRealPath();
        } else {
          commonDir = gitDir;
        }
      } else {
        return new GitHeadInfo(false, "", "", ".git 类型无效");
      }

      Path headFile = gitDir.resolve("HEAD");
      if (!Files.isRegularFile(headFile, LinkOption.NOFOLLOW_LINKS) || isSymlink(headFile)) {
        return new GitHeadInfo(false, "", "", "HEAD 不可读");
      }
      String headText = Files.readString(headFile, StandardCharsets.UTF_8).trim();
      if (headText.startsWith("ref:")) {
        String refName = headText.substring("ref:".length()).trim();
        if (refName.contains("..") || refName.startsWith("/") || refName.contains("\\")) {
          return new GitHeadInfo(false, "", "", "HEAD 引用路径非法");
        }
        String branch =
            refName.startsWith("refs/heads/") ? refName.substring("refs/heads/".length()) : refName;
        String commit = resolveGitRef(gitDir, commonDir, refName);
        if (commit == null || !HEX_SHA.matcher(commit).matches()) {
          return new GitHeadInfo(false, "", branch, "引用 " + refName + " 尚未解析出有效提交");
        }
        return new GitHeadInfo(true, commit, branch, "");
      }
      String detached = headText.toLowerCase();
      if (HEX_SHA.matcher(detached).matches()) {
        return new GitHeadInfo(true, detached, "", "");
      }
      return new GitHeadInfo(false, "", "", "HEAD 内容不是合法引用或提交");
    } catch (Exception e) {
      return new GitHeadInfo(false, "", "", "读取仓库基线失败");
    }
  }

  private static String resolveGitRef(Path gitDir, Path commonDir, String refName) throws IOException {
    for (Path base : List.of(gitDir, commonDir)) {
      Path refFile = base.resolve(refName);
      if (refFile.normalize().startsWith(base)
          && Files.isRegularFile(refFile, LinkOption.NOFOLLOW_LINKS)
          && !isSymlink(refFile)) {
        String sha = Files.readString(refFile, StandardCharsets.UTF_8).trim().toLowerCase();
        if (HEX_SHA.matcher(sha).matches()) {
          return sha;
        }
      }
    }
    Path packed = commonDir.resolve("packed-refs");
    if (Files.isRegularFile(packed, LinkOption.NOFOLLOW_LINKS) && !isSymlink(packed)) {
      for (String line : Files.readAllLines(packed, StandardCharsets.UTF_8)) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("^")) continue;
        int sp = trimmed.indexOf(' ');
        if (sp > 0 && refName.equals(trimmed.substring(sp + 1).trim())) {
          String sha = trimmed.substring(0, sp).trim().toLowerCase();
          if (HEX_SHA.matcher(sha).matches()) {
            return sha;
          }
        }
      }
    }
    return null;
  }

  // ---------- 仓库占用计算（防单工单与队列并发写同一仓库） ----------

  private Set<String> collectBusyRepos(
      String projectId,
      JsonNode projectJson,
      Iterable<ExternalQueueModels.QueueTaskRecord> tasks) {
    Set<String> busy = new HashSet<>();
    Set<String> queueRunIds = new HashSet<>();
    String projectRepoKey = canonicalProjectRoot(projectJson);

    for (ExternalQueueModels.QueueTaskRecord t : tasks) {
      if (!safe(t.runId()).isEmpty()) {
        queueRunIds.add(t.runId());
      }
      String st = safe(t.status());
      if (ExternalQueueModels.STATUS_CLAIMING.equals(st)
          || ExternalQueueModels.STATUS_RUNNING.equals(st)
          || ExternalQueueModels.STATUS_NEEDS_RECONCILE.equals(st)) {
        RepoResolution res = resolveAuthorizedRepo(projectId, t, projectJson);
        if (res.ok()) {
          busy.add(res.canonicalKey());
        } else if (!projectRepoKey.isEmpty()) {
          busy.add(projectRepoKey);
        }
      }
    }

    // 检查项目下全部已知活跃运行（含单工单、重试/恢复中的队列工单及未退出占用）
    if (hasActiveStandaloneRun(projectId, queueRunIds) && !projectRepoKey.isEmpty()) {
      busy.add(projectRepoKey);
    }
    return busy;
  }

  private static String canonicalProjectRoot(JsonNode projectJson) {
    String rootStr = projectJson == null ? "" : projectJson.path("root").asText("").trim();
    if (rootStr.isEmpty()) return "";
    try {
      return Paths.get(rootStr).toRealPath().toString();
    } catch (Exception ignored) {
      return rootStr;
    }
  }

  private boolean hasActiveStandaloneRun(String projectId, Set<String> knownQueueRunIds) {
    if (autonomyService != null && knownQueueRunIds != null) {
      for (String rid : knownQueueRunIds) {
        if (UUID_RE.matcher(safe(rid)).matches()
            && autonomyService.isRunBusyInMemory(projectId, rid)) {
          return true;
        }
      }
    }
    Path root = hubService.root();
    if (root == null) return false;

    // 1) 检查 autonomy/requests/<projectId>/*.json（不跳过队列 run）
    Path reqDir = root.resolve("autonomy").resolve("requests").resolve(projectId);
    if (Files.isDirectory(reqDir, LinkOption.NOFOLLOW_LINKS) && !isSymlink(reqDir)) {
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(reqDir, "*.json")) {
        for (Path reqFile : ds) {
          String fn = reqFile.getFileName().toString();
          String rid = fn.substring(0, fn.length() - ".json".length());
          if (!UUID_RE.matcher(rid).matches()) continue;
          if ((autonomyService != null && autonomyService.isRunBusyInMemory(projectId, rid))
              || isAutonomyRunActiveOnDisk(root, projectId, rid, reqFile)) {
            return true;
          }
        }
      } catch (IOException ignored) {
        return true; // 无法确认占用时 fail-closed
      }
    }

    // 2) 检查 autonomy/state/<projectId>/*.json（含未退出 launch 占用）
    Path stateDir = root.resolve("autonomy").resolve("state").resolve(projectId);
    if (Files.isDirectory(stateDir, LinkOption.NOFOLLOW_LINKS) && !isSymlink(stateDir)) {
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(stateDir, "*.json")) {
        for (Path stateFile : ds) {
          String fn = stateFile.getFileName().toString();
          String rid = fn.substring(0, fn.length() - ".json".length());
          if (!UUID_RE.matcher(rid).matches()) continue;
          if (autonomyService != null && autonomyService.isRunBusyInMemory(projectId, rid)) {
            return true;
          }
          if (!isRunManifestTerminal(root, projectId, rid)
              && isAutonomyStateFileActive(stateFile, "")) {
            return true;
          }
        }
      } catch (IOException ignored) {
        return true;
      }
    }

    // 3) 检查 projects/<projectId>/runs/*/manifest.json（忽略历史终态旧字段）
    Path runsDir = root.resolve("projects").resolve(projectId).resolve("runs");
    if (Files.isDirectory(runsDir, LinkOption.NOFOLLOW_LINKS) && !isSymlink(runsDir)) {
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
        for (Path runDir : ds) {
          String rid = runDir.getFileName().toString();
          if (!Files.isDirectory(runDir, LinkOption.NOFOLLOW_LINKS) || isSymlink(runDir)) {
            continue;
          }
          if (UUID_RE.matcher(rid).matches()
              && autonomyService != null
              && autonomyService.isRunBusyInMemory(projectId, rid)) {
            return true;
          }
          if (isManifestActiveOnDisk(runDir.resolve("manifest.json"))) {
            return true;
          }
        }
      } catch (IOException ignored) {
        return true;
      }
    }
    return false;
  }

  private boolean isRunActive(
      String projectId, String runId, String runState, ExternalHubModels.AutonomyView auto) {
    if (autonomyService != null && autonomyService.isRunBusyInMemory(projectId, runId)) {
      return true;
    }
    if (isTerminalRunState(runState)) {
      return false;
    }
    if (auto != null && auto.present() && isActiveAutonomyStatus(auto.status())) {
      return true;
    }
    return isAutonomyRunActiveForRun(hubService.root(), projectId, runId);
  }

  private static boolean isActiveAutonomyStatus(String status) {
    String st = safe(status).toLowerCase();
    return "queued".equals(st) || "launching".equals(st) || "running".equals(st);
  }

  private static boolean isTerminalRunState(String state) {
    String st = safe(state).toLowerCase();
    return "approved".equals(st)
        || "rejected".equals(st)
        || "aborted".equals(st)
        || "canceled".equals(st)
        || "cancelled".equals(st)
        || "completed".equals(st)
        || "done".equals(st);
  }

  private static boolean isTerminalOrAwaitingState(String state) {
    String st = safe(state).toLowerCase();
    return isTerminalRunState(st)
        || "awaiting_user".equals(st)
        || "awaiting-approval".equals(st);
  }

  private boolean isRunManifestTerminal(Path root, String projectId, String runId) {
    if (root == null) return false;
    Path manifestFile =
        root.resolve("projects").resolve(projectId).resolve("runs").resolve(runId).resolve("manifest.json");
    if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS) || isSymlink(manifestFile)) {
      return false;
    }
    try {
      JsonNode m = mapper.readTree(Files.readString(manifestFile, StandardCharsets.UTF_8));
      return isTerminalRunState(m.path("state").asText(""));
    } catch (Exception ignored) {
      return false;
    }
  }

  private boolean isManifestActiveOnDisk(Path manifestFile) {
    if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS) || isSymlink(manifestFile)) {
      return false;
    }
    try {
      JsonNode m = mapper.readTree(Files.readString(manifestFile, StandardCharsets.UTF_8));
      if (isTerminalOrAwaitingState(m.path("state").asText(""))) {
        return false;
      }
      if (!m.path("activeAttemptId").asText("").isBlank()) {
        return true;
      }
      JsonNode stages = m.path("stages");
      for (String s : List.of("design", "develop", "review")) {
        if ("running".equalsIgnoreCase(stages.path(s).path("status").asText(""))) {
          return true;
        }
      }
      return false;
    } catch (Exception ignored) {
      return false;
    }
  }

  private boolean isAutonomyRunActiveForRun(Path root, String projectId, String runId) {
    if (root == null || isRunManifestTerminal(root, projectId, runId)) {
      return false;
    }
    Path reqFile = root.resolve("autonomy").resolve("requests").resolve(projectId).resolve(runId + ".json");
    if (Files.exists(reqFile, LinkOption.NOFOLLOW_LINKS)) {
      return isAutonomyRunActiveOnDisk(root, projectId, runId, reqFile);
    }
    Path stateFile = root.resolve("autonomy").resolve("state").resolve(projectId).resolve(runId + ".json");
    return Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)
        && isAutonomyStateFileActive(stateFile, "");
  }

  private boolean isAutonomyRunActiveOnDisk(
      Path root, String projectId, String runId, Path reqFile) {
    if (isRunManifestTerminal(root, projectId, runId)) {
      return false;
    }
    try {
      if (isSymlink(reqFile) || !Files.isRegularFile(reqFile, LinkOption.NOFOLLOW_LINKS)) {
        return true;
      }
      JsonNode req = mapper.readTree(Files.readString(reqFile, StandardCharsets.UTF_8));
      String reqCreatedAt = req.path("createdAt").asText("");
      Path stateFile = root.resolve("autonomy").resolve("state").resolve(projectId).resolve(runId + ".json");
      if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
        return !reqCreatedAt.isBlank(); // 刚提交、Hub 尚未建 state
      }
      return isAutonomyStateFileActive(stateFile, reqCreatedAt);
    } catch (Exception e) {
      return true;
    }
  }

  private boolean isAutonomyStateFileActive(Path stateFile, String reqCreatedAt) {
    try {
      if (isSymlink(stateFile) || !Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
        return true;
      }
      JsonNode st = mapper.readTree(Files.readString(stateFile, StandardCharsets.UTF_8));
      String status = safe(st.path("status").asText("")).toLowerCase();
      if (isTerminalOrAwaitingState(status)) {
        return false;
      }
      if (isActiveAutonomyStatus(status)) {
        return true;
      }
      if (!st.path("launch").path("action").asText("").isBlank()
          && !st.path("launch").path("exited").asBoolean(false)) {
        return true;
      }
      String lastReq = st.path("lastRequestCreatedAt").asText("");
      return !reqCreatedAt.isBlank() && !reqCreatedAt.equals(lastReq);
    } catch (Exception e) {
      return true;
    }
  }

  // ---------- 交由既有渠道持久化（manifest + autonomy/requests） ----------

  private void dispatchToExistingAutonomyChannel(ExternalQueueModels.QueueTaskRecord task)
      throws IOException {
    Path root = hubService.root();
    if (root == null) {
      throw new IOException("external root unavailable");
    }
    String projectId = task.projectId();
    String runId = task.runId();
    if (!ExternalQueueStore.isValidId(projectId) || !UUID_RE.matcher(runId).matches()) {
      throw new IOException("invalid projectId or runId");
    }

    // 1) 创建标准 run manifest（若尚未存在，绝不覆盖已有 manifest）
    Path runDir = ensureSubDir(root, "projects", projectId, "runs", runId);
    Path manifestFile = runDir.resolve("manifest.json");
    if (!Files.exists(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
      String now = Instant.now().toString();
      ObjectNode manifest = mapper.createObjectNode();
      manifest.put("version", 1);
      manifest.put("namespace", "external");
      manifest.put("projectId", projectId);
      manifest.put("runId", runId);
      manifest.put("title", safe(task.title()).isEmpty() ? task.taskId() : task.title());
      manifest.put("brief", composePublicBrief(task));
      manifest.put("state", "created");
      manifest.put("currentStage", "design");
      manifest.put("createdAt", now);
      manifest.put("updatedAt", now);
      manifest.put("activeAttemptId", "");
      manifest.put("attemptSeq", 0);
      manifest.put("pid", 0);
      manifest.put("queueTaskId", task.taskId());
      ObjectNode stages = manifest.putObject("stages");
      for (String s : List.of("design", "develop", "review")) {
        ObjectNode st = stages.putObject(s);
        st.put("status", "pending");
        st.put("attemptId", "");
        st.put("client", "");
        st.put("model", "");
        st.put("sessionId", "");
        st.put("startedAt", "");
        st.put("endedAt", "");
        st.putNull("exitCode");
        st.put("terminal", "");
        st.put("reason", "");
        ObjectNode tok = st.putObject("tokens");
        tok.put("known", false);
        tok.put("total", 0);
        tok.put("input", 0);
        tok.put("output", 0);
        tok.put("cacheRead", 0);
        tok.put("cacheCreation", 0);
        tok.put("cacheIncluded", false);
        tok.put("note", "用量未知");
      }
      ArrayNode artifacts = manifest.putArray("artifacts");
      if (artifacts == null) {
        throw new IOException("failed to init artifacts");
      }
      store.writeJsonAtomic(manifestFile, manifest);
    }

    // 1.5) 若队列任务显式声明了本单软上限与复核预留，仅为本次领取的新工单写入独立单单预算（绝不跨单继承）
    if (task.budget() != null && task.budget().softLimitTokens() != null) {
      long soft = task.budget().softLimitTokens();
      long reserve =
          task.budget().reviewReserveTokens() == null ? 0L : task.budget().reviewReserveTokens();
      boolean includeSched = Boolean.TRUE.equals(task.budget().includeScheduling());
      hubService.initQueueRunSoftBudgetIfAbsent(
          projectId, runId, soft, reserve, includeSched, task.taskId());
    }

    // 2) 写入标准 autonomy/requests/<projectId>/<runId>.json，交由既有 ExternalAutonomyService 接力
    Path reqDir = ensureSubDir(root, "autonomy", "requests", projectId);
    Path reqFile = reqDir.resolve(runId + ".json");
    ObjectNode req = mapper.createObjectNode();
    req.put("version", 1);
    req.put("projectId", projectId);
    req.put("runId", runId);
    req.put("confirmRetry", false);
    req.put("createdAt", Instant.now().toString());
    req.put("queueTaskId", task.taskId());
    req.put("queueRequestId", task.requestId());
    store.writeJsonAtomic(reqFile, req);
  }

  private boolean verifyDispatchedReceiptOnDisk(
      String projectId, String runId, String expectedRequestId) {
    Path root = hubService.root();
    if (root == null || !ExternalQueueStore.isValidId(projectId) || !UUID_RE.matcher(runId).matches()) {
      return false;
    }
    Path manifestFile =
        root.resolve("projects").resolve(projectId).resolve("runs").resolve(runId).resolve("manifest.json");
    Path reqFile =
        root.resolve("autonomy").resolve("requests").resolve(projectId).resolve(runId + ".json");
    Path stateFile =
        root.resolve("autonomy").resolve("state").resolve(projectId).resolve(runId + ".json");
    try {
      if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS) || isSymlink(manifestFile)) {
        return false;
      }
      if (Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS) && !isSymlink(stateFile)) {
        JsonNode st = mapper.readTree(Files.readString(stateFile, StandardCharsets.UTF_8));
        if (projectId.equals(st.path("projectId").asText(""))
            && runId.equals(st.path("runId").asText(""))) {
          return true;
        }
      }
      if (!Files.isRegularFile(reqFile, LinkOption.NOFOLLOW_LINKS) || isSymlink(reqFile)) {
        return false;
      }
      JsonNode req = mapper.readTree(Files.readString(reqFile, StandardCharsets.UTF_8));
      boolean idMatch =
          projectId.equals(req.path("projectId").asText(""))
              && runId.equals(req.path("runId").asText(""));
      String qReqId = req.path("queueRequestId").asText("");
      return idMatch && (safe(expectedRequestId).isEmpty() || expectedRequestId.equals(qReqId));
    } catch (Exception e) {
      return false;
    }
  }

  private static String composePublicBrief(ExternalQueueModels.QueueTaskRecord task) {
    StringBuilder sb = new StringBuilder();
    sb.append("队列任务标识：").append(task.taskId()).append("\n");
    if (!safe(task.title()).isEmpty()) {
      sb.append("标题：").append(task.title().trim()).append("\n");
    }
    if (!safe(task.goal()).isEmpty()) {
      sb.append("\n目标：\n").append(task.goal().trim()).append("\n");
    }
    if (!safe(task.scope()).isEmpty()) {
      sb.append("\n变更范围：\n").append(task.scope().trim()).append("\n");
    }
    if (!safe(task.deliverables()).isEmpty()) {
      sb.append("\n交付物：\n").append(task.deliverables().trim()).append("\n");
    }
    if (task.baseVersion() != null
        && (!safe(task.baseVersion().branch()).isEmpty()
            || !safe(task.baseVersion().commit()).isEmpty())) {
      sb.append("\n基准版本：")
          .append(formatBaseVersion(task.baseVersion()))
          .append("\n");
    }
    String raw = sb.toString().trim();
    return raw.length() <= 8000 ? raw : raw.substring(0, 7990) + "…（已截断）";
  }

  // ---------- 视图组装与辅助方法 ----------

  private List<ExternalQueueModels.QueueDependencyView> buildDependencyViews(
      String projectId,
      ExternalQueueModels.QueueTaskRecord task,
      JsonNode projectJson,
      Map<String, ExternalQueueModels.QueueTaskRecord> allTasks) {
    List<ExternalQueueModels.DependencySpec> deps =
        task.dependsOn() == null ? List.of() : task.dependsOn();
    if (deps.isEmpty()) return List.of();
    List<ExternalQueueModels.QueueDependencyView> out = new ArrayList<>();
    for (ExternalQueueModels.DependencySpec dep : deps) {
      if (dep == null || safe(dep.taskId()).isEmpty()) continue;
      String depId = dep.taskId().trim();
      String req = dep.normalizedRequire();
      ExternalQueueModels.QueueTaskRecord dt = allTasks.get(depId);
      if (dt == null) {
        out.add(new ExternalQueueModels.QueueDependencyView(depId, req, false, "前置任务不存在"));
        continue;
      }
      String ds = safe(dt.status());
      boolean merged =
          ExternalQueueModels.DEP_MERGED.equals(req)
              && isMergeEvidenceVerified(projectId, dt, projectJson);
      boolean satisfied =
          ExternalQueueModels.DEP_MERGED.equals(req)
              ? merged
              : (ExternalQueueModels.STATUS_APPROVED.equals(ds)
                  || ExternalQueueModels.STATUS_COMPLETED.equals(ds));
      String summary;
      if (satisfied) {
        summary = ExternalQueueModels.DEP_MERGED.equals(req) ? "已核对合入" : "已完成";
      } else if (ExternalQueueModels.STATUS_AWAITING_APPROVAL.equals(ds)) {
        summary = "待本人审批（未合入）";
      } else if (ExternalQueueModels.STATUS_APPROVED.equals(ds)
          && ExternalQueueModels.DEP_MERGED.equals(req)) {
        summary = "已同意但尚未核对实际合入";
      } else {
        summary = statusLabel(ds);
      }
      out.add(new ExternalQueueModels.QueueDependencyView(depId, req, satisfied, summary));
    }
    return out;
  }

  private ExternalQueueModels.QueueItemView toItemView(
      ExternalHubModels.ProjectView proj,
      boolean historical,
      ExternalQueueModels.QueueTaskRecord task,
      List<ExternalQueueModels.QueueDependencyView> depViews,
      JsonNode projectJson) {
    String pid = proj.projectId();
    String pname = safe(proj.name()).isEmpty() ? pid : proj.name();
    String st = safe(task.status());
    String runId = safe(task.runId());
    boolean hasRun = task.dispatchConfirmed() && UUID_RE.matcher(runId).matches();
    String runUrl = hasRun ? "/external.html?project=" + pid + "&run=" + runId : "";
    String usageUrl = hasRun ? runUrl + "#stages" : "";
    String approvalUrl = hasRun ? runUrl + "#approval" : "";
    boolean canOpenApproval =
        hasRun && ExternalQueueModels.STATUS_AWAITING_APPROVAL.equals(st);
    boolean mergeVerified =
        (ExternalQueueModels.STATUS_APPROVED.equals(st)
                || ExternalQueueModels.STATUS_COMPLETED.equals(st))
            && isMergeEvidenceVerified(pid, task, projectJson);
    boolean needsUser =
        task.needsUserAction()
            || ExternalQueueModels.STATUS_AWAITING_APPROVAL.equals(st)
            || ExternalQueueModels.STATUS_NEEDS_RECONCILE.equals(st);
    String userHint = safe(task.userActionHint());
    if (userHint.isEmpty() && ExternalQueueModels.STATUS_AWAITING_APPROVAL.equals(st)) {
      userHint = "等待你打开原工单审批";
    } else if (userHint.isEmpty() && ExternalQueueModels.STATUS_NEEDS_RECONCILE.equals(st)) {
      userHint = "需人工核对上次派发回执后再决定";
    }
    return new ExternalQueueModels.QueueItemView(
        pid,
        pname,
        historical,
        task.taskId(),
        safe(task.title()).isEmpty() ? task.taskId() : task.title(),
        safe(task.goal()),
        safe(task.scope()),
        safe(task.deliverables()),
        ExternalQueueStore.normalizePriority(task.priority()),
        priorityLabel(task.priority()),
        st,
        statusLabel(st),
        statusTone(st),
        safe(task.blockCode()),
        safe(task.blockReason()),
        needsUser,
        userHint,
        depViews,
        formatBaseVersion(task.baseVersion()),
        formatBudgetSummary(task.budget()),
        mergeVerified,
        hasRun ? runId : "",
        hasRun ? shortId(runId) : "",
        runUrl,
        usageUrl,
        approvalUrl,
        canOpenApproval,
        safe(task.enqueuedAt()),
        safe(task.updatedAt()));
  }

  private static boolean hasDependencyCycle(
      String startId, Map<String, ExternalQueueModels.QueueTaskRecord> allTasks) {
    Set<String> visiting = new HashSet<>();
    Set<String> visited = new HashSet<>();
    return dfsCycle(startId, allTasks, visiting, visited);
  }

  private static boolean dfsCycle(
      String id,
      Map<String, ExternalQueueModels.QueueTaskRecord> allTasks,
      Set<String> visiting,
      Set<String> visited) {
    if (!visiting.add(id)) return true;
    ExternalQueueModels.QueueTaskRecord t = allTasks.get(id);
    if (t != null && t.dependsOn() != null) {
      for (ExternalQueueModels.DependencySpec d : t.dependsOn()) {
        if (d == null || safe(d.taskId()).isEmpty()) continue;
        String depId = d.taskId().trim();
        if (depId.equals(id)) return true;
        if (!visited.contains(depId) && dfsCycle(depId, allTasks, visiting, visited)) {
          return true;
        }
      }
    }
    visiting.remove(id);
    visited.add(id);
    return false;
  }

  private static boolean hasSecretInTask(ExternalQueueModels.QueueTaskRecord task) {
    for (String text :
        List.of(
            safe(task.title()),
            safe(task.goal()),
            safe(task.scope()),
            safe(task.deliverables()),
            task.budget() == null ? "" : safe(task.budget().note()))) {
      if (!text.isEmpty() && SECRET_RE.matcher(text).find()) {
        return true;
      }
    }
    return false;
  }

  private static String latestValidDecision(List<ExternalHubModels.DecisionView> list) {
    if (list == null) return "";
    String latest = "";
    for (ExternalHubModels.DecisionView d : list) {
      if (d != null && d.valid()) {
        latest = "approve".equals(d.decision()) ? "approved" : "rejected";
      }
    }
    return latest;
  }

  private static ExternalQueueModels.QueueTaskRecord markBlocked(
      ExternalQueueModels.QueueTaskRecord t,
      String code,
      String reason,
      boolean needsUser,
      String hint) {
    if (ExternalQueueModels.STATUS_BLOCKED.equals(t.status())
        && safe(code).equals(safe(t.blockCode()))
        && safe(reason).equals(safe(t.blockReason()))
        && needsUser == t.needsUserAction()
        && safe(hint).equals(safe(t.userActionHint()))) {
      return t;
    }
    return new ExternalQueueModels.QueueTaskRecord(
        ExternalQueueModels.SCHEMA_VERSION,
        t.taskId(),
        t.submitKey(),
        t.projectId(),
        t.repoKey(),
        t.title(),
        t.goal(),
        t.scope(),
        t.dependsOn(),
        t.priority(),
        t.deliverables(),
        t.budget(),
        t.baseVersion(),
        t.specHash(),
        ExternalQueueModels.STATUS_BLOCKED,
        safe(code),
        safe(reason),
        needsUser,
        safe(hint),
        t.enqueuedAt(),
        t.claimToken(),
        t.requestId(),
        t.runId(),
        t.claimedAt(),
        t.dispatchedAt(),
        t.dispatchConfirmed(),
        t.baseCommitAtClaim(),
        t.mergeEvidence(),
        t.attemptSeq(),
        t.createdAt(),
        Instant.now().toString(),
        safe(t.withdrawnAt()),
        safe(t.withdrawReason()),
        t.revision() + 1L);
  }

  private static ExternalQueueModels.QueueTaskRecord clearBlockedToQueued(
      ExternalQueueModels.QueueTaskRecord t) {
    return new ExternalQueueModels.QueueTaskRecord(
        ExternalQueueModels.SCHEMA_VERSION,
        t.taskId(),
        t.submitKey(),
        t.projectId(),
        t.repoKey(),
        t.title(),
        t.goal(),
        t.scope(),
        t.dependsOn(),
        t.priority(),
        t.deliverables(),
        t.budget(),
        t.baseVersion(),
        t.specHash(),
        ExternalQueueModels.STATUS_QUEUED,
        "",
        "",
        false,
        "",
        t.enqueuedAt(),
        t.claimToken(),
        t.requestId(),
        t.runId(),
        t.claimedAt(),
        t.dispatchedAt(),
        t.dispatchConfirmed(),
        t.baseCommitAtClaim(),
        t.mergeEvidence(),
        t.attemptSeq(),
        t.createdAt(),
        Instant.now().toString(),
        safe(t.withdrawnAt()),
        safe(t.withdrawReason()),
        t.revision() + 1L);
  }

  private static ExternalQueueModels.QueueTaskRecord markNeedsReconcile(
      ExternalQueueModels.QueueTaskRecord t, String code, String reason) {
    return new ExternalQueueModels.QueueTaskRecord(
        ExternalQueueModels.SCHEMA_VERSION,
        t.taskId(),
        t.submitKey(),
        t.projectId(),
        t.repoKey(),
        t.title(),
        t.goal(),
        t.scope(),
        t.dependsOn(),
        t.priority(),
        t.deliverables(),
        t.budget(),
        t.baseVersion(),
        t.specHash(),
        ExternalQueueModels.STATUS_NEEDS_RECONCILE,
        safe(code),
        safe(reason),
        true,
        "请用 CLI queue reconcile 核对原工单与请求后再确认",
        t.enqueuedAt(),
        t.claimToken(),
        t.requestId(),
        t.runId(),
        t.claimedAt(),
        t.dispatchedAt(),
        false,
        t.baseCommitAtClaim(),
        t.mergeEvidence(),
        t.attemptSeq(),
        t.createdAt(),
        Instant.now().toString(),
        safe(t.withdrawnAt()),
        safe(t.withdrawReason()),
        t.revision() + 1L);
  }

  private static String deterministicRunId(String projectId, String taskId, int attemptSeq) {
    return UUID.nameUUIDFromBytes(
            ("sayhi-external-queue:" + projectId + ":" + taskId + ":" + attemptSeq)
                .getBytes(StandardCharsets.UTF_8))
        .toString();
  }

  private static Path ensureSubDir(Path root, String... parts) throws IOException {
    Path p = root;
    for (String part : parts) {
      if (part == null || part.isBlank() || part.contains("/") || part.contains("\\") || part.contains("..")) {
        throw new IOException("illegal path part");
      }
      p = p.resolve(part);
      if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
        if (isSymlink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
          throw new IOException("unsafe directory segment");
        }
      } else {
        Files.createDirectory(p);
      }
    }
    Path real = p.toRealPath();
    if (!real.startsWith(root)) {
      throw new IOException("directory escapes root");
    }
    return real;
  }

  private static boolean isSymlink(Path p) {
    try {
      return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
          .isSymbolicLink();
    } catch (IOException e) {
      return true;
    }
  }

  private static int priorityRank(String priority) {
    String p = ExternalQueueStore.normalizePriority(priority);
    if (ExternalQueueModels.PRIORITY_HIGH.equals(p)) return 0;
    if (ExternalQueueModels.PRIORITY_NORMAL.equals(p)) return 1;
    return 2;
  }

  private static int displayRank(String status) {
    return switch (safe(status)) {
      case ExternalQueueModels.STATUS_AWAITING_APPROVAL -> 0;
      case ExternalQueueModels.STATUS_NEEDS_RECONCILE -> 1;
      case ExternalQueueModels.STATUS_RUNNING, ExternalQueueModels.STATUS_CLAIMING -> 2;
      case ExternalQueueModels.STATUS_QUEUED -> 3;
      case ExternalQueueModels.STATUS_BLOCKED, ExternalQueueModels.STATUS_BUDGET_PAUSED -> 4;
      case ExternalQueueModels.STATUS_DRAFT -> 5;
      case ExternalQueueModels.STATUS_APPROVED -> 6;
      case ExternalQueueModels.STATUS_FAILED, ExternalQueueModels.STATUS_ABORTED, ExternalQueueModels.STATUS_REJECTED -> 7;
      case ExternalQueueModels.STATUS_COMPLETED -> 8;
      default -> 9;
    };
  }

  private static String priorityLabel(String priority) {
    return switch (ExternalQueueStore.normalizePriority(priority)) {
      case ExternalQueueModels.PRIORITY_HIGH -> "高优先";
      case ExternalQueueModels.PRIORITY_LOW -> "低优先";
      default -> "普通";
    };
  }

  private static String statusLabel(String status) {
    return switch (safe(status)) {
      case ExternalQueueModels.STATUS_DRAFT -> "草稿（未入队）";
      case ExternalQueueModels.STATUS_QUEUED -> "排队中";
      case ExternalQueueModels.STATUS_BLOCKED -> "等待前置条件";
      case ExternalQueueModels.STATUS_CLAIMING -> "领取占位中";
      case ExternalQueueModels.STATUS_RUNNING -> "正在执行";
      case ExternalQueueModels.STATUS_AWAITING_APPROVAL -> "待本人审批";
      case ExternalQueueModels.STATUS_APPROVED -> "已同意（待合入）";
      case ExternalQueueModels.STATUS_COMPLETED -> "已完成";
      case ExternalQueueModels.STATUS_FAILED -> "执行异常";
      case ExternalQueueModels.STATUS_BUDGET_PAUSED -> "预算暂停";
      case ExternalQueueModels.STATUS_ABORTED -> "已中止";
      case ExternalQueueModels.STATUS_REJECTED -> "已驳回";
      case ExternalQueueModels.STATUS_NEEDS_RECONCILE -> "待人工核对";
      case ExternalQueueModels.STATUS_WITHDRAWN -> "已撤回";
      default -> "未知";
    };
  }

  private static String statusTone(String status) {
    return switch (safe(status)) {
      case ExternalQueueModels.STATUS_AWAITING_APPROVAL -> "approval";
      case ExternalQueueModels.STATUS_RUNNING, ExternalQueueModels.STATUS_CLAIMING -> "run";
      case ExternalQueueModels.STATUS_BLOCKED,
          ExternalQueueModels.STATUS_BUDGET_PAUSED,
          ExternalQueueModels.STATUS_NEEDS_RECONCILE -> "quota";
      case ExternalQueueModels.STATUS_FAILED, ExternalQueueModels.STATUS_ABORTED, ExternalQueueModels.STATUS_REJECTED -> "fail";
      case ExternalQueueModels.STATUS_COMPLETED, ExternalQueueModels.STATUS_APPROVED -> "done";
      default -> "muted";
    };
  }

  private static String formatBaseVersion(ExternalQueueModels.BaseVersionSpec bv) {
    if (bv == null) return "未声明";
    String branch = safe(bv.branch());
    String commit = safe(bv.commit());
    if (!branch.isEmpty() && !commit.isEmpty()) {
      return branch + " @ " + shortId(commit);
    }
    if (!branch.isEmpty()) return branch;
    if (!commit.isEmpty()) return shortId(commit);
    return "未声明";
  }

  private static String formatBudgetSummary(ExternalQueueModels.BudgetSpec b) {
    if (b == null) return "未设上限（以实际回执为准）";
    List<String> parts = new ArrayList<>();
    if (b.maxTokens() != null) {
      parts.add("单任务 Token 硬上限 " + b.maxTokens() + "（底层未硬支持，将阻止执行）");
    }
    if (b.softLimitTokens() != null) {
      parts.add(
          "单单软上限 "
              + b.softLimitTokens()
              + (b.reviewReserveTokens() != null && b.reviewReserveTokens() > 0
                  ? "（预留复核 " + b.reviewReserveTokens() + "）"
                  : ""));
    }
    if (b.maxRuns() != null) {
      parts.add("最多 " + b.maxRuns() + " 次");
    }
    if (!safe(b.costLimit()).isEmpty()) {
      parts.add("费用上限 " + b.costLimit().trim() + "（底层未硬支持，将阻止执行）");
    }
    if (!safe(b.note()).isEmpty()) {
      parts.add(b.note().trim());
    }
    return parts.isEmpty() ? "未设上限（以实际回执为准）" : String.join(" · ", parts);
  }

  private static String shortId(String s) {
    String clean = safe(s);
    return clean.length() <= 12 ? clean : clean.substring(0, 12);
  }

  private static String safe(String s) {
    return s == null ? "" : s.trim();
  }
}
