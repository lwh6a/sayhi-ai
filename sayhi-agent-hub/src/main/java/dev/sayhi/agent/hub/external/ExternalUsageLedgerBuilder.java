package dev.sayhi.agent.hub.external;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 外部执行工作台只读用量账本构建器（唯一事实来源 SSOT）。
 *
 * <p>单单 usage、整组 aggregate 与可追溯明细共享同一套分类、去重、缓存双口径校验与三态汇总逻辑：
 * <ul>
 *   <li>严格沿用 Hub 现有执行（terminal/review）与调度（Codex orchestrate 计量）口径，不在原合计上二次累加；</li>
 *   <li>支持同会话多次调度调用按 eventId 分别计量，同会话同阶段 terminal/review 合并防双计；</li>
 *   <li>先未知后已知时消解旧未知占位，避免重复计未知；</li>
 *   <li>输入含缓存与缓存单独计入分开列清，仅在细分字段可信时展示非缓存输入与缓存占比；</li>
 *   <li>不修改原始持久化数据，不造预算数，不估算供应商金额。</li>
 * </ul>
 */
final class ExternalUsageLedgerBuilder {

  static final String BILLING_NOTICE =
      "当前为客户端观测回执口径；供应商实际扣费与套餐占用以供应商账单为准，数据不充分不估算金额。";

  private static final List<String> STAGES = List.of("design", "develop", "review");
  private static final List<String> DEFAULT_CLIENTS =
      List.of("Codex", "Claude Code", "MiniMax Code", "Antigravity");
  private static final Pattern ROLE_KV =
      Pattern.compile("角色\\s*[=：:]\\s*([^\\s·|,，;；\\n]{1,16})");
  private static final Pattern ROLE_PREFIX =
      Pattern.compile("^(产品(?:经理)?|后端(?:开发|工程)?|前端(?:开发|工程)?|QA|质量保障)(?:发言|角色|视角)?\\s*[·|／/—–:：]");
  private static final Pattern PARTIAL_GROUP_RE =
      Pattern.compile(".*\\d+\\s*/\\s*\\d+\\s*(?:组|终态|[：:]).*");
  private static final Pattern REVIEW_PART_TITLE_RE =
      Pattern.compile("^分片独立复核\\s*\\d+\\s*/\\s*\\d+.*|.*分片独立复核[\\s\\S]*非审批回执.*");

  private ExternalUsageLedgerBuilder() {}

  record RunInput(
      String projectId,
      String runId,
      String runTitle,
      boolean isChildRun,
      boolean archived,
      boolean incompleteRecords,
      Long budgetLimitTokens,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> events) {}

  private record OwnedEvent(RunInput run, ExternalHubModels.EventView event) {}

  private static final class ExecSlot {
    final String key;
    final List<OwnedEvent> members = new ArrayList<>();
    OwnedEvent primary;
    boolean hasReview;
    boolean hasTerminal;
    boolean replacedUnknown;
    int mergedCount;
    String fallbackModel = "";
    String fallbackActor = "";
    String fallbackRole = "";

    ExecSlot(String key, OwnedEvent initial) {
      this.key = key;
      this.primary = initial;
      this.members.add(initial);
      recordType(initial.event());
      captureFallbacks(initial.event());
    }

    void mergeEvent(OwnedEvent owned) {
      mergedCount += 1;
      members.add(owned);
      ExternalHubModels.EventView e = owned.event();
      recordType(e);
      captureFallbacks(e);
      boolean newer = safe(e.time()).compareTo(safe(primary.event().time())) >= 0;
      // 原生 M4 是同槽补录的核对依据，其他执行终态沿用最新快照。
      boolean nativeM4 = isValidKnown(e.tokens()) && isNativeM4(e);
      boolean primaryM4 = isValidKnown(primary.event().tokens()) && isNativeM4(primary.event());
      if (nativeM4 != primaryM4 ? nativeM4 : newer) primary = owned;
    }

    void absorbUnknown(ExecSlot removed) {
      mergedCount += 1 + removed.mergedCount;
      replacedUnknown = true;
      if (removed.hasReview) hasReview = true;
      if (removed.hasTerminal) hasTerminal = true;
      members.addAll(removed.members);
      for (OwnedEvent m : removed.members) {
        captureFallbacks(m.event());
      }
    }

    String fallbackAttemptIdFor(String runId) {
      String rid = safe(runId);
      for (OwnedEvent m : members) {
        if (rid.equals(safe(m.run().runId()))) {
          String aid = safe(m.event().attemptId()).trim();
          if (!aid.isEmpty()) return aid;
        }
      }
      return "";
    }

    void recordType(ExternalHubModels.EventView e) {
      if ("review".equals(e.type())) {
        hasReview = true;
      } else if ("terminal".equals(e.type())) {
        hasTerminal = true;
      }
    }

    void captureFallbacks(ExternalHubModels.EventView e) {
      if (fallbackModel.isEmpty() && !safe(e.model()).isEmpty()) {
        fallbackModel = e.model().trim();
      }
      if (fallbackActor.isEmpty() && !safe(e.agent()).isEmpty()) {
        fallbackActor = canonicalAgent(e.agent());
      }
      if (fallbackRole.isEmpty()) {
        String r = extractRole(e);
        if (!r.isEmpty()) {
          fallbackRole = r;
        }
      }
    }
  }

  private static final class SchedSlot {
    final String key;
    OwnedEvent primary;
    boolean replacedUnknown;
    int mergedCount;

    SchedSlot(String key, OwnedEvent initial) {
      this.key = key;
      this.primary = initial;
    }
  }

  /** 阶段、客户端与旧版汇总共用。一个小计不能用一个布尔值解释两种输入口径。 */
  private static final class Sum {
    long total;
    long input;
    long output;
    long cacheRead;
    long cacheCreation;
    boolean cacheIncluded;
    String breakdownStatus = "";
    int rows;

    void add(ExternalHubModels.TokenView t) {
      if (!isValidKnown(t)) return;
      if (rows == 0) cacheIncluded = t.cacheIncluded();
      if (cacheIncluded != t.cacheIncluded()) {
        cacheIncluded = false;
        if (breakdownStatus.isEmpty()) breakdownStatus = "MIXED";
      }
      if (!safe(t.breakdownStatus()).isEmpty()) breakdownStatus = t.breakdownStatus();
      else if (missingParts(t)) breakdownStatus = "MISSING";
      total += t.total();
      rows++;
      if (!breakdownStatus.isEmpty()) return;
      input += t.input();
      output += t.output();
      cacheRead += t.cacheRead();
      cacheCreation += t.cacheCreation();
    }

    ExternalHubModels.TokenView toView(String note) {
      if (rows == 0) return unknownToken();
      if (!breakdownStatus.isEmpty()) {
        return new ExternalHubModels.TokenView(
            true, total, null, null, null, null, cacheIncluded,
            "细分不完整或输入口径不同，仅列总计", breakdownStatus);
      }
      return new ExternalHubModels.TokenView(
          true, total, input, output, cacheRead, cacheCreation, cacheIncluded, note);
    }
  }

  private static final class CacheAcc {
    final boolean cacheIncluded;
    long totalTokens;
    long nonCachedInput;
    long cacheRead;
    long cacheWrite;
    long output;
    int rows;
    int trustedRows;

    CacheAcc(boolean cacheIncluded) {
      this.cacheIncluded = cacheIncluded;
    }

