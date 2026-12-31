package dev.sayhi.agent.hub.external;

import dev.sayhi.agent.hub.external.ExternalBatchDeliveryPreflightModels.BatchPreflightView;
import dev.sayhi.agent.hub.external.ExternalBatchDeliveryPreflightModels.ComboView;
import dev.sayhi.agent.hub.external.ExternalBatchDeliveryPreflightModels.TicketView;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.EvidenceItem;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.PreflightReport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * SH-19 批量交付前互相影响只读预检。
 *
 * <p>严格边界：
 * <ul>
 *   <li>逐单复用 SH-08 单单交付预检服务与同一本机授权（项目登记、工单归属、启用状态）；</li>
 *   <li>不修改、不重写、不替代原有单单判断逻辑，仅读取其结构化结论；</li>
 *   <li>不执行保存、审批、合并、推送或任何 Git 写入，不访问远端；</li>
 *   <li>不回显原始报告、凭证、绝对路径或会话，仅输出白名单精简字段；</li>
 *   <li>任何阻断、输入错误或无法判断均不得显示成功。</li>
 * </ul>
 */
@Service
public class ExternalBatchDeliveryPreflightService {

  /** 与本机 Hub 现有工单/项目标识规则保持一致的精确格式。 */
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

  private static final Pattern SAFE_BRANCH = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$");
  private static final Pattern HEX_SHA = Pattern.compile("^[a-fA-F0-9]{7,64}$");
  private static final Pattern SHA256_HEX = Pattern.compile("^[a-fA-F0-9]{64}$");
  private static final Pattern HUNK_HEADER =
      Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@");

  private static final int MIN_TICKETS = 2;
  private static final int MAX_TICKETS = 8;
  /** 输入非法时仍按位置完整列出的硬上限；超过即整单拒绝，不做截断展示。 */
  private static final int MAX_PROVIDED_TICKETS = 64;
  private static final int MAX_REASONS_PER_TICKET = 8;
  private static final int MAX_EVIDENCE_ITEMS = 8;
  private static final int MAX_FILES_PER_COMBO = 10;
  private static final int MAX_PATH_CHARS = 160;
  private static final int MAX_PATCH_LINES = 200_000;

  private static final String UNKNOWN = "未知";
  private static final String INVALID_TICKET_LABEL = "（非法或缺失编号）";
  private static final String INVALID_PROJECT_LABEL = "（未提供或非法项目标识）";
  private static final String READ_ONLY_STATEMENT =
      "本接口仅执行只读检查，未执行保存、审批、合并、推送或任何 Git 写入；"
          + "无阻断仅代表未发现所列问题，未验证合入、编译或远端状态。";

  private final ExternalDeliveryPreflightService preflightService;
  private final ExternalHubService hubService;

  @Autowired
  public ExternalBatchDeliveryPreflightService(
      ExternalDeliveryPreflightService preflightService, ExternalHubService hubService) {
    this.preflightService = preflightService;
    this.hubService = hubService;
  }

  /**
   * 对同一项目的 2 至 8 个不同工单按输入顺序执行只读预检。
   *
   * @param projectId 明确项目标识
   * @param ticketIds 用户提供的工单编号，按输入顺序，不去重、不裁剪
   */
  public BatchPreflightView batchPreflight(String projectId, List<String> ticketIds) {
    // 授权前置：外部工作台未启用或项目未获本机授权时，一律以 403 拦截，
    // 不得降级为业务视图或 200 OK（与现有外部工作台保持相同的拦截语义）。
    requireLocalAuthorization(projectId);

    int provided = ticketIds == null ? 0 : ticketIds.size();
    if (provided > MAX_PROVIDED_TICKETS) {
      // 超限请求整单拒绝，避免为防响应膨胀而静默截断已提供位置。
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "工单编号数量过多（"
              + provided
              + " 个），超过本接口可完整列出的上限 "
              + MAX_PROVIDED_TICKETS
              + " 个，请减少后重新发起");
    }