    void add(TokenBreakdown b) {
      rows += 1;
      totalTokens += b.totalTokens;
      if (b.trusted) {
        trustedRows += 1;
        nonCachedInput += b.nonCachedInput;
        cacheRead += b.cacheRead;
        cacheWrite += b.cacheWrite;
        output += b.output;
      }
    }

    ExternalHubModels.UsageCacheBucket toBucket() {
      String mode = cacheIncluded ? "INPUT_INCLUSIVE" : "CACHE_ADDITIVE";
      if (rows == 0) {
        String emptyNote =
            cacheIncluded
                ? "当前无「输入已含缓存」来源的已知回执"
                : "当前无「缓存单独计入」来源的已知回执";
        return new ExternalHubModels.UsageCacheBucket(
            mode, cacheIncluded, false, 0, 0, false, 0L, null, null, null, null, null, emptyNote);
      }
      boolean allTrusted = trustedRows == rows;
      if (!allTrusted) {
        int untrusted = rows - trustedRows;
        String note =
            (cacheIncluded ? "输入已含缓存口径" : "缓存单独计入口径")
                + "有 "
                + untrusted
                + " / "
                + rows
                + " 条细分缺失或冲突，仅汇总可靠总计，不推算整桶缓存占比（可在下方明细查看单条可信分项）。";
        return new ExternalHubModels.UsageCacheBucket(
            mode,
            cacheIncluded,
            true,
            rows,
            trustedRows,
            false,
            totalTokens,
            null,
            null,
            null,
            null,
            null,
            note);
      }
      Double ratio = cacheRatio(cacheIncluded, nonCachedInput, cacheRead, cacheWrite);
      String note =
          cacheIncluded
              ? "总计按原回执计入（输入已含缓存读，非缓存输入 = 输入 − 缓存读，缓存不重复相加）"
              : "总计按原回执计入（缓存单独计入：总计包含非缓存输入 + 缓存读 + 缓存写 + 输出）";
      return new ExternalHubModels.UsageCacheBucket(
          mode,
          cacheIncluded,
          true,
          rows,
          trustedRows,
          true,
          totalTokens,
          nonCachedInput,
          cacheRead,
          cacheWrite,
          output,
          ratio,
          note);
    }
  }

  private record TokenBreakdown(
      String status,
      String accountingMode,
      boolean cacheIncluded,
      boolean trusted,
      Long totalTokens,
      Long nonCachedInput,
      Long cacheRead,
      Long cacheWrite,
      Long output,
      Double cacheReadRatio,
      String invalidNote) {}

  private record Selection(
      List<ExecSlot> knownExec,
      List<ExecSlot> unknownExec,
      List<SchedSlot> schedSlots,
      int eventLevelDeduped,
      int executionMissingEvents,
      int schedulingMissingEvents) {}

  // ---------- 公开包内入口 ----------

  /** 与单单 detail 阶段推导共用的已知执行终态抽取（保证同一去重口径）。 */
  static List<ExternalHubModels.EventView> knownFinalEvents(
      String projectId, String runId, List<ExternalHubModels.EventView> all) {
    RunInput input =
        new RunInput(projectId, runId, "", false, false, false, null, List.of(), all == null ? List.of() : all);
    Selection sel = select(List.of(input));
    List<ExternalHubModels.EventView> out = new ArrayList<>(sel.knownExec().size());
    for (ExecSlot slot : sel.knownExec()) {
      out.add(slot.primary.event());
    }
    return out;
  }

  /** 详情和聚合都传入 knownFinalEvents 校准、去重后的记录，包含此前尝试。 */
  static ExternalHubModels.TokenView stageUsage(
      String stage, List<ExternalHubModels.EventView> finals, String client, String model,
      ExternalHubModels.TokenView snapshot) {
    Sum sum = new Sum();
    for (ExternalHubModels.EventView event : finals) {
      if (stage.equals(stageOf(event))) sum.add(event.tokens());
    }
    if (sum.rows > 0) return sum.toView("阶段累计");
    // 仅有旧阶段快照时，缺少 live 终态来源，不能反推 M4 输入是否包含缓存。
    if (isValidKnown(snapshot) && snapshot.cacheIncluded() && isM4(client, model)) {
      return new ExternalHubModels.TokenView(
          true, snapshot.total(), null, null, null, null, false, "缺少原生终态，仅列总计",
          safe(snapshot.breakdownStatus()).isEmpty() ? "MISSING" : snapshot.breakdownStatus());
    }
    return snapshot;
  }

  /** 构建单单 UsageView（含完全向后兼容字段 + 同源 UsageLedger）。 */
  static ExternalHubModels.UsageView buildSingleUsage(RunInput run) {
    List<RunInput> runs = List.of(run);
    Selection sel = select(runs);
    ExternalHubModels.UsageLedger ledger = buildLedger("TASK", runs, sel);

    List<ExternalHubModels.UsageRow> rows = new ArrayList<>();
    Sum all = new Sum();
    Map<String, Sum> byAgent = new LinkedHashMap<>();
    for (String c : DEFAULT_CLIENTS) {
      byAgent.put(c, new Sum());
    }

    for (ExecSlot slot : sel.knownExec()) {
      ExternalHubModels.EventView e = slot.primary.event();
      ExternalHubModels.TokenView t = e.tokens();
      String agent = canonicalAgent(e.agent());
      all.add(t);
      byAgent.computeIfAbsent(agent.isBlank() ? "未知 Agent" : agent, k -> new Sum()).add(t);
      rows.add(
          new ExternalHubModels.UsageRow(
              agent,
              stageOf(e),
              safe(e.sessionId()),
              safe(e.model()),
              "import".equals(e.provenance()),
              safe(e.time()),
              t));
    }

    boolean codexCaptured = !sel.schedSlots().isEmpty();
    for (SchedSlot slot : sel.schedSlots()) {
      ExternalHubModels.EventView e = slot.primary.event();
      if (!isValidKnown(e.tokens())) {
        continue;
      }
      ExternalHubModels.TokenView t = e.tokens();
      String agent = canonicalAgent(e.agent());
      all.add(t);
      byAgent.computeIfAbsent(agent.isBlank() ? "未知 Agent" : agent, k -> new Sum()).add(t);
      rows.add(
          new ExternalHubModels.UsageRow(
              agent,
              safe(e.stage()),
              safe(e.sessionId()),
              safe(e.model()),
              "import".equals(e.provenance()),
              safe(e.time()),
              t));
    }

    rows.sort(Comparator.comparing(ExternalHubModels.UsageRow::time));
    List<ExternalHubModels.AgentUsage> agents = new ArrayList<>();
    for (Map.Entry<String, Sum> en : byAgent.entrySet()) {
      Sum s = en.getValue();
      agents.add(
          new ExternalHubModels.AgentUsage(
              en.getKey(), s.rows > 0, s.toView(""), s.rows));
    }

    ExternalHubModels.TokenView total = all.toView("");
    if (run.incompleteRecords()) {
      String warn = "有记录未显示，本页用量可能不全";
      String note =
          total.note() == null || total.note().isBlank()
              ? warn
              : total.note().contains(warn) ? total.note() : total.note() + "；" + warn;
      total =
          new ExternalHubModels.TokenView(
              total.known(),
              total.total(),
              total.input(),
              total.output(),
              total.cacheRead(),
              total.cacheCreation(),
              total.cacheIncluded(),
              note,
              total.breakdownStatus());
    }

    return new ExternalHubModels.UsageView(total, rows, rows.size(), agents, codexCaptured, ledger);
  }