    String checkedAt = Instant.now().toString();
    List<String> inputIssues = validateInput(projectId, ticketIds);
    String projectLabel = isValidId(projectId) ? projectId : INVALID_PROJECT_LABEL;

    if (!inputIssues.isEmpty()) {
      return invalidInputView(checkedAt, projectLabel, inputIssues, ticketIds);
    }

    List<TicketEval> evals = new ArrayList<>(ticketIds.size());
    for (int i = 0; i < ticketIds.size(); i++) {
      evals.add(evaluateTicket(projectId, ticketIds.get(i), i + 1));
    }

    List<ComboView> combos = buildCombos(evals);
    List<TicketView> tickets = new ArrayList<>(evals.size());
    int blockedTickets = 0;
    for (TicketEval eval : evals) {
      tickets.add(eval.view());
      if (!eval.reasons().isEmpty()) {
        blockedTickets += 1;
      }
    }

    boolean blocked = blockedTickets > 0 || !combos.isEmpty();
    String conclusion =
        blocked
            ? "存在阻断项：" + blockedTickets + " 张工单存在单单问题，" + combos.size() + " 组工单组合需人工核对"
            : "未发现所列问题（未验证合入、编译或远端状态）";
    List<String> nextSteps =
        blocked
            ? List.of(
                "请先人工核对上述阻断工单与工单组合，在问题处理前不要执行批量合并",
                "如需放行，请按各单单预检结论与重叠文件逐项确认后再决定合并顺序")
            : List.of("未发现所列问题，但仍需人工按各单单预检结论核对后再决定是否合并");