  /** 构建整组 AggregateUsage（含完全向后兼容分桶字段 + 同源 UsageLedger）。 */
  static ExternalHubModels.AggregateUsage buildGroupUsage(List<RunInput> runs) {
    Selection sel = select(runs);
    ExternalHubModels.UsageLedger ledger = buildLedger("GROUP", runs, sel);

    List<ExternalHubModels.EventView> execKnownEvents = new ArrayList<>(sel.knownExec().size());
    for (ExecSlot slot : sel.knownExec()) {
      execKnownEvents.add(slot.primary.event());
    }
    List<ExternalHubModels.EventView> schedAllEvents = new ArrayList<>(sel.schedSlots().size());
    for (SchedSlot slot : sel.schedSlots()) {
      schedAllEvents.add(slot.primary.event());
    }

    return new ExternalHubModels.AggregateUsage(
        aggregateBuckets(execKnownEvents),
        aggregateBuckets(schedAllEvents),
        sel.executionMissingEvents(),
        sel.schedulingMissingEvents(),
        sel.eventLevelDeduped(),
        ledger);
  }

  // ---------- 核心选择、去重与消解流水线 ----------

  private static Selection select(List<RunInput> runs) {
    Map<String, ExecSlot> knownExecMap = new LinkedHashMap<>();
    Map<String, ExecSlot> unknownExecMap = new LinkedHashMap<>();
    Map<String, SchedSlot> schedMap = new LinkedHashMap<>();
    int rawFinals = 0;
    int rawMeters = 0;

    for (RunInput run : runs) {
      if (run == null || run.events() == null) {
        continue;
      }
      for (ExternalHubModels.EventView e : run.events()) {
        if (e == null) {
          continue;
        }
        boolean scheduling = isCodexMeter(e);
        if (!scheduling && !isFinalEvent(e)) continue;
        if (scheduling && isValidKnown(e.tokens())) e = checkedEvent(e);
        OwnedEvent owned = new OwnedEvent(run, e);
        if (scheduling) {
          rawMeters += 1;
          String sKey = codexMeterKey(e);
          SchedSlot prev = schedMap.get(sKey);
          if (prev == null) {
            schedMap.put(sKey, new SchedSlot(sKey, owned));
          } else {
            prev.mergedCount += 1;
            boolean prevKnown = isValidKnown(prev.primary.event().tokens());
            boolean curKnown = isValidKnown(e.tokens());
            if (!prevKnown && curKnown) {
              prev.primary = owned;
              prev.replacedUnknown = true;
            }
          }
          continue;
        }
        rawFinals += 1;
        boolean known = isValidKnown(e.tokens());
        String eKey = execKey(run.runId(), e, known);
        Map<String, ExecSlot> targetMap = known ? knownExecMap : unknownExecMap;
        ExecSlot prev = targetMap.get(eKey);
        if (prev == null) {
          targetMap.put(eKey, new ExecSlot(eKey, owned));
        } else {
          prev.mergeEvent(owned);
        }
      }
    }

    // 先选主回执，再核对完整原始字段。不能让旧补录的缓存标志提前抹掉可核对的数字。
    for (ExecSlot slot : knownExecMap.values()) {
      slot.primary = checkedPrimary(slot);
    }

    // 1) 同 key 先未知后已知消解
    for (Map.Entry<String, ExecSlot> en : knownExecMap.entrySet()) {
      ExecSlot removed = unknownExecMap.remove(en.getKey());
      if (removed != null) {
        en.getValue().absorbUnknown(removed);
      }
    }

    // 2) 同工单 + 同阶段 + 同非空 attemptId（非分片）的无 sessionId 未知占位消解
    Map<String, ExecSlot> knownByAttempt = new LinkedHashMap<>();
    for (ExecSlot slot : knownExecMap.values()) {
      for (OwnedEvent m : slot.members) {
        ExternalHubModels.EventView me = m.event();
        String aid = safe(me.attemptId()).trim();
        if (!aid.isEmpty() && !isReviewPart(me)) {
          knownByAttempt.putIfAbsent(safe(m.run().runId()) + "\n" + stageOf(me) + "\n" + aid, slot);
        }
      }
    }
    List<String> resolvedUnknownKeys = new ArrayList<>();
    for (Map.Entry<String, ExecSlot> en : unknownExecMap.entrySet()) {
      ExecSlot uSlot = en.getValue();
      ExternalHubModels.EventView e = uSlot.primary.event();
      if (!safe(e.sessionId()).isEmpty() || isReviewPart(e)) {
        continue;
      }
      ExecSlot knownMatch = null;
      for (OwnedEvent m : uSlot.members) {
        ExternalHubModels.EventView me = m.event();
        if (!safe(me.sessionId()).isEmpty() || isReviewPart(me)) {
          continue;
        }
        String aid = safe(me.attemptId()).trim();
        if (!aid.isEmpty()) {
          knownMatch = knownByAttempt.get(safe(m.run().runId()) + "\n" + stageOf(me) + "\n" + aid);
          if (knownMatch != null) break;
        }
      }
      if (knownMatch != null) {
        resolvedUnknownKeys.add(en.getKey());
        knownMatch.absorbUnknown(uSlot);
      }
    }
    for (String k : resolvedUnknownKeys) {
      unknownExecMap.remove(k);
    }

    int schedMissing = 0;
    for (SchedSlot slot : schedMap.values()) {
      if (!isValidKnown(slot.primary.event().tokens())) {
        schedMissing += 1;
      }
    }
    int uniqueFinals = knownExecMap.size() + unknownExecMap.size();
    int deduped = Math.max(0, rawFinals - uniqueFinals + rawMeters - schedMap.size());

    return new Selection(
        new ArrayList<>(knownExecMap.values()),
        new ArrayList<>(unknownExecMap.values()),
        new ArrayList<>(schedMap.values()),
        deduped,
        unknownExecMap.size(),
        schedMissing);
  }

  private static ExternalHubModels.UsageLedger buildLedger(
      String scope, List<RunInput> runs, Selection sel) {
    List<ExternalHubModels.UsageTraceEntry> entries = new ArrayList<>();
    CacheAcc inclusiveAcc = new CacheAcc(true);
    CacheAcc additiveAcc = new CacheAcc(false);
    Map<String, Integer> unknownReasonCounts = new LinkedHashMap<>();
    List<String> warnings = new ArrayList<>();

    long execTotal = 0L;
    int execKnownCount = 0;
    int execZeroCount = 0;
    int execUnknownCount = 0;

    long schedTotal = 0L;
    int schedKnownCount = 0;
    int schedZeroCount = 0;
    int schedUnknownCount = 0;

    String latestReceiptAt = "";
    boolean anyIncomplete = false;
    Long configuredBudget = null;

    // 供阶段/启动缺失终态核对的覆盖索引
    Set<String> coveredRunStageAttempt = new LinkedHashSet<>();
    Set<String> coveredRunStageSession = new LinkedHashSet<>();
    Set<String> coveredRunStageAny = new LinkedHashSet<>();
    Map<String, String> coveredNoAttemptTime = new LinkedHashMap<>();

    // 1) 已知执行条目
    for (ExecSlot slot : sel.knownExec()) {
      OwnedEvent owned = slot.primary;
      RunInput run = owned.run();
      ExternalHubModels.EventView e = owned.event();
      String stg = stageOf(e);
      String aid = !safe(e.attemptId()).isEmpty() ? e.attemptId().trim() : slot.fallbackAttemptIdFor(run.runId());
      String sid = safe(e.sessionId()).trim();
      markSlotCovered(
          slot, coveredRunStageAttempt, coveredRunStageSession, coveredRunStageAny, coveredNoAttemptTime);

      TokenBreakdown tb = analyzeTokens(e.tokens());
      if ("KNOWN".equals(tb.status())) {
        execKnownCount += 1;
        execTotal += tb.totalTokens();
      } else if ("REPORTED_ZERO".equals(tb.status())) {
        execZeroCount += 1;
      } else {
        execUnknownCount += 1;
      }
      if (tb.totalTokens() != null) {
        if (tb.cacheIncluded()) {
          inclusiveAcc.add(tb);
        } else {
          additiveAcc.add(tb);
        }
      }
      latestReceiptAt = laterIso(latestReceiptAt, safe(e.time()));

      String actor =
          !safe(e.agent()).isEmpty() ? canonicalAgent(e.agent()) : slot.fallbackActor;
      String model = !safe(e.model()).isEmpty() ? e.model().trim() : slot.fallbackModel;
      String role = !extractRole(e).isEmpty() ? extractRole(e) : slot.fallbackRole;
      String recordKind = classifyExecRecordKind(e, slot);
      String note = buildExecNote(e, slot, tb);

      entries.add(
          new ExternalHubModels.UsageTraceEntry(
              "exec:" + slot.key,
              safe(run.projectId()),
              safe(run.runId()),
              shortSha(run.runId()),
              safe(run.runTitle()),
              run.isChildRun(),
              run.archived(),
              "execution",
              actor,
              role,
              stg,
              aid,
              recordKind,
              model,
              sid,
              safe(e.eventId()),
              safe(e.time()),
              "import".equals(e.provenance()),
              safe(e.source()),
              tb.status(),
              tb.accountingMode(),
              tb.cacheIncluded(),
              tb.trusted(),
              tb.totalTokens(),
              tb.nonCachedInput(),
              tb.cacheRead(),
              tb.cacheWrite(),
              tb.output(),
              tb.cacheReadRatio(),
              slot.mergedCount,
              "",
              note));
    }

    // 2) 未知执行终态条目
    for (ExecSlot slot : sel.unknownExec()) {
      OwnedEvent owned = slot.primary;
      RunInput run = owned.run();
      ExternalHubModels.EventView e = owned.event();
      String stg = stageOf(e);
      String aid = !safe(e.attemptId()).isEmpty() ? e.attemptId().trim() : slot.fallbackAttemptIdFor(run.runId());
      String sid = safe(e.sessionId()).trim();
      markSlotCovered(
          slot, coveredRunStageAttempt, coveredRunStageSession, coveredRunStageAny, coveredNoAttemptTime);

      execUnknownCount += 1;
      String unknownCode = classifyUnknownExecCode(e);
      incrementReason(unknownReasonCounts, unknownCode);

      String actor =
          !safe(e.agent()).isEmpty() ? canonicalAgent(e.agent()) : slot.fallbackActor;
      String model = !safe(e.model()).isEmpty() ? e.model().trim() : slot.fallbackModel;
      String role = !extractRole(e).isEmpty() ? extractRole(e) : slot.fallbackRole;
      String recordKind = classifyExecRecordKind(e, slot);
      String note = buildUnknownExecNote(e, unknownCode, slot);

      entries.add(
          new ExternalHubModels.UsageTraceEntry(
              "exec-unknown:" + slot.key,
              safe(run.projectId()),
              safe(run.runId()),
              shortSha(run.runId()),
              safe(run.runTitle()),
              run.isChildRun(),
              run.archived(),
              "execution",
              actor,
              role,
              stg,
              aid,
              recordKind,
              model,
              sid,
              safe(e.eventId()),
              safe(e.time()),
              "import".equals(e.provenance()),
              safe(e.source()),
              "UNKNOWN",
              "UNKNOWN",
              false,
              false,
              null,
              null,
              null,
              null,
              null,
              null,
              slot.mergedCount,
              unknownCode,
              note));
    }

    // 3) Codex 调度计量条目（已知 + 未知）
    for (SchedSlot slot : sel.schedSlots()) {
      OwnedEvent owned = slot.primary;
      RunInput run = owned.run();
      ExternalHubModels.EventView e = owned.event();
      String recordKind =
          "codex-hook:PostModelRequest".equals(e.source()) ? "codex_hook" : "codex_meter";
      if (isValidKnown(e.tokens())) {
        TokenBreakdown tb = analyzeTokens(e.tokens());
        if ("KNOWN".equals(tb.status())) {
          schedKnownCount += 1;
          schedTotal += tb.totalTokens();
        } else if ("REPORTED_ZERO".equals(tb.status())) {
          schedZeroCount += 1;
        }
        if (tb.totalTokens() != null) {
          if (tb.cacheIncluded()) {
            inclusiveAcc.add(tb);
          } else {
            additiveAcc.add(tb);
          }
        }
        latestReceiptAt = laterIso(latestReceiptAt, safe(e.time()));
        String note = buildSchedNote(slot, tb);
        entries.add(
            new ExternalHubModels.UsageTraceEntry(
                "sched:" + slot.key,
                safe(run.projectId()),
                safe(run.runId()),
                shortSha(run.runId()),
                safe(run.runTitle()),
                run.isChildRun(),
                run.archived(),
                "scheduling",
                canonicalAgent(e.agent()),
                "",
                safe(e.stage()),
                safe(e.attemptId()).trim(),
                recordKind,
                safe(e.model()).trim(),
                safe(e.sessionId()).trim(),
                safe(e.eventId()),
                safe(e.time()),
                "import".equals(e.provenance()),
                safe(e.source()),
                tb.status(),
                tb.accountingMode(),
                tb.cacheIncluded(),
                tb.trusted(),
                tb.totalTokens(),
                tb.nonCachedInput(),
                tb.cacheRead(),
                tb.cacheWrite(),
                tb.output(),
                tb.cacheReadRatio(),
                slot.mergedCount,
                "",
                note));
      } else {
        schedUnknownCount += 1;
        String unknownCode = "SCHEDULING_NO_RECEIPT";
        incrementReason(unknownReasonCounts, unknownCode);
        String note =
            !safe(e.tokens() == null ? "" : e.tokens().note()).isEmpty()
                ? e.tokens().note()
                : "Codex 调度请求缺少可靠 Token 回执（未计入合计，非 0）";
        entries.add(
            new ExternalHubModels.UsageTraceEntry(
                "sched-unknown:" + slot.key,
                safe(run.projectId()),
                safe(run.runId()),
                shortSha(run.runId()),
                safe(run.runTitle()),
                run.isChildRun(),
                run.archived(),
                "scheduling",
                canonicalAgent(e.agent()),
                "",
                safe(e.stage()),
                safe(e.attemptId()).trim(),
                recordKind,
                safe(e.model()).trim(),
                safe(e.sessionId()).trim(),
                safe(e.eventId()),
                safe(e.time()),
                "import".equals(e.provenance()),
                safe(e.source()),
                "UNKNOWN",
                "UNKNOWN",
                false,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                slot.mergedCount,
                unknownCode,
                note));
      }
    }

    // 4) 核查无终态事件的失败/中断/进行中阶段或启动尝试（仅在未被已有真实回执覆盖时补充未知项）
    for (RunInput run : runs) {
      if (run == null) {
        continue;
      }
      if (run.incompleteRecords()) {
        anyIncomplete = true;
      }
      if (run.budgetLimitTokens() != null && run.budgetLimitTokens() >= 0) {
        configuredBudget =
            configuredBudget == null
                ? run.budgetLimitTokens()
                : (configuredBudget + run.budgetLimitTokens());
      }
      Set<String> stageAddedMissing = new LinkedHashSet<>();
      if (run.stages() != null) {
        for (ExternalHubModels.StageView sv : run.stages()) {
          if (sv == null || !STAGES.contains(sv.stage())) {
            continue;
          }
          String st = safe(sv.status()).trim().toLowerCase();
          String aid = safe(sv.attemptId()).trim();
          String sid = safe(sv.sessionId()).trim();
          boolean hasActivity =
              (!st.isEmpty() && !"pending".equals(st))
                  || !aid.isEmpty()
                  || !safe(sv.startedAt()).isEmpty()
                  || !safe(sv.endedAt()).isEmpty()
                  || sv.exitCode() != null;
          if (!hasActivity) {
            continue;
          }
          boolean covered =
              isStageCovered(
                  run.runId(),
                  sv.stage(),
                  aid,
                  sid,
                  safe(sv.startedAt()),
                  coveredRunStageAttempt,
                  coveredRunStageSession,
                  coveredRunStageAny,
                  coveredNoAttemptTime);
          if (covered) {
            continue;
          }
          execUnknownCount += 1;
          String unknownCode;
          String note;
          if ("running".equals(st)) {
            unknownCode = "IN_PROGRESS_NO_RECEIPT";
            note = "阶段进行中，尚未收到终态计量回执";
          } else if (isExplicitFailureStatus(st) || (sv.exitCode() != null && sv.exitCode() != 0)) {
            unknownCode = "STAGE_FAILED_NO_RECEIPT";
            note =
                "阶段未成功/中断且缺少终态回执"
                    + (!safe(sv.reason()).isEmpty() ? "（" + clip(sv.reason(), 80) + "）" : "");
          } else {
            unknownCode = "MISSING_TERMINAL_RECEIPT";
            note = "阶段已有执行状态，但事件中缺少终态计量回执（历史缺字段或未落盘）";
          }
          incrementReason(unknownReasonCounts, unknownCode);
          String time =
              !safe(sv.endedAt()).isEmpty() ? sv.endedAt() : safe(sv.startedAt());
          String missingKey = run.runId() + "|" + sv.stage() + "|" + aid;
          stageAddedMissing.add(missingKey);
          entries.add(
              new ExternalHubModels.UsageTraceEntry(
                  "stage-missing:" + missingKey,
                  safe(run.projectId()),
                  safe(run.runId()),
                  shortSha(run.runId()),
                  safe(run.runTitle()),
                  run.isChildRun(),
                  run.archived(),
                  "execution",
                  canonicalAgent(sv.client()),
                  "",
                  sv.stage(),
                  aid,
                  "stage_missing",
                  safe(sv.model()).trim(),
                  sid,
                  "",
                  time,
                  "import".equals(sv.source()),
                  safe(sv.source()),
                  "UNKNOWN",
                  "UNKNOWN",
                  false,
                  false,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  0,
                  unknownCode,
                  note));
        }
      }

      // 检查带明确 attemptId 的启动事件是否完全缺少终态（如工具/进程启动即崩溃、多次失败重试中早期尝试无终态）
      if (run.events() != null) {
        Map<String, ExternalHubModels.EventView> unclosedStarts = new LinkedHashMap<>();
        for (ExternalHubModels.EventView e : run.events()) {
          if (e == null || !isStartEvent(e)) {
            continue;
          }
          String stg = stageOf(e);
          String aid = safe(e.attemptId()).trim();
          if (!STAGES.contains(stg) || aid.isEmpty()) {
            continue;
          }
          String rs = safe(run.runId()) + "\n" + stg;
          String aKey = rs + "\n" + aid;
          String missingKey = run.runId() + "|" + stg + "|" + aid;
          if (coveredRunStageAttempt.contains(aKey) || stageAddedMissing.contains(missingKey)) {
            continue;
          }
          if (!safe(e.sessionId()).isEmpty()
              && coveredRunStageSession.contains(rs + "\n" + e.sessionId().trim())) {
            coveredRunStageAttempt.add(aKey);
            unclosedStarts.remove(aKey);
            continue;
          }
          if (isCoveredByNoAttempt(rs, e.time(), coveredNoAttemptTime)) {
            unclosedStarts.remove(aKey);
            continue;
          }
          unclosedStarts.putIfAbsent(aKey, e);
        }
        for (Map.Entry<String, ExternalHubModels.EventView> en : unclosedStarts.entrySet()) {
          ExternalHubModels.EventView startEv = en.getValue();
          String stg = stageOf(startEv);
          String aid = safe(startEv.attemptId()).trim();
          execUnknownCount += 1;
          String unknownCode = "START_WITHOUT_TERMINAL";
          incrementReason(unknownReasonCounts, unknownCode);
          entries.add(
              new ExternalHubModels.UsageTraceEntry(
                  "start-missing:" + run.runId() + "|" + stg + "|" + aid,
                  safe(run.projectId()),
                  safe(run.runId()),
                  shortSha(run.runId()),
                  safe(run.runTitle()),
                  run.isChildRun(),
                  run.archived(),
                  "execution",
                  canonicalAgent(startEv.agent()),
                  extractRole(startEv),
                  stg,
                  aid,
                  "stage_missing",
                  safe(startEv.model()).trim(),
                  safe(startEv.sessionId()).trim(),
                  safe(startEv.eventId()),
                  safe(startEv.time()),
                  "import".equals(startEv.provenance()),
                  safe(startEv.source()),
                  "UNKNOWN",
                  "UNKNOWN",
                  false,
                  false,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  0,
                  unknownCode,
                  "检测到阶段启动但缺少对应终态回执（可能启动失败、中断或记录不全）"));
        }
      }
    }

    entries.sort(
        Comparator.comparing(
                (ExternalHubModels.UsageTraceEntry e) -> safe(e.occurredAt()),
                Comparator.naturalOrder())
            .thenComparing(e -> safe(e.runId()))
            .thenComparing(e -> safe(e.entryId())));

    ExternalHubModels.UsageMetric executionMetric =
        buildMetric(execTotal, execKnownCount, execZeroCount, execUnknownCount);
    ExternalHubModels.UsageMetric schedulingMetric =
        buildMetric(schedTotal, schedKnownCount, schedZeroCount, schedUnknownCount);
    ExternalHubModels.UsageMetric totalMetric =
        buildMetric(
            execTotal + schedTotal,
            execKnownCount + schedKnownCount,
            execZeroCount + schedZeroCount,
            execUnknownCount + schedUnknownCount);

    List<ExternalHubModels.UsageUnknownReason> reasons = new ArrayList<>();
    for (Map.Entry<String, Integer> en : unknownReasonCounts.entrySet()) {
      reasons.add(
          new ExternalHubModels.UsageUnknownReason(
              en.getKey(), unknownReasonLabel(en.getKey()), en.getValue()));
    }

    if (anyIncomplete) {
      warnings.add("部分工单事件列表达到扫描或展示上限，早期记录可能未加载，当前统计与明细可能不全。");
    }

    long grandTotal = execTotal + schedTotal;
    String reconNote =
        anyIncomplete
            ? "已保留已加载真实回执合计；存在事件超限裁剪，未加载部分不推算、不补造明细。"
            : "汇总总量与可追溯明细来自同一只读账本（差额 0）。";
    ExternalHubModels.UsageReconciliation reconciliation =
        new ExternalHubModels.UsageReconciliation(
            execTotal,
            schedTotal,
            grandTotal,
            execTotal,
            schedTotal,
            grandTotal,
            0L,
            anyIncomplete,
            reconNote);

    ExternalHubModels.UsageBudget budget =
        configuredBudget != null
            ? new ExternalHubModels.UsageBudget(
                true,
                configuredBudget,
                "已配置客户端 Token 预算上限",
                BILLING_NOTICE)
            : new ExternalHubModels.UsageBudget(
                false, null, "未配置预算（未知）", BILLING_NOTICE);

    return new ExternalHubModels.UsageLedger(
        scope,
        runs.size(),
        Instant.now().toString(),
        latestReceiptAt,
        executionMetric,
        schedulingMetric,
        totalMetric,
        inclusiveAcc.toBucket(),
        additiveAcc.toBucket(),
        execUnknownCount + schedUnknownCount,
        sel.eventLevelDeduped(),
        reasons,
        reconciliation,
        budget,
        entries,
        warnings);
  }