    return new BatchPreflightView(
        checkedAt,
        projectLabel,
        blocked,
        conclusion,
        READ_ONLY_STATEMENT,
        List.of(),
        List.copyOf(tickets),
        List.copyOf(combos),
        nextSteps);
  }

  // ---------------------------------------------------------------- 输入校验

  /**
   * 与现有外部工作台相同的本机授权前置校验。
   *
   * <p>外部工作台未启用、或项目未在当前外部工作台授权范围内时，一律以 HTTP 403 拦截并原样抛出，
   * 不得降级为业务视图或 200 OK；项目标识缺失或格式非法时无法判定项目授权，仍先校验启用状态。
   */
  private void requireLocalAuthorization(String projectId) {
    if (!hubService.isEnabled()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "外部工作台未启用，未获本机授权");
    }
    if (isValidId(projectId) && !hubService.isAllowedProject(projectId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该项目未在当前外部工作台授权范围内");
    }
  }

  /** 按位置列出全部可识别问题；不裁剪、不去重，不回显非法原值。 */
  private List<String> validateInput(String projectId, List<String> ticketIds) {
    List<String> issues = new ArrayList<>();
    if (blank(projectId)) {
      issues.add("缺少项目标识");
    } else if (!isValidId(projectId)) {
      issues.add("项目标识格式非法");
    }

    if (ticketIds == null || ticketIds.isEmpty()) {
      issues.add("缺少工单编号（需提供 " + MIN_TICKETS + " 至 " + MAX_TICKETS + " 个）");
      return issues;
    }
    if (ticketIds.size() < MIN_TICKETS || ticketIds.size() > MAX_TICKETS) {
      issues.add(
          "工单编号数量为 " + ticketIds.size() + "，需为 " + MIN_TICKETS + " 至 " + MAX_TICKETS + " 个");
    }

    Map<String, Integer> firstSeen = new LinkedHashMap<>();
    for (int i = 0; i < ticketIds.size(); i++) {
      String id = ticketIds.get(i);
      int position = i + 1;
      if (blank(id)) {
        issues.add("第 " + position + " 个工单编号为空");
        continue;
      }
      if (!isValidId(id)) {
        issues.add("第 " + position + " 个工单编号格式非法");
        continue;
      }
      Integer previous = firstSeen.putIfAbsent(id, position);
      if (previous != null) {
        issues.add("第 " + position + " 个工单编号与第 " + previous + " 个重复");
      }
    }
    return issues;
  }

  /** 输入非法时不执行任何预检；每个已提供位置仍按顺序输出一条阻断条目（不做截断）。 */
  private BatchPreflightView invalidInputView(
      String checkedAt, String projectLabel, List<String> inputIssues, List<String> ticketIds) {
    List<TicketView> tickets = new ArrayList<>();
    int provided = ticketIds == null ? 0 : ticketIds.size();
    for (int i = 0; i < provided; i++) {
      String id = ticketIds.get(i);
      tickets.add(
          new TicketView(
              i + 1,
              isValidId(id) ? id : INVALID_TICKET_LABEL,
              "输入不合法，未执行预检",
              List.of("该位置的工单编号为空、格式非法、重复，或本次输入整体不满足要求"),
              UNKNOWN,
              UNKNOWN,
              UNKNOWN,
              "请修正输入后重新发起批量预检"));
    }
    List<String> issues = new ArrayList<>(inputIssues);
    return new BatchPreflightView(
        checkedAt,
        projectLabel,
        true,
        "输入不合法，未执行预检；共 " + issues.size() + " 项输入问题",
        READ_ONLY_STATEMENT,
        List.copyOf(issues),
        List.copyOf(tickets),
        List.of(),
        List.of("请按位置修正输入后重新发起；本次未对任何工单执行预检"));
  }

  // ---------------------------------------------------------------- 单单评估

  private TicketEval evaluateTicket(String projectId, String ticketId, int position) {
    PreflightReport report;
    try {
      report = preflightService.preflight(projectId, ticketId);
    } catch (ResponseStatusException e) {
      // 403 属本机授权拦截（外部工作台未启用、项目未获授权、越界或符号链接），
      // 必须原样抛出保持 HTTP 403 语义，绝不降级为 200 OK 的业务响应体。
      if (isForbidden(e.getStatusCode())) {
        throw e;
      }
      return failedTicket(ticketId, position, mapFailure(e.getStatusCode()));
    } catch (RuntimeException e) {
      return failedTicket(ticketId, position, "单单预检执行失败（内部错误）");
    }
    if (report == null) {
      return failedTicket(ticketId, position, "单单预检未返回结果");
    }

    List<String> reasons = new ArrayList<>();
    boolean included =
        ExternalDeliveryPreflightModels.VERDICT_INCLUDED.equals(report.verdict())
            || ExternalDeliveryPreflightModels.CONTENT_INCLUDED.equals(report.contentVerdict());
    if (included) {
      reasons.add("当前主线已包含该单变更（已合入），需人工确认是否仍需合并");
    }
    if (!report.allowDelivery()) {
      reasons.add("单单预检未放行（结论：" + safeLabel(report.verdictLabel()) + "）");
    }
    if (ExternalDeliveryPreflightModels.CONTENT_CONFLICT.equals(report.contentVerdict())) {
      reasons.add("隔离内容比对存在冲突（" + safeLabel(report.contentVerdictLabel()) + "）");
    }
    if (ExternalDeliveryPreflightModels.CONTENT_UNCHECKED.equals(report.contentVerdict())) {
      reasons.add("隔离内容比对未完成，无法判断是否可合入");
    }

    String evidenceIssue = summarizeEvidence(report.evidences());
    if (!evidenceIssue.isEmpty()) {
      reasons.add(evidenceIssue);
    }

    String branch = safeBranch(report.targetBranch());
    String mainSha = safeSha(report.currentMainSha());
    if (branch.isEmpty() || mainSha.isEmpty()) {
      reasons.add("未能解析目标分支或当前主线，无法参与跨单一致性判断");
    }

    Map<String, String> paths = null;
    if (finalPatchVerified(report)) {
      // 二次读取补丁文本后必须复核字节 SHA-256 与预检证据一致，避免检查与使用之间的补丁替换。
      PatchRead read = loadVerifiedPatchText(projectId, ticketId, report.patchSha256());
      if (!read.issue().isEmpty()) {
        reasons.add(read.issue());
      } else {
        paths = collectPatchPaths(read.text());
      }
    }
    if (paths == null) {
      reasons.add("无法取得可信的变更相对路径，未参与路径交集判断");
    }

    List<String> capped = capReasons(reasons);
    TicketView view =
        new TicketView(
            position,
            ticketId,
            capped.isEmpty() ? "未发现所列问题" : "存在阻断项（" + capped.size() + " 项）",
            capped,
            shortSha(report.patchSha256()),
            shortSha(report.baselineSha()),
            mainlineLabel(branch, mainSha),
            capped.isEmpty()
                ? "未发现阻断项，仍需人工按单单预检结论核对"
                : "请人工核对该工单的单单预检结论，暂勿纳入批量合并");
    return new TicketEval(ticketId, branch, mainSha, paths, capped, view);
  }

  private TicketEval failedTicket(String ticketId, int position, String reason) {
    List<String> reasons = List.of(reason);
    TicketView view =
        new TicketView(
            position,
            ticketId,
            "存在阻断项（1 项）",
            reasons,
            UNKNOWN,
            UNKNOWN,
            UNKNOWN,
            "请人工确认该工单在本地 Hub 的登记与状态后重新发起");
    return new TicketEval(ticketId, "", "", null, reasons, view);
  }

  /** 仅使用证据项的固定中文标签与状态，不回显证据取值与明细。 */
  private static String summarizeEvidence(List<EvidenceItem> evidences) {
    if (evidences == null || evidences.isEmpty()) {
      return "证据链缺失，无法核对";
    }
    List<String> failed = new ArrayList<>();
    int total = 0;
    for (EvidenceItem item : evidences) {
      if (item == null) continue;
      if (ExternalDeliveryPreflightModels.EVIDENCE_PASS.equals(item.status())) continue;
      total += 1;
      if (failed.size() < MAX_EVIDENCE_ITEMS) {
        failed.add(safeLabel(item.label()) + "（" + evidenceStatusLabel(item) + "）");
      }
    }
    if (total == 0) {
      return "";
    }
    StringBuilder sb = new StringBuilder("证据链未全部通过：").append(String.join("、", failed));
    if (total > failed.size()) {
      sb.append(" 等 ").append(total).append(" 项");
    }
    return sb.toString();
  }

  private static String evidenceStatusLabel(EvidenceItem item) {
    String label = item.statusLabel();
    if (label != null && !label.isBlank()) {
      return label.trim();
    }
    return switch (item.status() == null ? "" : item.status()) {
      case ExternalDeliveryPreflightModels.EVIDENCE_MISSING -> "缺失";
      case ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH -> "失配";
      case ExternalDeliveryPreflightModels.EVIDENCE_INVALID -> "无效";
      case ExternalDeliveryPreflightModels.EVIDENCE_FAILED -> "失败";
      default -> "未知";
    };
  }

  /** 仅当最终补丁证据通过（字节摘要与清单一致）时，才允许使用补丁路径。 */
  private static boolean finalPatchVerified(PreflightReport report) {
    List<EvidenceItem> evidences = report.evidences();
    if (evidences == null) return false;
    for (EvidenceItem item : evidences) {
      if (item != null
          && "finalPatch".equals(item.key())
          && ExternalDeliveryPreflightModels.EVIDENCE_PASS.equals(item.status())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isForbidden(HttpStatusCode code) {
    return code != null && code.value() == HttpStatus.FORBIDDEN.value();
  }

  /**
   * 二次读取补丁文本并复核字节 SHA-256。
   *
   * <p>只有二次读取文本的字节摘要与预检证据中的 {@code patchSha256} 完全一致时才返回文本；
   * 缺失、读取失败或摘要不一致一律按路径不可信处理（返回空文本并给出原因），不参与路径交集判断。
   */
  private PatchRead loadVerifiedPatchText(
      String projectId, String ticketId, String expectedSha256) {
    String expected = expectedSha256 == null ? "" : expectedSha256.trim();
    if (!SHA256_HEX.matcher(expected).matches()) {
      return new PatchRead(null, "预检证据缺少可用的补丁字节摘要，变更路径不可信");
    }
    String patchText;
    try {
      patchText = hubService.loadPreflightInput(projectId, ticketId).patchText();
    } catch (ResponseStatusException e) {
      if (isForbidden(e.getStatusCode())) {
        throw e; // 本机授权拦截保持原样抛出
      }
      return new PatchRead(null, "二次读取补丁失败，变更路径不可信");
    } catch (RuntimeException e) {
      return new PatchRead(null, "二次读取补丁失败，变更路径不可信");
    }
    if (patchText == null) {
      return new PatchRead(null, "二次读取补丁为空，变更路径不可信");
    }
    String actual = sha256Hex(patchText.getBytes(StandardCharsets.UTF_8));
    if (!expected.equalsIgnoreCase(actual)) {
      return new PatchRead(null, "二次读取的补丁字节摘要与预检证据不一致，变更路径不可信");
    }
    return new PatchRead(patchText, "");
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static String mapFailure(HttpStatusCode code) {
    if (code == null) {
      return "单单预检执行失败";
    }
    int value = code.value();
    // 403 已在 evaluateTicket 中原样抛出以保持授权拦截语义，此处不再降级为业务结论。
    if (value == 400) return "工单或项目标识非法";
    if (value == 404) return "工单未登记或不属于该项目";
    if (value == 409) return "项目或环境已变更";
    if (value >= 500) return "单单预检服务不可用";
    return "单单预检执行失败";
  }

  // ---------------------------------------------------------------- 路径提取

  /**
   * 从统一 diff 文本提取仓库相对路径（键为大小写不敏感归一化形式，值为首个展示形式）。
   *
   * <p>重命名同时纳入原路径与新路径；任何无法可靠还原或非仓库相对形式的路径一律视为不可用，
   * 绝不带病参与交集判断。
   *
   * <p>解析规则：
   * <ul>
   *   <li>hunk 正文按 hunk 头声明的行数精确消费，正文里的 {@code ---}/{@code +++} 行不会被误判为文件头；</li>
   *   <li>不含 {@code diff --git} 头的多文件 unified diff 同样逐个提取全部文件头，不只取首个文件；</li>
   *   <li>文件头以 {@code ---}/{@code +++} 相邻配对为证据，说明文本中未配对的 {@code ---} 行
   *       （如 {@code git format-patch} 头部分隔行）不会被当作文件头；</li>
   *   <li>hunk 头无法解析、正文行数与 hunk 头不一致或补丁在 hunk 中途截断时，一律按不可靠处理。</li>
   * </ul>
   */
  private static Map<String, String> collectPatchPaths(String patchText) {
    if (patchText == null || patchText.isBlank()) {
      return null;
    }
    List<String> lines =
        ExternalDeliveryPreflightService.splitLines(
            ExternalDeliveryPreflightService.normEol(patchText));
    if (lines.size() > MAX_PATCH_LINES) {
      return null; // 超出扫描上限，按无法判断处理
    }
    Map<String, String> paths = new LinkedHashMap<>();
    boolean inGitHeader = false; // 已见到 diff --git 且尚未进入 hunk
    int hunkOld = 0; // 当前 hunk 尚未消费的旧侧行数
    int hunkNew = 0; // 当前 hunk 尚未消费的新侧行数
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);

      if (hunkOld > 0 || hunkNew > 0) {
        // hunk 正文：按 hunk 头声明的行数精确消费，避免把正文中的 ---/+++ 行误判为文件头。
        if (line.startsWith("\\")) {
          continue; // "\ No newline at end of file"
        }
        if (line.startsWith(" ")) {
          hunkOld -= 1;
          hunkNew -= 1;
        } else if (line.startsWith("-")) {
          hunkOld -= 1;
        } else if (line.startsWith("+")) {
          hunkNew -= 1;
        } else {
          return null; // 正文行与 hunk 头不一致，无法可靠还原路径
        }
        if (hunkOld < 0 || hunkNew < 0) {
          return null;
        }
        if (hunkOld == 0 && hunkNew == 0) {
          inGitHeader = false;
        }
        continue;
      }

      if (line.startsWith("diff --git ")) {
        String[] pair = parseDiffGitPair(line);
        if (pair == null) {
          return null;
        }
        // parseDiffGitPair 已各剥离一次 a/ 与 b/ 前缀，此处不得再次剥离。
        if (!addPath(paths, pair[0], null) || !addPath(paths, pair[1], null)) {
          return null;
        }
        inGitHeader = true;
        continue;
      }

      if (line.startsWith("@@")) {
        int[] counts = parseHunkCounts(line);
        if (counts == null) {
          return null; // hunk 头无法解析，无法可靠区分正文与文件头
        }
        hunkOld = counts[0];
        hunkNew = counts[1];
        inGitHeader = false;
        continue;
      }

      if (line.startsWith("--- ")) {
        String next = i + 1 < lines.size() ? lines.get(i + 1) : null;
        if (next == null || !next.startsWith("+++ ")) {
          if (inGitHeader) {
            return null; // git 头区间内的 --- 行未配对，无法可靠还原
          }
          continue; // 说明文本中的 --- 行（如 format-patch 头部）不是文件头
        }
        // ---/+++ 相邻配对即视为文件头：覆盖不含 diff --git 头的多文件 unified diff。
        if (!addPath(paths, cutHeaderValue(line.substring(4)), "a/")) return null;
        if (!addPath(paths, cutHeaderValue(next.substring(4)), "b/")) return null;
        i += 1; // 已消费配对的 +++ 行
        continue;
      }

      if (line.startsWith("+++ ")) {
        if (inGitHeader && !addPath(paths, cutHeaderValue(line.substring(4)), "b/")) return null;
        continue; // 孤立的 +++ 行不是文件头
      }

      if (inGitHeader) {
        if (line.startsWith("rename from ")) {
          if (!addPath(paths, line.substring("rename from ".length()), null)) return null;
        } else if (line.startsWith("rename to ")) {
          if (!addPath(paths, line.substring("rename to ".length()), null)) return null;
        }
      }
    }
    if (hunkOld > 0 || hunkNew > 0) {
      return null; // 补丁在 hunk 中途截断，路径集合不可靠
    }
    return paths.isEmpty() ? null : paths;
  }

  /** 解析 hunk 头声明的新旧两侧行数；无法解析时返回 {@code null}。 */
  private static int[] parseHunkCounts(String line) {
    Matcher m = HUNK_HEADER.matcher(line);
    if (!m.find()) {
      return null;
    }
    int oldCount = m.group(2) == null ? 1 : parseCount(m.group(2));
    int newCount = m.group(4) == null ? 1 : parseCount(m.group(4));
    if (oldCount < 0 || newCount < 0) {
      return null;
    }
    return new int[] {oldCount, newCount};
  }

  private static int parseCount(String digits) {
    try {
      long value = Long.parseLong(digits);
      return value < 0 || value > Integer.MAX_VALUE ? -1 : (int) value;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /**
   * 解析 {@code diff --git a/旧 b/新}；含引号转义、缺少前缀或分隔位置有歧义时按不可靠处理。
   *
   * <p>Git 对含普通 ASCII 空格的路径默认不加双引号，路径本身可能包含 {@code " b/"}；
   * 出现多处候选分隔位置时无法可靠还原，一律返回 {@code null} 保守阻断。
   */
  private static String[] parseDiffGitPair(String line) {
    String rest = line.substring("diff --git ".length()).trim();
    if (rest.isEmpty() || rest.indexOf('"') >= 0) {
      return null;
    }
    int idx = rest.indexOf(" b/");
    if (idx <= 0) {
      return null;
    }
    if (rest.indexOf(" b/", idx + 1) >= 0) {
      return null; // 多处 " b/" 候选分隔位置，存在歧义
    }
    String oldPart = rest.substring(0, idx).trim();
    String newPart = rest.substring(idx + 1).trim();
    if (!oldPart.startsWith("a/") || !newPart.startsWith("b/")) {
      return null;
    }
    return new String[] {oldPart.substring(2), newPart.substring(2)};
  }

  private static String cutHeaderValue(String raw) {
    String value = raw == null ? "" : raw;
    int tab = value.indexOf('\t');
    return tab >= 0 ? value.substring(0, tab) : value;
  }

  /**
   * 校验并登记一个路径。
   *
   * <p>仅采信唯一规范形式：含反斜杠、引号转义、{@code ./} 前缀、重复分隔符或内部 {@code ..} 段的
   * 路径一律拒绝（返回 {@code false} 触发整体阻断），避免等价相对路径生成不同键而漏判交集。
   */
  private static boolean addPath(Map<String, String> paths, String raw, String prefix) {
    if (raw == null) {
      return false;
    }
    String path = raw.trim();
    if (path.isEmpty() || path.indexOf('"') >= 0 || path.indexOf('\\') >= 0) {
      return false; // 引号转义或含反斜杠的路径无法可靠还原
    }
    if ("/dev/null".equals(path) || "dev/null".equals(path)) {
      return true; // 新增或删除文件的对端占位
    }
    if (prefix != null && path.startsWith(prefix)) {
      path = path.substring(prefix.length());
    }
    if ("dev/null".equals(path)) {
      return true; // 剥离 a/ b/ 前缀后的对端占位
    }
    if (!isCanonicalRepoRelativePath(path)) {
      return false; // 绝对路径、越界路径或非规范相对路径一律不采信、不回显
    }
    String key = path.toLowerCase(Locale.ROOT);
    paths.putIfAbsent(key, path);
    return true;
  }

  /** 仅接受规范的仓库相对路径：拒绝绝对路径、空段、{@code .}/{@code ..} 段与 {@code .git} 段。 */
  private static boolean isCanonicalRepoRelativePath(String path) {
    if (path == null
        || path.isEmpty()
        || path.indexOf('\\') >= 0
        || !ExternalDeliveryPreflightService.isSafeRepoRelativePath(path)) {
      return false;
    }
    // 显式复核规范形式，不依赖外部实现的差异：重复分隔符、./ 前缀与内部 .. 段一律拒绝。
    for (String seg : path.split("/", -1)) {
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
        return false;
      }
    }
    return true;
  }

  // ---------------------------------------------------------------- 组合判断

  private static List<ComboView> buildCombos(List<TicketEval> evals) {
    List<ComboView> combos = new ArrayList<>();

    Set<String> branches = new LinkedHashSet<>();
    Set<String> mains = new LinkedHashSet<>();
    for (TicketEval eval : evals) {
      if (!eval.branch().isEmpty()) branches.add(eval.branch());
      if (!eval.mainSha().isEmpty()) mains.add(eval.mainSha());
    }

    if (branches.size() > 1) {
      List<String> ids = new ArrayList<>();
      List<String> details = new ArrayList<>();
      for (TicketEval eval : evals) {
        if (eval.branch().isEmpty()) continue;
        ids.add(eval.ticketId());
        details.add("工单 " + eval.ticketId() + " 目标分支 = " + eval.branch());
      }
      combos.add(
          new ComboView(
              "目标分支不一致",
              List.copyOf(ids),
              List.copyOf(details),
              "请人工确认各单目标分支是否应当一致，分支不一致时不要批量合并"));
    }

    if (mains.size() > 1) {
      List<String> ids = new ArrayList<>();
      List<String> details = new ArrayList<>();
      for (TicketEval eval : evals) {
        if (eval.mainSha().isEmpty()) continue;
        ids.add(eval.ticketId());
        details.add("工单 " + eval.ticketId() + " 当前主线 = " + shortSha(eval.mainSha()));
      }
      combos.add(
          new ComboView(
              "当前主线不一致",
              List.copyOf(ids),
              List.copyOf(details),
              "请人工确认各单是否基于同一实时主线，必要时先同步主线再重新预检"));
    }

    for (int i = 0; i < evals.size(); i++) {
      for (int j = i + 1; j < evals.size(); j++) {
        TicketEval left = evals.get(i);
        TicketEval right = evals.get(j);
        if (left.paths() == null || right.paths() == null) {
          continue; // 路径不可用的工单已在单单层面阻断
        }
        List<String> overlaps = new ArrayList<>();
        for (Map.Entry<String, String> entry : left.paths().entrySet()) {
          if (right.paths().containsKey(entry.getKey())) {
            overlaps.add(entry.getValue());
          }
        }
        if (overlaps.isEmpty()) {
          continue;
        }
        combos.add(
            new ComboView(
                "变更路径交集（大小写不敏感，含重命名原路径）",
                List.of(left.ticketId(), right.ticketId()),
                overlapDetails(overlaps),
                "请人工核对重叠文件的合并顺序与冲突，重叠未处理前不要批量合并"));
      }
    }
    return combos;
  }

  private static List<String> overlapDetails(List<String> overlaps) {
    List<String> details = new ArrayList<>();
    int shown = Math.min(overlaps.size(), MAX_FILES_PER_COMBO);
    for (int i = 0; i < shown; i++) {
      details.add(clipPath(overlaps.get(i)));
    }
    if (overlaps.size() > shown) {
      details.add("…另有 " + (overlaps.size() - shown) + " 个重叠文件未展示");
    }
    return List.copyOf(details);
  }

  // ---------------------------------------------------------------- 工具方法

  private static List<String> capReasons(List<String> reasons) {
    if (reasons.size() <= MAX_REASONS_PER_TICKET) {
      return List.copyOf(reasons);
    }
    List<String> capped = new ArrayList<>(reasons.subList(0, MAX_REASONS_PER_TICKET));
    capped.add("…另有 " + (reasons.size() - MAX_REASONS_PER_TICKET) + " 项原因未展示");
    return List.copyOf(capped);
  }

  private static String clipPath(String path) {
    if (path == null) return "";
    if (path.length() <= MAX_PATH_CHARS) return path;
    return path.substring(0, MAX_PATH_CHARS) + "…（路径过长已截断）";
  }

  private static String mainlineLabel(String branch, String mainSha) {
    if (branch.isEmpty() && mainSha.isEmpty()) return UNKNOWN;
    return (branch.isEmpty() ? UNKNOWN : branch) + " @ " + (mainSha.isEmpty() ? UNKNOWN : shortSha(mainSha));
  }

  private static String safeBranch(String branch) {
    if (branch == null) return "";
    String value = branch.trim();
    return SAFE_BRANCH.matcher(value).matches() ? value : "";
  }

  private static String safeSha(String sha) {
    if (sha == null) return "";
    String value = sha.trim();
    return HEX_SHA.matcher(value).matches() ? value : "";
  }

  private static String shortSha(String sha) {
    String value = safeSha(sha);
    if (value.isEmpty()) return UNKNOWN;
    return value.length() <= 12 ? value.toLowerCase(Locale.ROOT) : value.substring(0, 12).toLowerCase(Locale.ROOT);
  }

  private static String safeLabel(String label) {
    return label == null || label.isBlank() ? UNKNOWN : label.trim();
  }

  private static boolean isValidId(String id) {
    return id != null && ID.matcher(id).matches();
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  /** 单张工单的评估中间结果，供跨单组合判断复用。 */
  private record TicketEval(
      String ticketId,
      String branch,
      String mainSha,
      Map<String, String> paths,
      List<String> reasons,
      TicketView view) {}

  /** 二次读取补丁文本的结果：{@code issue} 非空表示路径不可信，不得参与交集判断。 */
  private record PatchRead(String text, String issue) {}
}