  // ---------- 辅助方法 ----------

  private static ExternalHubModels.UsageMetric buildMetric(
      long totalTokens, int knownCount, int zeroCount, int unknownCount) {
    if (knownCount == 0 && zeroCount == 0 && unknownCount == 0) {
      return new ExternalHubModels.UsageMetric("NONE", 0L, 0, 0, 0);
    }
    if (knownCount == 0 && zeroCount == 0) {
      return new ExternalHubModels.UsageMetric("UNKNOWN", 0L, 0, 0, unknownCount);
    }
    if (totalTokens == 0L && knownCount == 0 && zeroCount > 0) {
      return new ExternalHubModels.UsageMetric("REPORTED_ZERO", 0L, 0, zeroCount, unknownCount);
    }
    return new ExternalHubModels.UsageMetric(
        "KNOWN", totalTokens, knownCount, zeroCount, unknownCount);
  }

  private static boolean missingParts(ExternalHubModels.TokenView t) {
    return t.input() == null || t.output() == null || t.cacheRead() == null || t.cacheCreation() == null;
  }

  private static boolean isValidKnown(ExternalHubModels.TokenView t) {
    return t != null && t.known() && t.total() >= 0;
  }

  private static OwnedEvent checkedPrimary(ExecSlot slot) {
    OwnedEvent primary = slot.primary;
    ExternalHubModels.EventView checked = checkedEvent(primary.event());
    if (isNativeM4(checked)) {
      for (OwnedEvent member : slot.members) {
        if (member != primary && !sameM4Receipt(primary, member)) {
          checked = withoutBreakdown(checked, "CONFLICT");
          break;
        }
      }
    }
    return new OwnedEvent(primary.run(), checked);
  }

  private static boolean sameM4Receipt(OwnedEvent original, OwnedEvent other) {
    ExternalHubModels.EventView a = original.event();
    ExternalHubModels.EventView b = other.event();
    if (!isNativeM4(b) && !("import".equals(b.provenance()) && isM4Terminal(b))) return false;
    // 同槽已限定会话和阶段。任一方未记录尝试号时按其余证据核对，不拼接两份数据。
    if (!Objects.equals(original.run().projectId(), other.run().projectId())
        || !Objects.equals(original.run().runId(), other.run().runId())) return false;
    if (!safe(a.attemptId()).isBlank() && !safe(b.attemptId()).isBlank()
        && !Objects.equals(a.attemptId(), b.attemptId())) return false;
    ExternalHubModels.TokenView x = a.tokens();
    ExternalHubModels.TokenView y = b.tokens();
    // 原生回执会单独校验四项加法。旧副本即使将缓存标错，也必须逐项等于原生值。
    return x.total() == y.total() && safe(x.breakdownStatus()).equals(safe(y.breakdownStatus()))
        && Objects.equals(x.input(), y.input()) && Objects.equals(x.output(), y.output())
        && Objects.equals(x.cacheRead(), y.cacheRead()) && Objects.equals(x.cacheCreation(), y.cacheCreation());
  }

  private static boolean isNativeM4(ExternalHubModels.EventView e) {
    return "live".equals(e.provenance()) && "cli:mcode".equals(e.source()) && isM4Terminal(e);
  }

  private static boolean isM4Terminal(ExternalHubModels.EventView e) {
    return "terminal".equals(e.type()) && e.nativeSession() && !safe(e.sessionId()).isBlank()
        && isM4(e.agent(), e.model());
  }

  private static boolean isM4(String client, String model) {
    return "MiniMax Code".equals(canonicalAgent(client))
        && ("minimax/MiniMax-M4".equals(model) || "MiniMax-M4".equals(model));
  }

  /** 仅校准账本副本。原生 M4 历史标志描述 total，不能证明 input 已含缓存读。 */
  private static ExternalHubModels.EventView checkedEvent(ExternalHubModels.EventView e) {
    ExternalHubModels.TokenView t = e.tokens();
    if (!safe(t.breakdownStatus()).isEmpty()) return withoutBreakdown(e, t.breakdownStatus());
    if (missingParts(t)) return withoutBreakdown(e, "MISSING");
    boolean nativeM4 = isNativeM4(e);
    boolean inclusive = t.cacheIncluded() && !nativeM4;
    long input = t.input();
    long output = t.output();
    long read = t.cacheRead();
    long write = t.cacheCreation();
    long parts = input + output + read + write;
    if (parts == 0 && t.total() > 0 && !nativeM4) return withoutBreakdown(e, "MISSING");
    // 仅原生 M4 要求四项完全守恒。其他来源的总量可以包含额外开销。
    long counted = inclusive ? input + output : parts;
    if (input < 0 || output < 0 || read < 0 || write < 0 || (inclusive && read > input)
        || counted > t.total() || (nativeM4 && counted != t.total())) {
      return withoutBreakdown(e, "CONFLICT");
    }
    if (inclusive == t.cacheIncluded()) return e;
    return e.withTokens(new ExternalHubModels.TokenView(
        true, t.total(), input, output, read, write, false, "原生 M4 四项与总计一致，输入不含缓存读"));
  }

  private static ExternalHubModels.EventView withoutBreakdown(
      ExternalHubModels.EventView e, String status) {
    ExternalHubModels.TokenView t = e.tokens();
    return e.withTokens(new ExternalHubModels.TokenView(
        true, t.total(), null, null, null, null, t.cacheIncluded() && !isNativeM4(e),
        "MISSING".equals(status) ? "细分字段缺失，仅采信总计" : "细分字段冲突，仅采信总计", status));
  }

  private static Double cacheRatio(boolean inclusive, long nonCachedInput, long read, long write) {
    long base = nonCachedInput + read + (inclusive ? 0 : write);
    return base == 0 ? null : (double) read / base;
  }

  // select 已按原事件核实口径并消解占位，执行、调度和兼容汇总共用校准后的记录。
  private static TokenBreakdown analyzeTokens(ExternalHubModels.TokenView t) {
    if (!isValidKnown(t)) {
      return new TokenBreakdown("UNKNOWN", "UNKNOWN", false, false, null, null, null, null, null, null, "");
    }
    String status = t.total() == 0L ? "REPORTED_ZERO" : "KNOWN";
    boolean inclusive = t.cacheIncluded();
    String mode = inclusive ? "INPUT_INCLUSIVE" : "CACHE_ADDITIVE";
    if (!safe(t.breakdownStatus()).isEmpty() || missingParts(t)) {
      return new TokenBreakdown(
          status, mode, inclusive, false, t.total(), null, null, null, null, null, t.note());
    }
    long nonCached = t.input() - (inclusive ? t.cacheRead() : 0);
    return new TokenBreakdown(
        status, mode, inclusive, true, t.total(), nonCached, t.cacheRead(), t.cacheCreation(),
        t.output(), cacheRatio(inclusive, nonCached, t.cacheRead(), t.cacheCreation()), "");
  }

  private static String execKey(String runId, ExternalHubModels.EventView e, boolean known) {
    String sid = safe(e.sessionId());
    if (!sid.isEmpty()) {
      return "s:" + sid + "\n" + stageOf(e);
    }
    String eid = safe(e.eventId());
    if (!known) {
      String aid = safe(e.attemptId()).trim();
      if (!aid.isEmpty() && !isReviewPart(e)) {
        return "att:" + safe(runId) + "\n" + stageOf(e) + "\n" + aid;
      }
    }
    return "id:" + safe(runId) + "\n" + (eid.isBlank() ? legacyFingerprint(e) : eid);
  }

  private static String codexMeterKey(ExternalHubModels.EventView e) {
    String eid = safe(e.eventId());
    return eid.isBlank()
        ? ("k:" + safe(e.time()) + "\n" + safe(e.attemptId()) + "\n" + safe(e.sessionId()))
        : ("id:" + eid);
  }

  private static String legacyFingerprint(ExternalHubModels.EventView e) {
    return "fp:"
        + safe(e.time())
        + "|"
        + safe(e.type())
        + "|"
        + stageOf(e)
        + "|"
        + safe(e.attemptId())
        + "|"
        + safe(e.model())
        + "|"
        + safe(e.title());
  }

  private static void markSlotCovered(
      ExecSlot slot,
      Set<String> byAttempt,
      Set<String> bySession,
      Set<String> byAny,
      Map<String, String> noAttLatest) {
    Set<String> withAttempt = new LinkedHashSet<>();
    for (OwnedEvent m : slot.members) {
      if (!safe(m.event().attemptId()).trim().isEmpty()) {
        withAttempt.add(safe(m.run().runId()) + "\n" + stageOf(m.event()));
      }
    }
    for (OwnedEvent m : slot.members) {
      ExternalHubModels.EventView me = m.event();
      String rs = safe(m.run().runId()) + "\n" + stageOf(me);
      String aid = safe(me.attemptId()).trim();
      String sid = safe(me.sessionId()).trim();
      byAny.add(rs);
      if ("import".equals(me.provenance())
          || "scheduler-review".equals(me.source())
          || (aid.isEmpty() && !withAttempt.contains(rs))) {
        String prev = noAttLatest.get(rs);
        String t = safe(me.time()).trim();
        noAttLatest.put(rs, prev == null ? t : laterIso(prev, t));
      }
      if (!aid.isEmpty()) byAttempt.add(rs + "\n" + aid);
      if (!sid.isEmpty()) bySession.add(rs + "\n" + sid);
    }
  }

  private static boolean isStageCovered(
      String runId,
      String stage,
      String attemptId,
      String sessionId,
      String stageStartedAt,
      Set<String> byAttempt,
      Set<String> bySession,
      Set<String> byAny,
      Map<String, String> noAttLatest) {
    String rs = safe(runId) + "\n" + safe(stage);
    if (!safe(attemptId).isEmpty() && byAttempt.contains(rs + "\n" + attemptId)) return true;
    if (!safe(sessionId).isEmpty() && bySession.contains(rs + "\n" + sessionId)) return true;
    if (safe(attemptId).isEmpty() && byAny.contains(rs)) return true;
    return isCoveredByNoAttempt(rs, stageStartedAt, noAttLatest);
  }

  private static boolean isCoveredByNoAttempt(
      String rs, String startTime, Map<String, String> noAttLatest) {
    return noAttLatest.containsKey(rs) && isNotAfter(startTime, noAttLatest.get(rs));
  }

  private static boolean isNotAfter(String startIso, String endIso) {
    String s = safe(startIso).trim();
    String e = safe(endIso).trim();
    if (s.isEmpty() || e.isEmpty()) return true;
    try {
      return !Instant.parse(s).isAfter(Instant.parse(e));
    } catch (Exception ignored) {
      return s.compareTo(e) <= 0;
    }
  }

  private static String classifyExecRecordKind(ExternalHubModels.EventView e, ExecSlot slot) {
    if (isReviewPart(e)) {
      return "review_part";
    }
    if (slot.hasReview && slot.hasTerminal) {
      return "review";
    }
    if ("review".equals(e.type())) {
      return "review";
    }
    return "terminal";
  }

  private static String buildExecNote(
      ExternalHubModels.EventView e, ExecSlot slot, TokenBreakdown tb) {
    List<String> parts = new ArrayList<>();
    if (isReviewPart(e)) {
      parts.add("分片独立复核");
    } else if (slot.hasReview && slot.hasTerminal) {
      parts.add("已合并同会话 terminal 与 review，不重复计入");
    }
    if (slot.replacedUnknown) {
      parts.add("真实回执已覆盖先前未知占位");
    } else if (slot.mergedCount > 0 && !(slot.hasReview && slot.hasTerminal)) {
      parts.add("已去重合并 " + slot.mergedCount + " 条同槽位记录");
    }
    if (!tb.invalidNote().isEmpty()) {
      parts.add(tb.invalidNote());
    }
    return String.join("；", parts);
  }

  private static String buildSchedNote(SchedSlot slot, TokenBreakdown tb) {
    List<String> parts = new ArrayList<>();
    if (slot.replacedUnknown) {
      parts.add("真实回执已覆盖先前未知占位");
    } else if (slot.mergedCount > 0) {
      parts.add("同事件 ID 去重省略 " + slot.mergedCount + " 条");
    }
    if (!tb.invalidNote().isEmpty()) {
      parts.add(tb.invalidNote());
    }
    return String.join("；", parts);
  }

  private static String classifyUnknownExecCode(ExternalHubModels.EventView e) {
    if (e.tokens() != null && e.tokens().known() && e.tokens().total() < 0) {
      return "INVALID_NEGATIVE_TOTAL";
    }
    String rc = safe(e.reasonCode()).trim().toUpperCase();
    if ("QUOTA_5H".equals(rc)) {
      return "QUOTA_5H_NO_RECEIPT";
    }
    if ("DESIGN_READ_DENIED".equals(rc)) {
      return "READ_DENIED_NO_RECEIPT";
    }
    String title = safe(e.title());
    if (title.contains("失败") || title.contains("未成功") || title.contains("中断") || title.contains("超时")) {
      return "FAILED_NO_RECEIPT";
    }
    return "NO_TOKEN_RECEIPT";
  }

  private static String buildUnknownExecNote(
      ExternalHubModels.EventView e, String code, ExecSlot slot) {
    List<String> parts = new ArrayList<>();
    if (e.tokens() != null && !safe(e.tokens().note()).isBlank() && !"用量未知".equals(e.tokens().note().trim())) {
      parts.add(clip(e.tokens().note().trim(), 80));
    } else {
      parts.add(unknownReasonLabel(code));
    }
    if (!safe(e.reasonCode()).isBlank()) {
      parts.add("原因码 " + e.reasonCode().trim());
    }
    if (slot.mergedCount > 0) {
      parts.add("同尝试合并 " + slot.mergedCount + " 条重复占位");
    }
    return String.join("；", parts);
  }

  private static void incrementReason(Map<String, Integer> map, String code) {
    map.put(code, map.getOrDefault(code, 0) + 1);
  }

  private static String unknownReasonLabel(String code) {
    return switch (safe(code)) {
      case "NO_TOKEN_RECEIPT" -> "终态缺少可靠 Token 回执";
      case "FAILED_NO_RECEIPT" -> "调用失败/中断且无可靠回执";
      case "QUOTA_5H_NO_RECEIPT" -> "遇 5h 限额且无可靠回执";
      case "READ_DENIED_NO_RECEIPT" -> "只读被拒且无可靠回执";
      case "SCHEDULING_NO_RECEIPT" -> "Codex 调度缺少可靠回执";
      case "STAGE_FAILED_NO_RECEIPT" -> "阶段失败/中断且缺终态回执";
      case "IN_PROGRESS_NO_RECEIPT" -> "阶段进行中，尚未收到终态回执";
      case "MISSING_TERMINAL_RECEIPT" -> "阶段无终态计量回执";
      case "START_WITHOUT_TERMINAL" -> "已启动但缺少终态回执";
      case "INVALID_NEGATIVE_TOTAL" -> "回执数值异常（负值不可信）";
      default -> "未上报或未确认回执";
    };
  }

  private static boolean isCodexMeter(ExternalHubModels.EventView e) {
    if (!"usage".equals(e.type())) {
      return false;
    }
    if (!"Codex".equals(canonicalAgent(e.agent()))) {
      return false;
    }
    if (!"orchestrate".equals(e.stage())) {
      return false;
    }
    String prov = safe(e.provenance());
    String src = safe(e.source());
    if ("hook".equals(prov) && "codex-hook:PostModelRequest".equals(src)) {
      return true;
    }
    return "import".equals(prov) && "codex-meter".equals(src) && !safe(e.eventId()).isBlank();
  }

  private static boolean isFinalEvent(ExternalHubModels.EventView e) {
    return "terminal".equals(e.type()) || "review".equals(e.type());
  }

  private static boolean isStartEvent(ExternalHubModels.EventView e) {
    String title = safe(e.title());
    if ("meta".equals(e.type()) && title.startsWith("阶段开始：")) {
      return true;
    }
    return "step".equals(e.type())
        && (title.startsWith("M4 开始处理")
            || title.startsWith("Claude Code 开始修订")
            || title.startsWith("开始独立复核")
            || title.startsWith("开始完整复核 · ")
            || title.equals("设计已发起 · 只读分析"));
  }

  private static boolean isReviewPart(ExternalHubModels.EventView e) {
    String src = safe(e.source());
    if (src.startsWith("review-part|")) {
      return true;
    }
    if (!"review".equals(e.type()) && !"review".equals(stageOf(e))) {
      return false;
    }
    String title = safe(e.title());
    return REVIEW_PART_TITLE_RE.matcher(title).matches() || PARTIAL_GROUP_RE.matcher(title).matches();
  }

  private static String stageOf(ExternalHubModels.EventView e) {
    String s = safe(e.stage());
    if (STAGES.contains(s)) {
      return s;
    }
    if ("review".equals(e.type())) {
      return "review";
    }
    String title = safe(e.title());
    if (title.startsWith("M4 开始处理") || title.startsWith("Claude Code 开始修订")) {
      return "develop";
    }
    if (title.startsWith("开始独立复核") || title.startsWith("开始完整复核 · ")) {
      return "review";
    }
    if (title.equals("设计已发起 · 只读分析")) {
      return "design";
    }
    return s;
  }

  private static String canonicalAgent(String agent) {
    if (agent == null) {
      return "";
    }
    String a = agent.trim();
    return switch (a.toLowerCase()) {
      case "claude", "claude code", "claude-code" -> "Claude Code";
      case "mcode", "minimax code", "minimax-code" -> "MiniMax Code";
      case "agy", "antigravity" -> "Antigravity";
      case "codex" -> "Codex";
      default -> a;
    };
  }

  private static String extractRole(ExternalHubModels.EventView e) {
    if (e == null) {
      return "";
    }
    String title = safe(e.title());
    String bodyHead = clip(safe(e.body()), 120);
    Matcher m = ROLE_KV.matcher(title + " " + bodyHead);
    if (m.find()) {
      return m.group(1).trim();
    }
    Matcher mp = ROLE_PREFIX.matcher(title.trim());
    if (mp.find()) {
      return mp.group(1).trim();
    }
    return "";
  }

  private static boolean isExplicitFailureStatus(String s) {
    if (s == null) {
      return false;
    }
    String t = s.trim().toLowerCase();
    return t.matches(
        "fail|failed|failure|error|abort|aborted|interrupt|interrupted|cancel|canceled|cancelled|timeout|timed_out|timed-out|失败|中断|超时");
  }

  private static ExternalHubModels.TokenView unknownToken() {
    return new ExternalHubModels.TokenView(false, 0, 0, 0, 0, 0, false, "用量未知");
  }

  private static ExternalHubModels.AggregateTokenBucket aggregateBucket(
      Sum sum, boolean cacheIncluded) {
    String note =
        cacheIncluded
            ? "输入含缓存读；去除缓存读=input-cacheRead，不重复相加"
            : "输入不含缓存读；去除缓存读=input";
    return new ExternalHubModels.AggregateTokenBucket(
        cacheIncluded,
        sum.toView(note),
        !sum.breakdownStatus.isEmpty()
            ? null : sum.input - (cacheIncluded ? sum.cacheRead : 0),
        sum.rows);
  }

  private static List<ExternalHubModels.AggregateTokenBucket> aggregateBuckets(
      List<ExternalHubModels.EventView> events) {
    Sum included = new Sum();
    Sum excluded = new Sum();
    for (ExternalHubModels.EventView e : events) {
      if (!isValidKnown(e.tokens())) {
        continue;
      }
      (e.tokens().cacheIncluded() ? included : excluded).add(e.tokens());
    }
    return List.of(aggregateBucket(included, true), aggregateBucket(excluded, false));
  }

  private static String laterIso(String a, String b) {
    String sa = safe(a).trim();
    String sb = safe(b).trim();
    if (sb.isEmpty()) {
      return sa;
    }
    if (sa.isEmpty()) {
      return sb;
    }
    try {
      Instant ia = Instant.parse(sa);
      Instant ib = Instant.parse(sb);
      return ib.isAfter(ia) ? sb : sa;
    } catch (Exception ignored) {
      return sb.compareTo(sa) >= 0 ? sb : sa;
    }
  }

  private static String shortSha(String s) {
    String t = safe(s).trim();
    return t.length() <= 12 ? t : t.substring(0, 12);
  }

  private static String clip(String s, int max) {
    String t = safe(s).trim();
    return t.length() <= max ? t : t.substring(0, max) + "…";
  }

  private static String safe(String s) {
    return s == null ? "" : s;
  }
}
