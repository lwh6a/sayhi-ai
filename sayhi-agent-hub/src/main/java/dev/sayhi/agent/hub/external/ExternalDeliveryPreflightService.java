package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.EvidenceItem;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.FileImpact;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.PreflightReport;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.RelatedCommit;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.WorkspaceOverlap;
import dev.sayhi.agent.tools.SecretRedactor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * SH-08 本地 Hub 只读交付预检服务。
 *
 * <p>严格边界：
 * <ul>
 *   <li>仅处理本地 Hub 已登记且授权的项目与工单；</li>
 *   <li>全程只对目标仓库执行只读查询，内容比对全部在独立临时目录完成并在 finally 清理；</li>
 *   <li>不执行合并、提交、推送、建 PR、部署或改写历史/会话/用量/审批依据；</li>
 *   <li>不泄露本机绝对路径、用户名、主机名、环境变量或凭据；</li>
 *   <li>后端生成唯一一份结构化结果与同源规范中文报告。</li>
 * </ul>
 */
@Service
public class ExternalDeliveryPreflightService {

  private static final String READ_ONLY_STATEMENT =
      "本检查在独立隔离临时目录完成，全程仅对目标仓库执行只读查询，检查前后主线、工作区、未跟踪文件、他人本地改动及远端均保持不变，未改写原有会话、历史、用量或审批依据。";

  private static final Pattern HEX_SHA = Pattern.compile("^[a-f0-9]{40,64}$");
  private static final Pattern SHA256_RE = Pattern.compile("^[a-f0-9]{64}$");
  private static final Pattern SAFE_BRANCH =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$");
  private static final Pattern HUNK_HEADER =
      Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*$");
  private static final Pattern ABS_PATH_RE =
      Pattern.compile("(?i)(?:/(?:Users|home|private|var|tmp|root|etc|opt|Library)/[^\\s'\"`<>|;]+|[A-Z]:\\\\[^\\s'\"`<>|;]+)");
  private static final Pattern AUTH_URL_RE =
      Pattern.compile("(?i)https?://[^/\\s:@]+:[^/\\s@]+@");

  private static final long GIT_TIMEOUT_SECONDS = 15L;
  private static final int MAX_GIT_BYTES = 16 * 1024 * 1024;
  private static final int MAX_LOG_COMMITS = 120;
  private static final DateTimeFormatter CN_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

  private final ExternalHubService hubService;
  private final ExternalAutonomyService autonomyService;
  private final String configuredGitBin;

  @Autowired
  public ExternalDeliveryPreflightService(
      ExternalHubService hubService,
      @Autowired(required = false) ExternalAutonomyService autonomyService,
      @Value("${sayhi.hub.preflight.git-bin:}") String configuredGitBin) {
    this.hubService = hubService;
    this.autonomyService = autonomyService;
    this.configuredGitBin = configuredGitBin == null ? "" : configuredGitBin.trim();
  }

  public PreflightReport preflight(String projectId, String runId) {
    ExternalHubService.PreflightInput input = hubService.loadPreflightInput(projectId, runId);
    String checkedAt = Instant.now().toString();
    String projectName =
        blank(input.project().name()) ? input.project().projectId() : input.project().name();
    String runTitle = sanitize(text(input.manifest(), "title"), null);
    String shortRunId = shortSha(runId);

    String gitBin = resolveGitBin();
    Path repoRoot = resolveRepoRoot(input.projectJson());
    String targetBranch = resolveTargetBranch(input, repoRoot, gitBin);
    String baselineSha = resolveBaselineSha(input);

    // 1) 项目、目标分支、开发基线、当前主线（实时解析，绝不读旧缓存）
    List<EvidenceItem> evidences = new ArrayList<>(8);
    List<String> blockingReasons = new ArrayList<>();
    List<String> warnings = new ArrayList<>();

    String manifestNamespace = text(input.manifest(), "namespace").trim();
    boolean namespaceInvalid = !manifestNamespace.isEmpty() && !"external".equalsIgnoreCase(manifestNamespace);

    boolean repoValid = repoRoot != null && !gitBin.isEmpty() && isValidGitRepo(gitBin, repoRoot);
    if (namespaceInvalid) {
      evidences.add(
          evidence(
              "project",
              "项目",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              projectName + " (" + projectId + ")",
              "",
              "清单命名空间为 " + manifestNamespace + "，非外部工单命名空间（外部工单与内部流程严禁混用）"));
    } else if (!repoValid) {
      String reason =
          gitBin.isEmpty()
              ? "本机未找到可用的 Git 可执行程序，无法实时核对仓库"
              : (repoRoot == null ? "已登记项目缺少有效的仓库根目录配置" : "项目登记仓库不可只读访问或非有效 Git 仓库");
      evidences.add(
          evidence(
              "project",
              "项目",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              projectName + " (" + projectId + ")",
              "",
              reason));
    } else {
      String extId = input.project().externalId();
      String val =
          projectName
              + " ("
              + projectId
              + ")"
              + (blank(extId) ? "" : " · 外部标识 " + sanitize(extId, repoRoot));
      evidences.add(
          evidence(
              "project",
              "项目",
              ExternalDeliveryPreflightModels.EVIDENCE_PASS,
              val,
              "",
              "已通过本地 Hub 项目登记与外部工单归属校验，仓库可只读访问"));
    }

    String currentMainSha = "";
    boolean targetBranchValid = false;
    if (blank(targetBranch) || !isSafeBranchName(targetBranch)) {
      evidences.add(
          evidence(
              "targetBranch",
              "目标分支",
              ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
              blank(targetBranch) ? "未声明" : sanitize(targetBranch, repoRoot),
              "",
              "未能解析合法的目标分支名"));
    } else if (!repoValid) {
      evidences.add(
          evidence(
              "targetBranch",
              "目标分支",
              ExternalDeliveryPreflightModels.EVIDENCE_FAILED,
              targetBranch,
              "",
              "仓库不可只读访问，无法核实目标分支是否存在"));
    } else {
      GitResult branchRef =
          runGit(gitBin, repoRoot, "rev-parse", "--verify", "--quiet", "refs/heads/" + targetBranch);
      if (branchRef.ok() && HEX_SHA.matcher(branchRef.stdout().trim().toLowerCase(Locale.ROOT)).matches()) {
        targetBranchValid = true;
        currentMainSha = branchRef.stdout().trim().toLowerCase(Locale.ROOT);
        evidences.add(
            evidence(
                "targetBranch",
                "目标分支",
                ExternalDeliveryPreflightModels.EVIDENCE_PASS,
                targetBranch,
                "",
                "本地目标分支 refs/heads/" + targetBranch + " 存在且可实时解析"));
      } else {
        evidences.add(
            evidence(
                "targetBranch",
                "目标分支",
                ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
                targetBranch,
                "",
                "本地仓库未找到目标分支 refs/heads/" + targetBranch));
      }
    }

    boolean baselineValid = false;
    boolean baselineIsAncestor = false;
    int commitsAhead = -1;
    if (blank(baselineSha)) {
      evidences.add(
          evidence(
              "baseline",
              "开发基线",
              ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
              "缺失",
              "",
              "缺少开发基线提交记录（未在隔离副本元数据或清单中查到 baseRevision）"));
    } else if (!HEX_SHA.matcher(baselineSha).matches()) {
      evidences.add(
          evidence(
              "baseline",
              "开发基线",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              sanitize(baselineSha, repoRoot),
              "",
              "开发基线提交哈希格式非法"));
    } else if (!repoValid) {
      evidences.add(
          evidence(
              "baseline",
              "开发基线",
              ExternalDeliveryPreflightModels.EVIDENCE_FAILED,
              shortSha(baselineSha),
              "",
              "仓库不可只读访问，无法核对基线提交是否存在"));
    } else {
      GitResult baseObj = runGit(gitBin, repoRoot, "cat-file", "-t", baselineSha);
      if (!baseObj.ok() || !"commit".equals(baseObj.stdout().trim())) {
        evidences.add(
            evidence(
                "baseline",
                "开发基线",
                ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
                shortSha(baselineSha),
                "",
                "本地仓库中不存在该开发基线提交对象"));
      } else {
        baselineValid = true;
        if (targetBranchValid) {
          GitResult anc =
              runGit(gitBin, repoRoot, "merge-base", "--is-ancestor", baselineSha, currentMainSha);
          baselineIsAncestor = anc.ok();
          if (baselineIsAncestor) {
            GitResult cnt =
                runGit(gitBin, repoRoot, "rev-list", "--count", baselineSha + ".." + currentMainSha);
            if (cnt.ok()) {
              try {
                commitsAhead = Integer.parseInt(cnt.stdout().trim());
              } catch (NumberFormatException ignored) {
                commitsAhead = -1;
              }
            }
            String relNote =
                baselineSha.equals(currentMainSha)
                    ? "开发基线与当前实时主线一致（领先 0 个提交）"
                    : "开发基线位于当前主线历史中，主线已前进 " + (commitsAhead >= 0 ? commitsAhead : "若干") + " 个提交";
            evidences.add(
                evidence(
                    "baseline",
                    "开发基线",
                    ExternalDeliveryPreflightModels.EVIDENCE_PASS,
                    shortSha(baselineSha),
                    "",
                    relNote));
          } else {
            evidences.add(
                evidence(
                    "baseline",
                    "开发基线",
                    ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
                    shortSha(baselineSha),
                    "",
                    "开发基线不是当前实时主线 " + shortSha(currentMainSha) + " 的祖先提交（目标分支可能已变基或分叉）"));
          }
        } else {
          evidences.add(
              evidence(
                  "baseline",
                  "开发基线",
                  ExternalDeliveryPreflightModels.EVIDENCE_PASS,
                  shortSha(baselineSha),
                  "",
                  "开发基线提交存在，但因目标分支不可解析尚未核对祖先关系"));
        }
      }
    }

    if (targetBranchValid) {
      String mainDetail =
          baselineValid && baselineIsAncestor
              ? (baselineSha.equals(currentMainSha)
                  ? "实时解析目标分支 HEAD，与开发基线一致"
                  : "实时解析目标分支 HEAD（较开发基线前进 " + (commitsAhead >= 0 ? commitsAhead : "若干") + " 个提交，未依赖旧状态或提交说明）")
              : "已实时解析目标分支 HEAD";
      evidences.add(
          evidence(
              "currentMain",
              "当前主线",
              ExternalDeliveryPreflightModels.EVIDENCE_PASS,
              targetBranch + " @ " + shortSha(currentMainSha),
              "",
              mainDetail));
      if (baselineValid && !baselineSha.equals(currentMainSha)) {
        warnings.add(
            "目标分支 "
                + targetBranch
                + " 已从开发基线 "
                + shortSha(baselineSha)
                + " 前进到 "
                + shortSha(currentMainSha)
                + (commitsAhead >= 0 ? "（+" + commitsAhead + " 个提交）" : "")
                + "，本次预检已按实时主线内容逐文件核对。");
      }
    } else {
      evidences.add(
          evidence(
              "currentMain",
              "当前主线",
              ExternalDeliveryPreflightModels.EVIDENCE_FAILED,
              "无法实时解析",
              "",
              "未能实时读取目标分支当前 HEAD，禁止依据历史快照或旧状态推断"));
    }

    // 2) 最终补丁、独立复核、本人有效决定（严禁内外混用）、编译摘要（零伪造）
    String finalPatchSha = "";
    boolean patchDigestOk = false;
    List<ParsedFilePatch> verifiedPatches = List.of();
    if (blank(input.manifestPatchSha256())) {
      evidences.add(
          evidence(
              "finalPatch",
              "最终补丁",
              ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
              "缺失",
              "",
              "工单清单中缺少最终补丁产物"));
    } else if (input.patchText() == null || blank(input.actualPatchSha256())) {
      evidences.add(
          evidence(
              "finalPatch",
              "最终补丁",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              shortSha(input.manifestPatchSha256()),
              input.manifestPatchSha256(),
              "补丁产物文件缺失、文件名非法或不可读取"));
    } else if (!input.manifestPatchSha256().equalsIgnoreCase(input.actualPatchSha256())) {
      finalPatchSha = input.actualPatchSha256();
      evidences.add(
          evidence(
              "finalPatch",
              "最终补丁",
              ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
              shortSha(input.actualPatchSha256()) + " ≠ 清单 " + shortSha(input.manifestPatchSha256()),
              input.actualPatchSha256(),
              "补丁文件实时摘要已变更，与清单登记摘要不一致，必须停止放行并重新复核审批"));
    } else {
      finalPatchSha = input.actualPatchSha256();
      patchDigestOk = true;
      verifiedPatches = parseUnifiedPatch(input.patchText());
      int fileCount =
          verifiedPatches.isEmpty()
              ? ExternalDiffParser.extractAllFiles(input.patchText()).size()
              : verifiedPatches.size();
      evidences.add(
          evidence(
              "finalPatch",
              "最终补丁",
              ExternalDeliveryPreflightModels.EVIDENCE_PASS,
              shortSha(finalPatchSha) + " · " + fileCount + " 个文件",
              finalPatchSha,
              "实时复算补丁字节 SHA-256 与清单登记一致"));
    }

    ReviewEval reviewEval = evaluateIndependentReview(input, finalPatchSha, patchDigestOk, repoRoot);
    evidences.add(reviewEval.item());

    DecisionEval decisionEval =
        evaluateHumanDecision(input, finalPatchSha, reviewEval.reviewSha(), reviewEval.passed(), repoRoot);
    evidences.add(decisionEval.item());

    EvidenceItem compileEvidence = evaluateCompileSummary(input, finalPatchSha, reviewEval.reviewSha(), repoRoot);
    evidences.add(compileEvidence);

    // 3) 隔离环境内容比对（仅在命名空间合法且补丁字节通过 SHA-256 校验后执行，严禁依据未校验补丁判为已包含）
    List<FileImpact> fileImpacts = new ArrayList<>();
    List<FileImpact> sharedFiles = new ArrayList<>();
    List<RelatedCommit> relatedCommits = new ArrayList<>();
    List<WorkspaceOverlap> workspaceOverlaps = new ArrayList<>();
    List<String> contentBlockers = new ArrayList<>();
    String contentVerdict = ExternalDeliveryPreflightModels.CONTENT_UNCHECKED;

    if (namespaceInvalid) {
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_UNCHECKED;
      contentBlockers.add("清单命名空间非法（非 external），严禁内外混用，已中止隔离环境内容比对。");
    } else if (!patchDigestOk) {
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_UNCHECKED;
      if (blank(input.manifestPatchSha256())
          || input.patchText() == null
          || blank(input.actualPatchSha256())) {
        contentBlockers.add("最终补丁缺失或不可读，无法执行隔离环境内容比对。");
      } else {
        contentBlockers.add("最终补丁实时摘要与清单登记不一致，严禁依据未通过摘要校验的补丁执行隔离环境内容比对。");
      }
    } else if (input.patchText() != null && !input.patchText().isBlank()) {
      List<ParsedFilePatch> parsedPatches = verifiedPatches;
      if (parsedPatches.isEmpty()) {
        contentVerdict = ExternalDeliveryPreflightModels.CONTENT_CONFLICT;
        contentBlockers.add("最终补丁未解析出有效的统一 diff 文件单元，无法安全应用。");
      } else {
        Set<String> patchPaths = new LinkedHashSet<>();
        for (ParsedFilePatch fp : parsedPatches) {
          if (!blank(fp.newPath())) patchPaths.add(fp.newPath());
          if (!blank(fp.oldPath())) patchPaths.add(fp.oldPath());
        }
        if (repoValid) {
          workspaceOverlaps.addAll(inspectWorkspaceOverlaps(gitBin, repoRoot, patchPaths));
          if (!workspaceOverlaps.isEmpty()) {
            warnings.add(
                "目标仓库当前本地工作区存在 "
                    + workspaceOverlaps.size()
                    + " 处与本补丁路径重叠的未跟踪文件或本地未提交改动；本次预检未触碰这些文件，后续人工操作前请先妥善保护。");
          }
        }

        if (repoValid && targetBranchValid && baselineValid) {
          ComparisonResult cmp =
              compareInIsolatedTempDir(
                  gitBin, repoRoot, baselineSha, currentMainSha, parsedPatches);
          fileImpacts.addAll(cmp.fileImpacts());
          sharedFiles.addAll(cmp.sharedFiles());
          relatedCommits.addAll(cmp.relatedCommits());
          contentVerdict = cmp.contentVerdict();
          contentBlockers.addAll(cmp.blockers());
          warnings.addAll(cmp.warnings());
        } else {
          contentVerdict = ExternalDeliveryPreflightModels.CONTENT_UNCHECKED;
          for (ParsedFilePatch fp : parsedPatches) {
            FileImpact fi =
                new FileImpact(
                    fp.displayPath(),
                    fp.changeType(),
                    changeTypeLabel(fp.changeType()),
                    false,
                    ExternalDeliveryPreflightModels.FILE_UNCHECKED,
                    fileStatusLabel(ExternalDeliveryPreflightModels.FILE_UNCHECKED),
                    fp.hunks().size(),
                    0,
                    List.of(),
                    "因仓库、目标分支或开发基线未能实时核验，无法执行隔离内容比对",
                    "缺少有效的基线与实时主线上下文");
            fileImpacts.add(fi);
          }
          contentBlockers.add("仓库、目标分支或开发基线未能通过实时核验，无法在隔离环境中完成内容比对。");
        }
      }
    } else {
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_UNCHECKED;
      contentBlockers.add("最终补丁缺失或不可读，无法执行隔离环境内容比对。");
    }

    // 4) 综合判定（防重复提交、防摘要变更/冲突/缺失决定误放行、绝不隐藏任何阻断项）
    List<String> evidenceBlockers = new ArrayList<>();
    for (EvidenceItem item : evidences) {
      if (!ExternalDeliveryPreflightModels.EVIDENCE_PASS.equals(item.status())) {
        evidenceBlockers.add(
            "[" + item.label() + " · " + item.statusLabel() + "] " + item.detail());
      }
    }
    boolean allEvidencePass = evidenceBlockers.isEmpty();
    boolean integrityBlocked =
        namespaceInvalid || !patchDigestOk || decisionEval.internalMixDetected();

    String verdict;
    boolean allowDelivery;
    String releaseActionLabel;
    if (integrityBlocked) {
      // 补丁摘要失配/缺失、清单命名空间非法或内外审批混用属于强阻断项，绝不被 VERDICT_INCLUDED 掩盖或降级为提醒
      boolean patchMissingOnly =
          !namespaceInvalid
              && !decisionEval.internalMixDetected()
              && (blank(input.manifestPatchSha256())
                  || input.patchText() == null
                  || blank(input.actualPatchSha256()));
      boolean hasContentConflict =
          ExternalDeliveryPreflightModels.CONTENT_CONFLICT.equals(contentVerdict);
      verdict =
          (hasContentConflict || patchMissingOnly)
              ? ExternalDeliveryPreflightModels.VERDICT_CONFLICT
              : ExternalDeliveryPreflightModels.VERDICT_REAPPROVAL_REQUIRED;
      allowDelivery = false;
      releaseActionLabel = "停止放行";
      blockingReasons.addAll(evidenceBlockers);
      blockingReasons.addAll(contentBlockers);
      if (ExternalDeliveryPreflightModels.CONTENT_INCLUDED.equals(contentVerdict)) {
        String commitList = formatShortCommitList(relatedCommits);
        warnings.add(
            "当前实时主线已包含本补丁内容"
                + (commitList.isEmpty() ? "" : "（对应主线提交：" + commitList + "）")
                + "，但因存在上述强阻断项已停止放行，请先处理内外混用/完整性问题且勿重复合入。");
      }
    } else if (ExternalDeliveryPreflightModels.CONTENT_INCLUDED.equals(contentVerdict)) {
      verdict = ExternalDeliveryPreflightModels.VERDICT_INCLUDED;
      allowDelivery = false;
      releaseActionLabel = "停止放行（主线已包含全部变更，防重复提交）";
      String commitList = formatShortCommitList(relatedCommits);
      blockingReasons.add(
          "当前实时主线已包含本补丁全部文件的实际内容"
              + (commitList.isEmpty() ? "" : "（对应主线提交：" + commitList + "）")
              + "，已停止放行以防止重复合入或重复提交。");
      if (!evidenceBlockers.isEmpty()) {
        for (String eb : evidenceBlockers) {
          warnings.add("归档证据链附注：" + eb);
        }
      }
    } else if (ExternalDeliveryPreflightModels.CONTENT_CONFLICT.equals(contentVerdict)
        || ExternalDeliveryPreflightModels.CONTENT_UNCHECKED.equals(contentVerdict)) {
      verdict = ExternalDeliveryPreflightModels.VERDICT_CONFLICT;
      allowDelivery = false;
      releaseActionLabel = "停止放行";
      blockingReasons.addAll(contentBlockers);
      blockingReasons.addAll(evidenceBlockers);
    } else if (!allEvidencePass) {
      verdict = ExternalDeliveryPreflightModels.VERDICT_REAPPROVAL_REQUIRED;
      allowDelivery = false;
      releaseActionLabel = "停止放行";
      blockingReasons.addAll(evidenceBlockers);
    } else {
      verdict = ExternalDeliveryPreflightModels.VERDICT_APPLICABLE;
      allowDelivery = true;
      releaseActionLabel = "预检通过（仅只读报告，不自动合入）";
    }

    List<String> nextSteps =
        buildNextSteps(
            verdict,
            targetBranch,
            currentMainSha,
            relatedCommits,
            evidences,
            workspaceOverlaps,
            sharedFiles);

    PreflightReport draft =
        new PreflightReport(
            checkedAt,
            projectId,
            projectName,
            runId,
            shortRunId,
            runTitle,
            verdict,
            verdictLabel(verdict),
            contentVerdict,
            contentVerdictLabel(contentVerdict),
            allowDelivery,
            releaseActionLabel,
            targetBranch,
            baselineSha,
            currentMainSha,
            commitsAhead,
            finalPatchSha,
            reviewEval.reviewSha(),
            decisionEval.decisionId(),
            true,
            READ_ONLY_STATEMENT,
            List.copyOf(evidences),
            List.copyOf(relatedCommits),
            List.copyOf(fileImpacts),
            List.copyOf(sharedFiles),
            List.copyOf(workspaceOverlaps),
            List.copyOf(blockingReasons),
            List.copyOf(warnings),
            List.copyOf(nextSteps),
            "");
    String reportText = sanitize(renderChineseReport(draft), repoRoot);
    return new PreflightReport(
        draft.checkedAt(),
        draft.projectId(),
        draft.projectName(),
        draft.runId(),
        draft.shortRunId(),
        draft.runTitle(),
        draft.verdict(),
        draft.verdictLabel(),
        draft.contentVerdict(),
        draft.contentVerdictLabel(),
        draft.allowDelivery(),
        draft.releaseActionLabel(),
        draft.targetBranch(),
        draft.baselineSha(),
        draft.currentMainSha(),
        draft.commitsAhead(),
        draft.patchSha256(),
        draft.reviewSha256(),
        draft.decisionId(),
        draft.readOnlyGuaranteed(),
        draft.readOnlyStatement(),
        draft.evidences(),
        draft.relatedCommits(),
        draft.fileImpacts(),
        draft.sharedFiles(),
        draft.workspaceOverlaps(),
        draft.blockingReasons(),
        draft.warnings(),
        draft.nextSteps(),
        reportText);
  }

  // ---------- 证据链核对（SH-07 版本绑定 + 严禁内外审批混用 + 缺失不伪造） ----------

  private record ReviewEval(EvidenceItem item, String reviewSha, boolean passed) {}

  private ReviewEval evaluateIndependentReview(
      ExternalHubService.PreflightInput input, String finalPatchSha, boolean patchDigestOk, Path repoRoot) {
    ExternalHubModels.ReviewView rev = input.review();
    ExternalHubModels.Gate gate = input.gate();
    String manifestState = text(input.manifest(), "state").trim();
    String activeAttempt = text(input.manifest(), "activeAttemptId").trim();

    if (blank(input.manifestReceiptSha256())) {
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
              "缺失",
              "",
              "缺少独立复核回执产物，无法确认当前补丁已通过独立复核"),
          "",
          false);
    }
    if (input.receiptDoc() == null || blank(input.actualReceiptSha256())) {
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              shortSha(input.manifestReceiptSha256()),
              "",
              "独立复核回执不可读或文件名非法"),
          "",
          false);
    }
    if (!input.manifestReceiptSha256().equalsIgnoreCase(input.actualReceiptSha256())) {
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
              shortSha(input.actualReceiptSha256()),
              text(input.receiptDoc(), "patchSha256"),
              "独立复核回执摘要与清单登记不一致"),
          input.actualReceiptSha256(),
          false);
    }
    String receiptPatchSha = text(input.receiptDoc(), "patchSha256").trim();
    if (!patchDigestOk || blank(finalPatchSha)) {
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
              shortSha(input.actualReceiptSha256()),
              receiptPatchSha,
              "因最终补丁缺失或摘要不一致，无法将独立复核绑定到当前补丁版本"),
          input.actualReceiptSha256(),
          false);
    }
    if (!SHA256_RE.matcher(receiptPatchSha).matches() || !receiptPatchSha.equalsIgnoreCase(finalPatchSha)) {
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
              shortSha(input.actualReceiptSha256()) + " → 补丁 " + shortSha(receiptPatchSha),
              receiptPatchSha,
              "独立复核回执绑定的是另一版本补丁（" + shortSha(receiptPatchSha) + "），与当前最终补丁（" + shortSha(finalPatchSha) + "）不一致，需重新独立复核"),
          input.actualReceiptSha256(),
          false);
    }

    // 复用 ExternalHubService.review() 核验结果；仅当 manifest.state 已显式标为 approved 且无其他问题时豁免“非 awaiting_user”提示
    List<String> reviewProblems = new ArrayList<>();
    if (gate != null && gate.problems() != null) {
      for (String p : gate.problems()) {
        if ("清单未处于待用户审批状态".equals(p) && "approved".equalsIgnoreCase(manifestState)) {
          continue;
        }
        reviewProblems.add(sanitize(p, repoRoot));
      }
    }
    if (!activeAttempt.isEmpty()) {
      reviewProblems.add("工单仍有进行中的尝试 " + shortSha(activeAttempt));
    }
    if (!rev.present() || !input.actualReceiptSha256().equalsIgnoreCase(rev.sha256())) {
      reviewProblems.add("独立复核回执未通过工作台完整性核验");
    }
    String verdict = rev.present() ? safe(rev.verdict()).toUpperCase(Locale.ROOT) : "";
    if (!"PASS".equals(verdict) || rev.blocking() > 0) {
      String detail =
          "独立复核结论为 "
              + (verdict.isEmpty() ? "未知" : verdict)
              + (rev.blocking() > 0 ? "（阻断 " + rev.blocking() + " 项）" : "")
              + (reviewProblems.isEmpty() ? "" : "：" + String.join("；", reviewProblems));
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_FAILED,
              shortSha(input.actualReceiptSha256()) + " · " + (verdict.isEmpty() ? "未通过" : verdict),
              receiptPatchSha,
              detail),
          input.actualReceiptSha256(),
          false);
    }
    if (!reviewProblems.isEmpty()) {
      return new ReviewEval(
          evidence(
              "independentReview",
              "独立复核",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              shortSha(input.actualReceiptSha256()),
              receiptPatchSha,
              "独立复核未通过约束校验：" + String.join("；", reviewProblems)),
          input.actualReceiptSha256(),
          false);
    }
    String val =
        "PASS · "
            + shortSha(input.actualReceiptSha256())
            + (blank(rev.model()) ? "" : " · " + sanitize(rev.model(), repoRoot));
    return new ReviewEval(
        evidence(
            "independentReview",
            "独立复核",
            ExternalDeliveryPreflightModels.EVIDENCE_PASS,
            val,
            receiptPatchSha,
            "独立复核结论 PASS、0 阻断项，且严格绑定到最终补丁 " + shortSha(finalPatchSha)),
        input.actualReceiptSha256(),
        true);
  }

  private record DecisionEval(
      EvidenceItem item, String decisionId, boolean passed, boolean internalMixDetected) {}

  private DecisionEval evaluateHumanDecision(
      ExternalHubService.PreflightInput input,
      String finalPatchSha,
      String reviewSha,
      boolean reviewPassed,
      Path repoRoot) {
    String pid = input.project().projectId();
    String rid = text(input.manifest(), "runId");
    String manifestState = text(input.manifest(), "state").trim();

    boolean internalMixDetected = false;
    String internalMixNote = "";
    boolean explicitReject = "rejected".equalsIgnoreCase(manifestState);
    boolean hasMatchingApprove = false;
    String matchedDecisionId = "";
    String matchedAt = "";
    String staleApprovePatch = "";
    String staleApproveReview = "";

    // 严禁内部审批字段冒充外部工单本人决定
    if (input.manifest().has("internalApproval")
        || input.manifest().has("internalDecision")
        || "internal".equalsIgnoreCase(text(input.manifest(), "approvalScope"))
        || "internal".equalsIgnoreCase(text(input.manifest(), "approvalNamespace"))) {
      internalMixDetected = true;
      internalMixNote = "清单中出现内部审批标记，外部工单与内部审批不能混用";
    }

    String expectedDecisionId =
        (!blank(finalPatchSha) && !blank(reviewSha))
            ? sha256((pid + "\n" + rid + "\n" + finalPatchSha + "\n" + reviewSha).getBytes(StandardCharsets.UTF_8))
            : "";

    for (ExternalHubService.RawDecisionRecord rec : input.rawDecisions()) {
      if (!rec.readable() || rec.doc() == null) {
        continue;
      }
      JsonNode doc = rec.doc();
      String dp = text(doc, "projectId");
      String dr = text(doc, "runId");
      if (!pid.equals(dp) || !rid.equals(dr)) {
        continue;
      }
      String ns = text(doc, "namespace").trim();
      String scope = text(doc, "approvalScope").trim();
      String source = text(doc, "source").trim();
      boolean isInternalLike =
          !"external".equalsIgnoreCase(ns)
              || "internal".equalsIgnoreCase(scope)
              || "internal".equalsIgnoreCase(source)
              || doc.has("hubRunId")
              || doc.path("internal").asBoolean(false);
      if (isInternalLike) {
        internalMixDetected = true;
        internalMixNote =
            "检测到非外部命名空间或内部审批记录（namespace="
                + (ns.isEmpty() ? "空" : sanitize(ns, repoRoot))
                + "），外部工单与内部审批严禁混用，已判定无效";
        continue;
      }
      String dec = text(doc, "decision").trim().toLowerCase(Locale.ROOT);
      String ps = text(doc, "patchSha256").trim();
      String rs = text(doc, "reviewSha256").trim();
      String did = text(doc, "decisionId").trim();
      if ("reject".equals(dec)) {
        explicitReject = true;
      } else if ("approve".equals(dec)) {
        boolean versionMatches =
            !blank(finalPatchSha)
                && !blank(reviewSha)
                && finalPatchSha.equalsIgnoreCase(ps)
                && reviewSha.equalsIgnoreCase(rs)
                && !blank(did)
                && did.equalsIgnoreCase(expectedDecisionId)
                && rec.fileName().equalsIgnoreCase(expectedDecisionId + ".json");
        if (versionMatches) {
          hasMatchingApprove = true;
          matchedDecisionId = blank(did) ? expectedDecisionId : did;
          matchedAt = text(doc, "createdAt");
        } else {
          staleApprovePatch = ps;
          staleApproveReview = rs;
        }
      }
    }

    if (internalMixDetected) {
      return new DecisionEval(
          evidence(
              "humanDecision",
              "本人有效决定",
              ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
              "无效（内外审批混用）",
              "",
              internalMixNote),
          "",
          false,
          true);
    }
    if (explicitReject) {
      return new DecisionEval(
          evidence(
              "humanDecision",
              "本人有效决定",
              ExternalDeliveryPreflightModels.EVIDENCE_FAILED,
              "已驳回",
              finalPatchSha,
              "本工单已有明确本人驳回决定并已终结，禁止放行"),
          "",
          false,
          false);
    }
    if (hasMatchingApprove) {
      if (!reviewPassed) {
        return new DecisionEval(
            evidence(
                "humanDecision",
                "本人有效决定",
                ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
                "已同意 · " + shortSha(matchedDecisionId),
                finalPatchSha,
                "虽存在对应摘要的批准记录，但当前最终补丁或独立复核校验未通过，决定不可放行"),
            matchedDecisionId,
            false,
            false);
      }
      String val =
          "已同意（external）· "
              + shortSha(matchedDecisionId)
              + (blank(matchedAt) ? "" : " · " + formatCnTime(matchedAt));
      return new DecisionEval(
          evidence(
              "humanDecision",
              "本人有效决定",
              ExternalDeliveryPreflightModels.EVIDENCE_PASS,
              val,
              finalPatchSha,
              "本人有效批准记录（external 命名空间）与最终补丁 "
                  + shortSha(finalPatchSha)
                  + "、独立复核 "
                  + shortSha(reviewSha)
                  + " 完全绑定"),
          matchedDecisionId,
          true,
          false);
    }
    if (!blank(staleApprovePatch) || !blank(staleApproveReview)) {
      return new DecisionEval(
          evidence(
              "humanDecision",
              "本人有效决定",
              ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
              "历史版本已同意（已失效）",
              staleApprovePatch,
              "仅存在旧版本批准记录（补丁 "
                  + shortSha(staleApprovePatch)
                  + " / 复核 "
                  + shortSha(staleApproveReview)
                  + "），与当前版本不一致，必须重新由本人审批"),
          "",
          false,
          false);
    }
    return new DecisionEval(
        evidence(
            "humanDecision",
            "本人有效决定",
            ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
            "缺失",
            "",
            "缺少本人对当前补丁与独立复核版本的有效批准决定"),
        "",
        false,
        false);
  }

  private EvidenceItem evaluateCompileSummary(
      ExternalHubService.PreflightInput input, String finalPatchSha, String reviewSha, Path repoRoot) {
    List<ExternalHubService.CompileArtifactCandidate> candidates = input.compileCandidates();
    if (candidates == null || candidates.isEmpty()) {
      return evidence(
          "compileSummary",
          "编译摘要",
          ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
          "缺失",
          "",
          "缺少绑定到当前补丁版本的编译摘要记录（按零伪造原则如实标出缺失并停止放行）");
    }

    String pid = input.project().projectId();
    String rid = text(input.manifest(), "runId");
    EvidenceItem bestFailure = null;

    // 逆序优先检查最新记录
    for (int i = candidates.size() - 1; i >= 0; i--) {
      ExternalHubService.CompileArtifactCandidate c = candidates.get(i);
      if (!c.readable()) {
        if (bestFailure == null) {
          bestFailure =
              evidence(
                  "compileSummary",
                  "编译摘要",
                  ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
                  "产物不可读",
                  "",
                  "已登记的编译摘要产物不可读取或文件名非法");
        }
        continue;
      }
      if (!c.digestMatches()) {
        bestFailure =
            evidence(
                "compileSummary",
                "编译摘要",
                ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
                "摘要失配",
                "",
                "编译摘要文件实际内容摘要与清单登记不一致");
        continue;
      }
      JsonNode doc = c.doc();
      if (doc == null || !doc.isObject()) {
        if (bestFailure == null) {
          bestFailure =
              evidence(
                  "compileSummary",
                  "编译摘要",
                  ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
                  sanitize(c.label(), repoRoot),
                  "",
                  "编译摘要非结构化 JSON 回执，无法核验版本绑定与编译结论");
        }
        continue;
      }
      String docPid = text(doc, "projectId");
      String docRid = text(doc, "runId");
      if ((!docPid.isEmpty() && !pid.equals(docPid)) || (!docRid.isEmpty() && !rid.equals(docRid))) {
        bestFailure =
            evidence(
                "compileSummary",
                "编译摘要",
                ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
                "归属错配",
                "",
                "编译摘要归属项目或工单与当前工单不一致");
        continue;
      }
      String boundPatch =
          firstNonBlank(text(doc, "patchSha256"), text(doc, "patchSha"), text(doc, "finalPatchSha256"));
      String boundReview = firstNonBlank(text(doc, "reviewSha256"), text(doc, "reviewSha"));
      if (blank(boundPatch) || !SHA256_RE.matcher(boundPatch).matches()) {
        bestFailure =
            evidence(
                "compileSummary",
                "编译摘要",
                ExternalDeliveryPreflightModels.EVIDENCE_INVALID,
                "未绑定补丁摘要",
                "",
                "编译摘要缺少完整 patchSha256，无法确认对应当前最终补丁版本");
        continue;
      }
      if (blank(finalPatchSha) || !boundPatch.equalsIgnoreCase(finalPatchSha)) {
        bestFailure =
            evidence(
                "compileSummary",
                "编译摘要",
                ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
                "绑定旧补丁 " + shortSha(boundPatch),
                boundPatch,
                "编译摘要对应补丁 "
                    + shortSha(boundPatch)
                    + "，与当前最终补丁 "
                    + shortSha(finalPatchSha)
                    + " 不一致，需按当前版本重新编译并登记摘要");
        continue;
      }
      if (!blank(boundReview) && !blank(reviewSha) && !boundReview.equalsIgnoreCase(reviewSha)) {
        bestFailure =
            evidence(
                "compileSummary",
                "编译摘要",
                ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH,
                "绑定旧复核 " + shortSha(boundReview),
                boundPatch,
                "编译摘要绑定的复核摘要与当前独立复核不一致");
        continue;
      }

      boolean hasExitCode = doc.has("exitCode") && doc.path("exitCode").isIntegralNumber();
      int exitCode = hasExitCode ? doc.path("exitCode").asInt(-1) : 0;
      String status =
          firstNonBlank(text(doc, "status"), text(doc, "compileStatus"), text(doc, "buildStatus"))
              .toUpperCase(Locale.ROOT);
      boolean explicitlyTrue =
          (doc.has("success") && doc.path("success").isBoolean() && doc.path("success").asBoolean())
              || (doc.has("passed") && doc.path("passed").isBoolean() && doc.path("passed").asBoolean())
              || Set.of("PASS", "PASSED", "SUCCESS", "SUCCEEDED", "OK").contains(status);
      boolean explicitlyFalse =
          (doc.has("success") && doc.path("success").isBoolean() && !doc.path("success").asBoolean())
              || (doc.has("passed") && doc.path("passed").isBoolean() && !doc.path("passed").asBoolean())
              || Set.of("FAIL", "FAILED", "ERROR").contains(status)
              || (hasExitCode && exitCode != 0);

      if (explicitlyFalse || !explicitlyTrue) {
        return evidence(
            "compileSummary",
            "编译摘要",
            ExternalDeliveryPreflightModels.EVIDENCE_FAILED,
            "未通过" + (hasExitCode ? "（退出码 " + exitCode + "）" : ""),
            boundPatch,
            "当前版本补丁的编译摘要未显示编译通过，必须停止放行");
      }

      String summaryNote = sanitize(firstNonBlank(text(doc, "summary"), text(doc, "command")), repoRoot);
      boolean skippedTests =
          doc.path("skipTests").asBoolean(false)
              || summaryNote.contains("-DskipTests");
      String val =
          "通过 · 补丁 "
              + shortSha(boundPatch)
              + (skippedTests ? " · -DskipTests" : "")
              + (blank(c.actualSha256()) ? "" : " · 摘要 " + shortSha(c.actualSha256()));
      return evidence(
          "compileSummary",
          "编译摘要",
          ExternalDeliveryPreflightModels.EVIDENCE_PASS,
          val,
          boundPatch,
          "编译摘要核验通过并绑定到当前最终补丁" + (summaryNote.isEmpty() ? "" : "（" + clip(summaryNote, 120) + "）"));
    }

    return bestFailure != null
        ? bestFailure
        : evidence(
            "compileSummary",
            "编译摘要",
            ExternalDeliveryPreflightModels.EVIDENCE_MISSING,
            "缺失",
            "",
            "未找到有效且绑定当前版本的编译摘要记录");
  }

  // ---------- 隔离环境内容比对（三方合并 + 共享文件逐项核对 + c198faf 多补丁整合识别） ----------

  private record ComparisonResult(
      String contentVerdict,
      List<FileImpact> fileImpacts,
      List<FileImpact> sharedFiles,
      List<RelatedCommit> relatedCommits,
      List<String> blockers,
      List<String> warnings) {}

  private ComparisonResult compareInIsolatedTempDir(
      String gitBin,
      Path repoRoot,
      String baselineSha,
      String currentMainSha,
      List<ParsedFilePatch> patches) {
    List<FileImpact> impacts = new ArrayList<>();
    List<FileImpact> sharedList = new ArrayList<>();
    List<String> blockers = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    Map<String, CommitAgg> commitAggs = new LinkedHashMap<>();

    Path tempDir = null;
    try {
      tempDir = Files.createTempDirectory("sayhi-preflight-");
      int idx = 0;
      for (ParsedFilePatch fp : patches) {
        idx += 1;
        FileImpact impact =
            inspectSingleFile(
                gitBin, repoRoot, tempDir, idx, baselineSha, currentMainSha, fp, commitAggs);
        impacts.add(impact);
        if (impact.sharedFile()) {
          sharedList.add(impact);
        }
      }
    } catch (IOException e) {
      blockers.add("创建隔离临时目录失败，无法完成内容比对。");
      return new ComparisonResult(
          ExternalDeliveryPreflightModels.CONTENT_UNCHECKED,
          impacts,
          sharedList,
          List.of(),
          blockers,
          warnings);
    } finally {
      deleteRecursively(tempDir);
    }

    int includedCount = 0;
    int applicableCount = 0;
    int conflictCount = 0;
    int uncheckedCount = 0;
    for (FileImpact fi : impacts) {
      switch (fi.status()) {
        case ExternalDeliveryPreflightModels.FILE_INCLUDED,
            ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED ->
            includedCount += 1;
        case ExternalDeliveryPreflightModels.FILE_APPLICABLE -> applicableCount += 1;
        case ExternalDeliveryPreflightModels.FILE_CONFLICT -> {
          conflictCount += 1;
          blockers.add(
              "文件冲突 ["
                  + fi.path()
                  + "]："
                  + (blank(fi.conflictDetail()) ? fi.basis() : fi.conflictDetail())
                  + (fi.relatedCommits().isEmpty()
                      ? ""
                      : "（关联主线提交：" + String.join("、", fi.relatedCommits()) + "）"));
        }
        default -> {
          uncheckedCount += 1;
          blockers.add("文件无法核对 [" + fi.path() + "]：" + fi.basis());
        }
      }
    }

    String contentVerdict;
    if (conflictCount > 0 || uncheckedCount > 0) {
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_CONFLICT;
    } else if (includedCount == impacts.size() && !impacts.isEmpty()) {
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_INCLUDED;
    } else if (applicableCount == impacts.size() && !impacts.isEmpty()) {
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_APPLICABLE;
    } else {
      // 部分文件已包含在主线、其余文件尚未合入：按防重复与防半合入原则阻断，要求基于最新主线重整补丁
      contentVerdict = ExternalDeliveryPreflightModels.CONTENT_CONFLICT;
      blockers.add(
          "补丁仅部分文件已被主线包含（已包含 "
              + includedCount
              + " 个、待应用 "
              + applicableCount
              + " 个），不可整包直接合入，请基于当前实时主线重整差异后再审批。");
    }

    List<RelatedCommit> related = new ArrayList<>();
    for (CommitAgg agg : commitAggs.values()) {
      related.add(
          new RelatedCommit(
              agg.sha,
              agg.shortSha,
              agg.subject,
              agg.committedAt,
              agg.files.size(),
              List.copyOf(agg.files)));
    }
    return new ComparisonResult(contentVerdict, impacts, sharedList, related, blockers, warnings);
  }

  private FileImpact inspectSingleFile(
      String gitBin,
      Path repoRoot,
      Path tempDir,
      int fileIndex,
      String baselineSha,
      String currentMainSha,
      ParsedFilePatch fp,
      Map<String, CommitAgg> commitAggs)
      throws IOException {
    String path = fp.displayPath();
    if (!isSafeRepoRelativePath(path)
        || (!blank(fp.oldPath()) && !isSafeRepoRelativePath(fp.oldPath()))
        || (!blank(fp.newPath()) && !isSafeRepoRelativePath(fp.newPath()))) {
      return new FileImpact(
          sanitize(path, repoRoot),
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          false,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          0,
          List.of(),
          "补丁包含非法路径（越界、绝对路径或 .git 路径）",
          "非法文件路径，禁止应用");
    }

    boolean sameHead = baselineSha.equals(currentMainSha);
    List<CommitMeta> touchingCommits =
        sameHead
            ? List.of()
            : listCommitsTouchingFile(gitBin, repoRoot, baselineSha, currentMainSha, fp);

    String basePath = "ADD".equals(fp.changeType()) ? "" : fp.oldPath();
    String mainPath = "DELETE".equals(fp.changeType()) ? fp.oldPath() : fp.newPath();

    if ("BINARY".equals(fp.changeType())) {
      String baseBlob = blank(basePath) ? "" : gitBlobId(gitBin, repoRoot, baselineSha, basePath);
      String mainBlob = blank(mainPath) ? "" : gitBlobId(gitBin, repoRoot, currentMainSha, mainPath);
      boolean shared = !touchingCommits.isEmpty() || !Objects.equals(baseBlob, mainBlob);
      List<String> commitShorts = recordCommits(touchingCommits, path, commitAggs);
      if (Objects.equals(baseBlob, mainBlob)) {
        return new FileImpact(
            path,
            "BINARY",
            changeTypeLabel("BINARY"),
            shared,
            ExternalDeliveryPreflightModels.FILE_APPLICABLE,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
            0,
            0,
            commitShorts,
            "二进制文件在主线上自基线以来未变动，可直接应用",
            "");
      }
      if (!blank(fp.newIndexBlob()) && mainBlob.startsWith(fp.newIndexBlob())) {
        return new FileImpact(
            path,
            "BINARY",
            changeTypeLabel("BINARY"),
            shared,
            ExternalDeliveryPreflightModels.FILE_INCLUDED,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED),
            0,
            0,
            commitShorts,
            "当前主线二进制对象摘要与本补丁目标对象一致，已包含",
            "");
      }
      return new FileImpact(
          path,
          "BINARY",
          changeTypeLabel("BINARY"),
          shared,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          0,
          0,
          commitShorts,
          "二进制文件在主线已有其他变动且与补丁目标不一致",
          "二进制文件冲突，无法自动合并");
    }

    String baseText = blank(basePath) ? null : gitShowText(gitBin, repoRoot, baselineSha, basePath);
    String mainText = blank(mainPath) ? null : gitShowText(gitBin, repoRoot, currentMainSha, mainPath);
    boolean shared =
        !touchingCommits.isEmpty()
            || (!"ADD".equals(fp.changeType())
                && !"RENAME".equals(fp.changeType())
                && !Objects.equals(normEol(baseText), normEol(mainText)))
            || ("ADD".equals(fp.changeType()) && mainText != null);

    // 1) 删除文件
    if ("DELETE".equals(fp.changeType())) {
      if (baseText == null) {
        return new FileImpact(
            path,
            "DELETE",
            changeTypeLabel("DELETE"),
            shared,
            ExternalDeliveryPreflightModels.FILE_CONFLICT,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
            fp.hunks().size(),
            0,
            recordCommits(touchingCommits, path, commitAggs),
            "开发基线中不存在待删除文件，基线与补丁不一致",
            "基线缺少该文件，补丁无法还原");
      }
      if (mainText == null) {
        List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
        return new FileImpact(
            path,
            "DELETE",
            changeTypeLabel("DELETE"),
            shared,
            ExternalDeliveryPreflightModels.FILE_INCLUDED,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED),
            fp.hunks().size(),
            fp.hunks().size(),
            shorts,
            "该文件已在当前主线被删除，本补丁删除操作已包含",
            "");
      }
      if (Objects.equals(normEol(baseText), normEol(mainText))) {
        return new FileImpact(
            path,
            "DELETE",
            changeTypeLabel("DELETE"),
            shared,
            ExternalDeliveryPreflightModels.FILE_APPLICABLE,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
            fp.hunks().size(),
            0,
            List.of(),
            "主线未修改该文件，删除操作可直接应用",
            "");
      }
      List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          "DELETE",
          changeTypeLabel("DELETE"),
          true,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          0,
          shorts,
          "修改/删除冲突：补丁拟删除该文件，但主线在基线之后对其进行了修改",
          "修改/删除冲突");
    }

    // 2) 新增文件
    if ("ADD".equals(fp.changeType())) {
      ApplyResult patched = applyHunksToText("", fp.hunks(), true);
      if (!patched.ok()) {
        return new FileImpact(
            path,
            "ADD",
            changeTypeLabel("ADD"),
            shared,
            ExternalDeliveryPreflightModels.FILE_CONFLICT,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
            fp.hunks().size(),
            0,
            List.of(),
            "新增文件补丁内容无法还原：" + patched.error(),
            patched.error());
      }
      String patchedText = patched.content();
      if (mainText == null) {
        return new FileImpact(
            path,
            "ADD",
            changeTypeLabel("ADD"),
            false,
            ExternalDeliveryPreflightModels.FILE_APPLICABLE,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
            fp.hunks().size(),
            0,
            List.of(),
            "当前主线尚无该路径文件，可直接新增",
            "");
      }
      if (normEol(mainText).equals(normEol(patchedText))) {
        List<CommitDiffInfo> diffs =
            loadCommitDiffsForFile(gitBin, repoRoot, baselineSha, currentMainSha, fp);
        List<String> matched = matchCommitsForAddedText(diffs, patchedText, touchingCommits, path, commitAggs);
        return new FileImpact(
            path,
            "ADD",
            changeTypeLabel("ADD"),
            true,
            ExternalDeliveryPreflightModels.FILE_INCLUDED,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED),
            fp.hunks().size(),
            fp.hunks().size(),
            matched,
            "当前主线已存在同名文件且内容与本补丁完全一致（已包含）",
            "");
      }
      // 新增共享文件/文档被多补丁整合进同一新文件的情形
      List<CommitDiffInfo> diffs =
          loadCommitDiffsForFile(gitBin, repoRoot, baselineSha, currentMainSha, fp);
      HunkMatchSummary addMatch = evaluateHunksContained(mainText, "", fp.hunks(), diffs, false);
      if (addMatch.hunksTotal() > 0 && addMatch.hunksMatched() == addMatch.hunksTotal()) {
        List<String> matched =
            recordCommitMetas(addMatch.matchedCommits(), touchingCommits, path, commitAggs);
        return new FileImpact(
            path,
            "ADD",
            changeTypeLabel("ADD"),
            true,
            ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED),
            addMatch.hunksTotal(),
            addMatch.hunksMatched(),
            matched,
            "当前主线已存在该文件并完整包含本补丁全部 " + addMatch.hunksTotal() + " 处新增内容（含其他整合改动）",
            "");
      }
      List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          "ADD",
          changeTypeLabel("ADD"),
          true,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          addMatch.hunksMatched(),
          shorts,
          "同路径新增冲突：主线已存在同名文件，且内容与本补丁不一致（仅核对到 "
              + addMatch.hunksMatched()
              + "/"
              + fp.hunks().size()
              + " 处）",
          "同路径新增文件冲突");
    }

    // 3) 修改 / 重命名文件
    if (baseText == null) {
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          shared,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          0,
          recordCommits(touchingCommits, path, commitAggs),
          "开发基线中缺少原文件 " + fp.oldPath() + "，补丁与声明基线不一致",
          "基线缺少原文件");
    }
    ApplyResult appliedToBase = applyHunksToText(baseText, fp.hunks(), false);
    if (!appliedToBase.ok()) {
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          shared,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          0,
          recordCommits(touchingCommits, path, commitAggs),
          "补丁无法在声明的开发基线 " + shortSha(baselineSha) + " 上还原：" + appliedToBase.error(),
          "补丁与开发基线不匹配");
    }
    String patchedText = appliedToBase.content();

    boolean renamePending = false;
    if ("RENAME".equals(fp.changeType())) {
      String mainOldText = gitShowText(gitBin, repoRoot, currentMainSha, fp.oldPath());
      String mainNewText = gitShowText(gitBin, repoRoot, currentMainSha, fp.newPath());
      if (mainNewText == null && mainOldText == null) {
        return new FileImpact(
            path,
            "RENAME",
            changeTypeLabel("RENAME"),
            true,
            ExternalDeliveryPreflightModels.FILE_CONFLICT,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
            fp.hunks().size(),
            0,
            recordCommits(touchingCommits, path, commitAggs),
            "重命名冲突：原路径与目标路径在当前主线均不存在",
            "重命名原文件已在主线删除");
      }
      if (mainNewText != null && mainOldText != null) {
        return new FileImpact(
            path,
            "RENAME",
            changeTypeLabel("RENAME"),
            true,
            ExternalDeliveryPreflightModels.FILE_CONFLICT,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
            fp.hunks().size(),
            0,
            recordCommits(touchingCommits, path, commitAggs),
            "重命名冲突：当前主线同时存在原路径与目标路径文件",
            "重命名目标路径已在主线占用");
      }
      if (mainNewText == null) {
        // 尚未重命名：在隔离环境按原路径当前主线内容核对是否可安全重命名并应用
        if (normEol(mainOldText).equals(normEol(baseText))) {
          return new FileImpact(
              path,
              "RENAME",
              changeTypeLabel("RENAME"),
              false,
              ExternalDeliveryPreflightModels.FILE_APPLICABLE,
              fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
              fp.hunks().size(),
              0,
              List.of(),
              "主线未改动原文件且目标路径空闲，重命名及变更可直接应用",
              "");
        }
        renamePending = true;
        mainText = mainOldText;
      } else {
        mainText = mainNewText;
      }
    }

    if (mainText == null) {
      List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          true,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          0,
          shorts,
          "修改/删除冲突：补丁拟修改该文件，但当前主线已将其删除",
          "主线已删除该文件");
    }

    // 3.1 主线未改动该文件（M === B）
    if (normEol(mainText).equals(normEol(baseText)) && !"RENAME".equals(fp.changeType())) {
      if (normEol(patchedText).equals(normEol(mainText))) {
        return new FileImpact(
            path,
            fp.changeType(),
            changeTypeLabel(fp.changeType()),
            false,
            ExternalDeliveryPreflightModels.FILE_INCLUDED,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED),
            fp.hunks().size(),
            fp.hunks().size(),
            List.of(),
            "该文件无净内容变化，与当前主线一致",
            "");
      }
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          false,
          ExternalDeliveryPreflightModels.FILE_APPLICABLE,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
          fp.hunks().size(),
          0,
          List.of(),
          "主线自基线以来未改动该文件，补丁可直接无冲突应用",
          "");
    }

    // 3.2 共享文件（主线也改动了该文件）—— 逐层内容比对与主线提交溯源
    List<CommitDiffInfo> commitDiffs =
        loadCommitDiffsForFile(gitBin, repoRoot, baselineSha, currentMainSha, fp);

    // 层级 A：精确内容一致（P === M）；若重命名尚未在主线发生（renamePending），禁止误判为已包含
    if (!renamePending && normEol(mainText).equals(normEol(patchedText))) {
      HunkMatchSummary trace =
          evaluateHunksContained(mainText, baseText, fp.hunks(), commitDiffs, false);
      List<String> matched =
          recordCommitMetas(trace.matchedCommits(), touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          true,
          ExternalDeliveryPreflightModels.FILE_INCLUDED,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED),
          fp.hunks().size(),
          fp.hunks().size(),
          matched,
          "当前主线文件内容与基线应用本补丁后的预期内容完全一致（已包含）",
          "");
    }

    // 层级 B：在独立临时目录中执行 git merge-file -p 三方合并（ours=M, base=B, theirs=P）
    Path baseFile = tempDir.resolve("f" + fileIndex + "-base.txt");
    Path mainFile = tempDir.resolve("f" + fileIndex + "-main.txt");
    Path patchFile = tempDir.resolve("f" + fileIndex + "-patch.txt");
    Files.writeString(baseFile, normEol(baseText), StandardCharsets.UTF_8);
    Files.writeString(mainFile, normEol(mainText), StandardCharsets.UTF_8);
    Files.writeString(patchFile, normEol(patchedText), StandardCharsets.UTF_8);

    GitResult mergeRes =
        runGitInDir(
            gitBin,
            tempDir,
            "merge-file",
            "-p",
            "-L",
            "current-main",
            "-L",
            "baseline",
            "-L",
            "patch",
            mainFile.getFileName().toString(),
            baseFile.getFileName().toString(),
            patchFile.getFileName().toString());

    boolean mergeClean = mergeRes.ok();
    boolean mergeZeroNetDelta = mergeClean && normEol(mergeRes.stdout()).equals(normEol(mainText));

    if (renamePending) {
      List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
      if (mergeClean) {
        String basis =
            fp.hunks().isEmpty()
                ? "主线修改了原路径文件但尚未执行重命名，目标路径空闲，纯重命名可在保留主线改动前提下直接应用"
                : "主线修改了原路径文件但尚未执行重命名，隔离三方内容合并无冲突且目标路径空闲，重命名及变更可直接应用";
        return new FileImpact(
            path,
            "RENAME",
            changeTypeLabel("RENAME"),
            true,
            ExternalDeliveryPreflightModels.FILE_APPLICABLE,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
            fp.hunks().size(),
            0,
            shorts,
            basis,
            "");
      }
      int conflictBlocks = countConflictMarkers(mergeRes.stdout());
      String detail =
          "重命名待应用且原文件内容三方合并产生 "
              + Math.max(1, conflictBlocks)
              + " 处重叠冲突";
      return new FileImpact(
          path,
          "RENAME",
          changeTypeLabel("RENAME"),
          true,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          fp.hunks().size(),
          0,
          shorts,
          "重命名文件存在内容合并冲突：" + detail,
          detail);
    }

    if (mergeZeroNetDelta) {
      HunkMatchSummary trace =
          evaluateHunksContained(mainText, baseText, fp.hunks(), commitDiffs, false);
      List<String> matched =
          recordCommitMetas(trace.matchedCommits(), touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          true,
          ExternalDeliveryPreflightModels.FILE_INCLUDED,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED),
          fp.hunks().size(),
          fp.hunks().size(),
          matched,
          "共享文件三方合并净增量为零，主线已完整包含本补丁全部变更（同时保留主线其他位置改动）",
          "");
    }

    // 层级 D：同基线多工单改动同一文件不同位置 → 隔离三方合并无冲突且有有效净增量
    // 仅在满足严格全量非平凡连续匹配时识别整体搬移式已包含，绝不因部分 hunk 命中将干净三方合并降级为冲突
    if (mergeClean) {
      HunkMatchSummary strictMatch =
          evaluateHunksContained(mainText, baseText, fp.hunks(), commitDiffs, true);
      if (strictMatch.hunksTotal() > 0
          && strictMatch.hunksMatched() == strictMatch.hunksTotal()
          && strictMatch.nonTrivialAddedLines() >= 3
          && strictMatch.nonTrivialAddedChars() >= 80) {
        List<String> matched =
            recordCommitMetas(strictMatch.matchedCommits(), touchingCommits, path, commitAggs);
        return new FileImpact(
            path,
            fp.changeType(),
            changeTypeLabel(fp.changeType()),
            true,
            ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED,
            fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED),
            strictMatch.hunksTotal(),
            strictMatch.hunksMatched(),
            matched,
            "共享文件整体搬移包含核对通过：全部 "
                + strictMatch.hunksTotal()
                + "/"
                + strictMatch.hunksTotal()
                + " 处非平凡增删均已在当前主线连续完整出现并经主线提交实际差异佐证",
            "");
      }
      List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          true,
          ExternalDeliveryPreflightModels.FILE_APPLICABLE,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_APPLICABLE),
          fp.hunks().size(),
          0,
          shorts,
          "共享文件逐项核对通过：隔离三方合并无冲突，主线"
              + (shorts.isEmpty() ? "" : "提交 " + String.join("、", shorts))
              + "修改了不同区域，本补丁 "
              + fp.hunks().size()
              + " 处改动不重叠且可安全合并",
          "");
    }

    // 层级 C（mergeClean == false）：hunk 级语义核对（覆盖 c198faf 同时纳入两份补丁并整合共享文档的情形，严守全量防误判红线）
    HunkMatchSummary hunkMatch =
        evaluateHunksContained(mainText, baseText, fp.hunks(), commitDiffs, false);
    if (hunkMatch.hunksTotal() > 0 && hunkMatch.hunksMatched() == hunkMatch.hunksTotal()) {
      List<String> matched =
          recordCommitMetas(hunkMatch.matchedCommits(), touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          true,
          ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED),
          hunkMatch.hunksTotal(),
          hunkMatch.hunksMatched(),
          matched,
          "共享文件逐 hunk 核对通过：全部 "
              + hunkMatch.hunksTotal()
              + "/"
              + hunkMatch.hunksTotal()
              + " 处实质增删均已落入当前主线并经主线提交实际差异佐证（多补丁整合/共享文档合并）",
          "");
    }

    // 若三方合并冲突且仅部分 hunk 已在主线出现，按防误判与防半重复原则阻断
    if (hunkMatch.hunksMatched() > 0 && hunkMatch.hunksMatched() < hunkMatch.hunksTotal()) {
      List<String> shorts =
          recordCommitMetas(hunkMatch.matchedCommits(), touchingCommits, path, commitAggs);
      return new FileImpact(
          path,
          fp.changeType(),
          changeTypeLabel(fp.changeType()),
          true,
          ExternalDeliveryPreflightModels.FILE_CONFLICT,
          fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
          hunkMatch.hunksTotal(),
          hunkMatch.hunksMatched(),
          shorts,
          "共享文件部分分歧：仅 "
              + hunkMatch.hunksMatched()
              + "/"
              + hunkMatch.hunksTotal()
              + " 处改动在主线核实包含，其余部分存在差异或冲突",
          "共享文件仅部分被包含（"
              + hunkMatch.hunksMatched()
              + "/"
              + hunkMatch.hunksTotal()
              + " 处），禁止误判为已包含或直接覆盖");
    }

    // 真实三方合并冲突
    int conflictBlocks = countConflictMarkers(mergeRes.stdout());
    List<String> shorts = recordCommits(touchingCommits, path, commitAggs);
    String detail =
        "隔离三方合并产生 "
            + Math.max(1, conflictBlocks)
            + " 处重叠冲突（主线与本补丁修改了同一区域且非全量包含）";
    return new FileImpact(
        path,
        fp.changeType(),
        changeTypeLabel(fp.changeType()),
        true,
        ExternalDeliveryPreflightModels.FILE_CONFLICT,
        fileStatusLabel(ExternalDeliveryPreflightModels.FILE_CONFLICT),
        fp.hunks().size(),
        0,
        shorts,
        "共享文件存在真实合并冲突：" + detail,
        detail);
  }

  // ---------- Layer C：hunk 级语义包含核对（专治 c198faf 多补丁整合共享文档） ----------

  record HunkMatchSummary(
      int hunksTotal,
      int hunksMatched,
      int nonTrivialAddedLines,
      int nonTrivialAddedChars,
      List<CommitMeta> matchedCommits) {}

  static HunkMatchSummary evaluateHunksContained(
      String mainText,
      String baseText,
      List<ParsedHunk> hunks,
      List<CommitDiffInfo> commitDiffs,
      boolean strictRelocated) {
    if (hunks == null || hunks.isEmpty()) {
      return new HunkMatchSummary(0, 0, 0, 0, List.of());
    }
    if (commitDiffs == null || commitDiffs.isEmpty()) {
      return new HunkMatchSummary(hunks.size(), 0, 0, 0, List.of());
    }

    List<String> mainLines = splitLines(normEol(mainText));
    List<String> mainTrimmed = new ArrayList<>(mainLines.size());
    for (String line : mainLines) {
      mainTrimmed.add(line.trim());
    }
    List<String> baseLines = splitLines(normEol(baseText));
    int fileDelta = Math.abs(mainLines.size() - baseLines.size());

    // 汇总 baseline..currentMain 期间触及该文件的所有提交增删行
    Set<String> allCommitAdded = new LinkedHashSet<>();
    Set<String> allCommitRemoved = new LinkedHashSet<>();
    for (CommitDiffInfo cd : commitDiffs) {
      allCommitAdded.addAll(cd.addedTrimmed());
      allCommitRemoved.addAll(cd.removedTrimmed());
    }

    int matchedCount = 0;
    int nonTrivialAddedLines = 0;
    int nonTrivialAddedChars = 0;
    Map<String, CommitMeta> supportingCommits = new LinkedHashMap<>();

    for (ParsedHunk hunk : hunks) {
      List<String> subAdds = new ArrayList<>();
      Set<String> delOrCtxSet = new LinkedHashSet<>();
      for (String c : hunk.ctxLines()) {
        String t = c.trim();
        if (!t.isEmpty()) delOrCtxSet.add(t);
      }
      for (String d : hunk.delLines()) {
        String t = d.trim();
        if (!t.isEmpty()) delOrCtxSet.add(t);
      }
      Set<String> addSet = new LinkedHashSet<>();
      for (String a : hunk.addLines()) {
        String t = a.trim();
        if (!t.isEmpty()) {
          subAdds.add(t);
          addSet.add(t);
        }
      }
      List<String> subDels = new ArrayList<>();
      for (String d : hunk.delLines()) {
        String t = d.trim();
        if (!t.isEmpty() && !addSet.contains(t)) {
          subDels.add(t);
        }
      }

      if (subAdds.isEmpty() && subDels.isEmpty()) {
        if (strictRelocated) {
          continue;
        }
        // 纯空行调整 hunk：仅在周围非空上下文在主线中可找到时视作无实质分歧
        if (findContextAnchor(mainTrimmed, hunk, fileDelta) >= 0) {
          matchedCount += 1;
        }
        continue;
      }

      // 1) 校验全部实质新增行：必须既存在于当前主线 M（按顺序且在合理窗口内），又在主线提交实际 '+' 差异中有佐证
      int matchStartIdx = -1;
      int matchEndIdx = -1;
      boolean addsOk = true;
      List<String> newEvidenceLines = new ArrayList<>();
      if (!subAdds.isEmpty()) {
        for (String line : subAdds) {
          if (!delOrCtxSet.contains(line)) {
            newEvidenceLines.add(line);
          }
        }
        if (strictRelocated && newEvidenceLines.isEmpty()) {
          addsOk = false;
        }
        // 所有真正新增的行都必须在主线提交实际 '+' 差异中出现（杜绝误命中基线旧代码）
        for (String line : newEvidenceLines) {
          if (!allCommitAdded.contains(line)) {
            addsOk = false;
            break;
          }
        }
        if (addsOk) {
          int[] span =
              findOrderedSequenceNearHunk(mainTrimmed, subAdds, hunk, fileDelta, strictRelocated);
          if (span == null) {
            addsOk = false;
          } else {
            matchStartIdx = span[0];
            matchEndIdx = span[1];
          }
        }
      }
      if (!addsOk) {
        continue;
      }

      // 2) 校验全部实质删除行：必须在主线提交实际 '-' 差异中出现，且在当前主线 M 的对应区域与原上下文锚点处均已被移除
      boolean delsOk = true;
      if (!subDels.isEmpty()) {
        for (String line : subDels) {
          if (!allCommitRemoved.contains(line)) {
            delsOk = false;
            break;
          }
        }
        if (delsOk) {
          int anchorCenter = findContextAnchor(mainTrimmed, hunk, fileDelta);
          int center = matchStartIdx >= 0 ? matchStartIdx : anchorCenter;
          if (center < 0) {
            center = Math.min(Math.max(0, hunk.oldStart() - 1), Math.max(0, mainTrimmed.size() - 1));
          }
          int winStart = Math.max(0, center - Math.max(6, subDels.size() + 3));
          int winEnd =
              Math.min(
                  mainTrimmed.size() - 1,
                  (matchEndIdx >= 0 ? matchEndIdx : center) + Math.max(6, subDels.size() + 3));
          if (containsOrderedBlockInRange(mainTrimmed, subDels, winStart, winEnd)) {
            delsOk = false;
          }
          if (delsOk && anchorCenter >= 0 && anchorCenter != center) {
            int aStart = Math.max(0, anchorCenter - Math.max(6, subDels.size() + 3));
            int aEnd =
                Math.min(mainTrimmed.size() - 1, anchorCenter + Math.max(6, subDels.size() + 3));
            if (containsOrderedBlockInRange(mainTrimmed, subDels, aStart, aEnd)) {
              delsOk = false;
            }
          }
        }
      }
      if (!delsOk) {
        continue;
      }

      matchedCount += 1;
      for (String line : newEvidenceLines) {
        if (!isTrivialLine(line)) {
          nonTrivialAddedLines += 1;
          nonTrivialAddedChars += line.replaceAll("\\s+", "").length();
        }
      }
      for (CommitDiffInfo cd : commitDiffs) {
        boolean hit = false;
        for (String a : newEvidenceLines) {
          if (cd.addedTrimmed().contains(a)) {
            hit = true;
            break;
          }
        }
        if (!hit) {
          for (String d : subDels) {
            if (cd.removedTrimmed().contains(d)) {
              hit = true;
              break;
            }
          }
        }
        if (hit) {
          supportingCommits.putIfAbsent(cd.meta().sha(), cd.meta());
        }
      }
    }

    return new HunkMatchSummary(
        hunks.size(),
        matchedCount,
        nonTrivialAddedLines,
        nonTrivialAddedChars,
        List.copyOf(supportingCommits.values()));
  }

  private static boolean isTrivialLine(String trimmed) {
    if (trimmed == null || trimmed.isEmpty()) {
      return true;
    }
    if (trimmed.startsWith("import ")
        || trimmed.startsWith("package ")
        || trimmed.startsWith("#include ")
        || trimmed.startsWith("using ")
        || trimmed.startsWith("from ")
        || trimmed.startsWith("//")
        || trimmed.startsWith("/*")
        || trimmed.startsWith("*")
        || trimmed.startsWith("*/")
        || (trimmed.startsWith("@") && !trimmed.contains("("))) {
      return true;
    }
    String compact = trimmed.replaceAll("\\s+", "");
    if (compact.length() < 8) {
      return true;
    }
    return compact.matches("^[\\{\\}\\[\\]\\(\\);,.:<>!?=+\\-/*&|^~@#]+$");
  }

  private static int[] findOrderedSequenceNearHunk(
      List<String> mainTrimmed,
      List<String> subAdds,
      ParsedHunk hunk,
      int fileDelta,
      boolean strictContiguous) {
    if (subAdds.isEmpty() || mainTrimmed.isEmpty()) {
      return null;
    }
    int anchor = findContextAnchor(mainTrimmed, hunk, fileDelta);
    int expectedCenter = anchor >= 0 ? anchor : Math.max(0, hunk.newStart() - 1);
    int radius = Math.max(80, fileDelta + subAdds.size() * 4 + 40);
    int searchFrom = Math.max(0, expectedCenter - radius);
    int searchTo = Math.min(mainTrimmed.size() - 1, expectedCenter + radius);

    int[] best = null;
    int bestDistance = Integer.MAX_VALUE;
    String first = subAdds.get(0);
    int maxGap = Math.max(25, subAdds.size() * 3 + 12);

    for (int i = searchFrom; i <= searchTo; i++) {
      if (!first.equals(mainTrimmed.get(i))) {
        continue;
      }
      int pos = i;
      boolean allFound = true;
      for (int k = 1; k < subAdds.size(); k++) {
        String target = subAdds.get(k);
        int found = -1;
        if (strictContiguous) {
          int j = pos + 1;
          while (j < mainTrimmed.size() && mainTrimmed.get(j).isEmpty()) {
            j += 1;
          }
          if (j < mainTrimmed.size() && target.equals(mainTrimmed.get(j))) {
            found = j;
          }
        } else {
          int limit = Math.min(mainTrimmed.size() - 1, pos + maxGap);
          for (int j = pos + 1; j <= limit; j++) {
            if (target.equals(mainTrimmed.get(j))) {
              found = j;
              break;
            }
          }
        }
        if (found < 0) {
          allFound = false;
          break;
        }
        pos = found;
      }
      if (allFound) {
        int dist = Math.abs(i - expectedCenter);
        if (dist < bestDistance) {
          bestDistance = dist;
          best = new int[] {i, pos};
        }
      }
    }
    return best;
  }

  private static int findContextAnchor(List<String> mainTrimmed, ParsedHunk hunk, int fileDelta) {
    if (mainTrimmed.isEmpty()) {
      return -1;
    }
    int expected = Math.max(0, hunk.newStart() - 1);
    int radius = Math.max(100, fileDelta + 60);
    int from = Math.max(0, expected - radius);
    int to = Math.min(mainTrimmed.size() - 1, expected + radius);
    for (String ctx : hunk.ctxLines()) {
      String t = ctx.trim();
      if (t.length() < 4) {
        continue;
      }
      int best = -1;
      int bestDist = Integer.MAX_VALUE;
      for (int i = from; i <= to; i++) {
        if (t.equals(mainTrimmed.get(i))) {
          int d = Math.abs(i - expected);
          if (d < bestDist) {
            bestDist = d;
            best = i;
          }
        }
      }
      if (best >= 0) {
        return best;
      }
    }
    return -1;
  }

  private static boolean containsOrderedBlockInRange(
      List<String> mainTrimmed, List<String> seq, int start, int end) {
    if (seq.isEmpty() || mainTrimmed.isEmpty() || start > end) {
      return false;
    }
    int s = Math.max(0, start);
    int e = Math.min(mainTrimmed.size() - 1, end);
    String first = seq.get(0);
    for (int i = s; i <= e; i++) {
      if (!first.equals(mainTrimmed.get(i))) {
        continue;
      }
      int pos = i;
      boolean ok = true;
      for (int k = 1; k < seq.size(); k++) {
        String target = seq.get(k);
        int found = -1;
        for (int j = pos + 1; j <= Math.min(e, pos + 3); j++) {
          if (target.equals(mainTrimmed.get(j))) {
            found = j;
            break;
          }
        }
        if (found < 0) {
          ok = false;
          break;
        }
        pos = found;
      }
      if (ok) {
        return true;
      }
    }
    return false;
  }

  // ---------- 统一 Diff 解析与基线还原 ----------

  record ParsedHunk(
      int oldStart,
      int oldCount,
      int newStart,
      int newCount,
      List<String> rawLines,
      List<String> ctxLines,
      List<String> delLines,
      List<String> addLines) {}

  record ParsedFilePatch(
      String oldPath,
      String newPath,
      String changeType,
      String oldIndexBlob,
      String newIndexBlob,
      List<ParsedHunk> hunks) {
    String displayPath() {
      return blank(newPath) ? oldPath : newPath;
    }
  }

  record ApplyResult(boolean ok, String content, String error) {}

  static List<ParsedFilePatch> parseUnifiedPatch(String patchText) {
    List<ParsedFilePatch> result = new ArrayList<>();
    if (patchText == null || patchText.isEmpty()) {
      return result;
    }
    String norm = normEol(patchText);
    List<String> lines = splitLines(norm);
    int i = 0;
    while (i < lines.size()) {
      String line = lines.get(i);
      if (!line.startsWith("diff --git ")) {
        i += 1;
        continue;
      }
      String[] pair = parseDiffGitPaths(line);
      String oldPath = pair[0];
      String newPath = pair[1];
      String changeType = "MODIFY";
      String oldIndexBlob = "";
      String newIndexBlob = "";
      boolean binary = false;
      List<ParsedHunk> hunks = new ArrayList<>();
      i += 1;

      while (i < lines.size() && !lines.get(i).startsWith("diff --git ")) {
        String cur = lines.get(i);
        if (cur.startsWith("new file mode ")) {
          changeType = "ADD";
          i += 1;
        } else if (cur.startsWith("deleted file mode ")) {
          changeType = "DELETE";
          i += 1;
        } else if (cur.startsWith("rename from ")) {
          oldPath = unquoteGitPath(cur.substring("rename from ".length()).trim());
          changeType = "RENAME";
          i += 1;
        } else if (cur.startsWith("rename to ")) {
          newPath = unquoteGitPath(cur.substring("rename to ".length()).trim());
          changeType = "RENAME";
          i += 1;
        } else if (cur.startsWith("index ")) {
          String rest = cur.substring("index ".length()).trim();
          int sp = rest.indexOf(' ');
          String range = sp > 0 ? rest.substring(0, sp) : rest;
          int dots = range.indexOf("..");
          if (dots > 0) {
            oldIndexBlob = range.substring(0, dots);
            newIndexBlob = range.substring(dots + 2);
          }
          i += 1;
        } else if (cur.startsWith("Binary files ") || cur.equals("GIT binary patch")) {
          binary = true;
          i += 1;
        } else if (cur.startsWith("--- ")) {
          String p = cur.substring(4).trim();
          if ("/dev/null".equals(p)) {
            changeType = "ADD";
          } else {
            oldPath = stripDiffPrefix(p, "a/");
          }
          i += 1;
        } else if (cur.startsWith("+++ ")) {
          String p = cur.substring(4).trim();
          if ("/dev/null".equals(p)) {
            changeType = "DELETE";
          } else {
            newPath = stripDiffPrefix(p, "b/");
          }
          i += 1;
        } else if (cur.startsWith("@@ ")) {
          Matcher hm = HUNK_HEADER.matcher(cur);
          int oldStart = 0;
          int oldCount = 1;
          int newStart = 0;
          int newCount = 1;
          if (hm.matches()) {
            oldStart = Integer.parseInt(hm.group(1));
            oldCount = hm.group(2) == null ? 1 : Integer.parseInt(hm.group(2));
            newStart = Integer.parseInt(hm.group(3));
            newCount = hm.group(4) == null ? 1 : Integer.parseInt(hm.group(4));
          }
          List<String> raw = new ArrayList<>();
          List<String> ctx = new ArrayList<>();
          List<String> del = new ArrayList<>();
          List<String> add = new ArrayList<>();
          i += 1;
          while (i < lines.size()) {
            String hl = lines.get(i);
            if (hl.startsWith("diff --git ") || hl.startsWith("@@ ")) {
              break;
            }
            if (hl.startsWith(" ")) {
              raw.add(hl);
              ctx.add(hl.substring(1));
            } else if (hl.startsWith("-")) {
              raw.add(hl);
              del.add(hl.substring(1));
            } else if (hl.startsWith("+")) {
              raw.add(hl);
              add.add(hl.substring(1));
            } else if (hl.startsWith("\\ No newline at end of file")) {
              raw.add(hl);
            } else if (hl.isEmpty()) {
              // 末尾空行或无空格前缀的空上下文行
              int seenOld = ctx.size() + del.size();
              int seenNew = ctx.size() + add.size();
              if (seenOld < oldCount && seenNew < newCount) {
                raw.add(" ");
                ctx.add("");
              }
            }
            i += 1;
          }
          hunks.add(new ParsedHunk(oldStart, oldCount, newStart, newCount, raw, ctx, del, add));
        } else {
          i += 1;
        }
      }

      if (binary) {
        changeType = "BINARY";
      }
      result.add(new ParsedFilePatch(oldPath, newPath, changeType, oldIndexBlob, newIndexBlob, hunks));
    }
    return result;
  }

  static ApplyResult applyHunksToText(
      String baseText, List<ParsedHunk> hunks, boolean isNewFile) {
    if (isNewFile) {
      StringBuilder sb = new StringBuilder();
      boolean noNewlineAtEof = false;
      List<String> added = new ArrayList<>();
      for (ParsedHunk h : hunks) {
        for (int k = 0; k < h.rawLines().size(); k++) {
          String rl = h.rawLines().get(k);
          if (rl.startsWith("+")) {
            added.add(rl.substring(1));
          } else if (rl.startsWith("\\ No newline at end of file")) {
            noNewlineAtEof = true;
          }
        }
      }
      for (int i = 0; i < added.size(); i++) {
        sb.append(added.get(i));
        if (i + 1 < added.size() || !noNewlineAtEof) {
          sb.append('\n');
        }
      }
      return new ApplyResult(true, sb.toString(), "");
    }

    String normBase = normEol(baseText);
    boolean hadTrailingNewline = normBase.endsWith("\n");
    List<String> src = splitLines(normBase);
    if (hunks.isEmpty()) {
      return new ApplyResult(true, normBase, "");
    }

    List<String> out = new ArrayList<>(src.size() + 32);
    int srcCursor = 0;
    boolean endNoNewline = !hadTrailingNewline && !src.isEmpty();

    for (ParsedHunk h : hunks) {
      List<String> expectedOld = new ArrayList<>();
      List<String> replacement = new ArrayList<>();
      char prevKind = ' ';
      for (String rl : h.rawLines()) {
        if (rl.startsWith(" ")) {
          String v = rl.substring(1);
          expectedOld.add(v);
          replacement.add(v);
          prevKind = ' ';
        } else if (rl.startsWith("-")) {
          expectedOld.add(rl.substring(1));
          prevKind = '-';
        } else if (rl.startsWith("+")) {
          replacement.add(rl.substring(1));
          prevKind = '+';
        } else if (rl.startsWith("\\ No newline at end of file")) {
          if (prevKind == '+') {
            endNoNewline = true;
          } else if (prevKind == '-') {
            endNoNewline = false;
          }
        }
      }

      int targetIdx = h.oldStart() <= 0 ? 0 : h.oldStart() - 1;
      int matchIdx = findExactSlice(src, expectedOld, targetIdx, srcCursor);
      if (matchIdx < 0) {
        return new ApplyResult(
            false,
            "",
            "第 @@ -" + h.oldStart() + " 处上下文与基线不匹配");
      }
      while (srcCursor < matchIdx) {
        out.add(src.get(srcCursor));
        srcCursor += 1;
      }
      out.addAll(replacement);
      srcCursor = matchIdx + expectedOld.size();
    }
    while (srcCursor < src.size()) {
      out.add(src.get(srcCursor));
      srcCursor += 1;
    }

    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < out.size(); i++) {
      sb.append(out.get(i));
      if (i + 1 < out.size() || !endNoNewline) {
        sb.append('\n');
      }
    }
    return new ApplyResult(true, sb.toString(), "");
  }

  private static int findExactSlice(
      List<String> src, List<String> expected, int preferredIdx, int minIdx) {
    if (expected.isEmpty()) {
      return Math.max(minIdx, Math.min(preferredIdx, src.size()));
    }
    int maxStart = src.size() - expected.size();
    if (preferredIdx >= minIdx && preferredIdx <= maxStart && matchesAt(src, expected, preferredIdx)) {
      return preferredIdx;
    }
    int best = -1;
    int bestDist = Integer.MAX_VALUE;
    for (int i = minIdx; i <= maxStart; i++) {
      if (matchesAt(src, expected, i)) {
        int d = Math.abs(i - preferredIdx);
        if (d < bestDist) {
          bestDist = d;
          best = i;
        }
      }
    }
    return best;
  }

  private static boolean matchesAt(List<String> src, List<String> expected, int start) {
    for (int k = 0; k < expected.size(); k++) {
      if (!src.get(start + k).equals(expected.get(k))) {
        return false;
      }
    }
    return true;
  }

  // ---------- 只读 Git 查询与本地工作区保护 ----------

  record CommitMeta(String sha, String shortSha, String committedAt, String subject) {}

  record CommitDiffInfo(
      CommitMeta meta, Set<String> addedTrimmed, Set<String> removedTrimmed) {}

  private static final class CommitAgg {
    final String sha;
    final String shortSha;
    final String subject;
    final String committedAt;
    final Set<String> files = new LinkedHashSet<>();

    CommitAgg(CommitMeta m) {
      this.sha = m.sha();
      this.shortSha = m.shortSha();
      this.subject = m.subject();
      this.committedAt = m.committedAt();
    }
  }

  private List<CommitMeta> listCommitsTouchingFile(
      String gitBin, Path repoRoot, String baselineSha, String currentMainSha, ParsedFilePatch fp) {
    List<String> args = new ArrayList<>();
    args.addAll(
        List.of(
            "log",
            "--no-color",
            "-n",
            Integer.toString(MAX_LOG_COMMITS),
            "--format=%H%x1f%h%x1f%aI%x1f%s",
            baselineSha + ".." + currentMainSha,
            "--"));
    Set<String> paths = new LinkedHashSet<>();
    if (!blank(fp.oldPath())) paths.add(fp.oldPath());
    if (!blank(fp.newPath())) paths.add(fp.newPath());
    args.addAll(paths);

    GitResult res = runGit(gitBin, repoRoot, args.toArray(String[]::new));
    if (!res.ok() || res.stdout().isBlank()) {
      return List.of();
    }
    List<CommitMeta> out = new ArrayList<>();
    for (String line : splitLines(normEol(res.stdout()))) {
      if (line.isBlank()) continue;
      String[] parts = line.split("\u001f", 4);
      if (parts.length < 4) continue;
      out.add(
          new CommitMeta(
              parts[0].trim().toLowerCase(Locale.ROOT),
              parts[1].trim().toLowerCase(Locale.ROOT),
              parts[2].trim(),
              sanitize(parts[3].trim(), repoRoot)));
    }
    return out;
  }

  private List<CommitDiffInfo> loadCommitDiffsForFile(
      String gitBin, Path repoRoot, String baselineSha, String currentMainSha, ParsedFilePatch fp) {
    if (baselineSha.equals(currentMainSha)) {
      return List.of();
    }
    List<String> args = new ArrayList<>();
    args.addAll(
        List.of(
            "log",
            "-p",
            // 合并提交只取相对第一父的净差异：-m 会额外输出“主线相对第二父”的反向差异，
            // 把主线本就存在的旧行标成 '+'，进而被误当作主线新增证据。
            "--diff-merges=first-parent",
            // --diff-merges=first-parent 并不限制提交遍历范围：合并点丢弃旁支改动时，路径简化仍可能
            // 展开第二父并输出被丢弃的旁支普通提交 '+' 行，被误当作主线新增佐证。--first-parent 才把
            // 遍历实际限制在主线第一父链上（被采纳的旁支净变更已体现在合并提交相对第一父的 diff 中）。
            "--first-parent",
            // 路径限定下默认历史简化会把“相对第一父有改动、但与后续父提交 TREESAME”的干净合入合并提交裁剪掉，
            // --show-pulls 让这类合并提交仍输出相对第一父的净差异，避免把主线合入误判为缺少历史提交佐证。
            "--show-pulls",
            "--no-color",
            "-U0",
            "-n",
            Integer.toString(MAX_LOG_COMMITS),
            "--format=SAYHI_COMMIT%x1f%H%x1f%h%x1f%aI%x1f%s",
            baselineSha + ".." + currentMainSha,
            "--"));
    Set<String> paths = new LinkedHashSet<>();
    if (!blank(fp.oldPath())) paths.add(fp.oldPath());
    if (!blank(fp.newPath())) paths.add(fp.newPath());
    args.addAll(paths);

    GitResult res = runGit(gitBin, repoRoot, args.toArray(String[]::new));
    if (!res.ok() || res.stdout().isBlank()) {
      return List.of();
    }

    List<CommitDiffInfo> out = new ArrayList<>();
    CommitMeta curMeta = null;
    Set<String> curAdded = null;
    Set<String> curRemoved = null;
    for (String line : splitLines(normEol(res.stdout()))) {
      if (line.startsWith("SAYHI_COMMIT\u001f")) {
        if (curMeta != null) {
          out.add(new CommitDiffInfo(curMeta, curAdded, curRemoved));
        }
        String[] parts = line.split("\u001f", 5);
        if (parts.length >= 5) {
          curMeta =
              new CommitMeta(
                  parts[1].trim().toLowerCase(Locale.ROOT),
                  parts[2].trim().toLowerCase(Locale.ROOT),
                  parts[3].trim(),
                  sanitize(parts[4].trim(), repoRoot));
          curAdded = new LinkedHashSet<>();
          curRemoved = new LinkedHashSet<>();
        } else {
          curMeta = null;
        }
        continue;
      }
      if (curMeta == null) {
        continue;
      }
      if (line.startsWith("+") && !line.startsWith("+++ ")) {
        String t = line.substring(1).trim();
        if (!t.isEmpty()) curAdded.add(t);
      } else if (line.startsWith("-") && !line.startsWith("--- ")) {
        String t = line.substring(1).trim();
        if (!t.isEmpty()) curRemoved.add(t);
      }
    }
    if (curMeta != null) {
      out.add(new CommitDiffInfo(curMeta, curAdded, curRemoved));
    }
    return out;
  }

  private List<String> matchCommitsForAddedText(
      List<CommitDiffInfo> diffs,
      String patchedText,
      List<CommitMeta> fallback,
      String path,
      Map<String, CommitAgg> agg) {
    Set<String> subLines = new LinkedHashSet<>();
    for (String line : splitLines(normEol(patchedText))) {
      String t = line.trim();
      if (!t.isEmpty()) subLines.add(t);
    }
    List<CommitMeta> hits = new ArrayList<>();
    for (CommitDiffInfo cd : diffs) {
      for (String s : subLines) {
        if (cd.addedTrimmed().contains(s)) {
          hits.add(cd.meta());
          break;
        }
      }
    }
    return recordCommitMetas(hits, fallback, path, agg);
  }

  private static List<String> recordCommitMetas(
      List<CommitMeta> primary,
      List<CommitMeta> fallback,
      String path,
      Map<String, CommitAgg> agg) {
    List<CommitMeta> chosen = (primary != null && !primary.isEmpty()) ? primary : fallback;
    return recordCommits(chosen, path, agg);
  }

  private static List<String> recordCommits(
      List<CommitMeta> commits, String path, Map<String, CommitAgg> agg) {
    if (commits == null || commits.isEmpty()) {
      return List.of();
    }
    List<String> shorts = new ArrayList<>();
    for (CommitMeta m : commits) {
      CommitAgg entry = agg.computeIfAbsent(m.sha(), k -> new CommitAgg(m));
      entry.files.add(path);
      if (!shorts.contains(m.shortSha())) {
        shorts.add(m.shortSha());
      }
    }
    return List.copyOf(shorts);
  }

  private List<WorkspaceOverlap> inspectWorkspaceOverlaps(
      String gitBin, Path repoRoot, Set<String> patchPaths) {
    GitResult status =
        runGit(
            gitBin,
            repoRoot,
            "status",
            "--porcelain=v1",
            "-z",
            "--untracked-files=all",
            "--no-renames");
    if (!status.ok() || status.stdout().isEmpty()) {
      return List.of();
    }
    List<WorkspaceOverlap> out = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    String[] entries = status.stdout().split("\0", -1);
    for (int i = 0; i < entries.length; i++) {
      String entry = entries[i];
      if (entry.length() < 4) continue;
      String xy = entry.substring(0, 2);
      String rawPath = entry.substring(3);
      String origPath = null;
      if ((xy.charAt(0) == 'R' || xy.charAt(0) == 'C') && i + 1 < entries.length) {
        origPath = entries[++i];
      }
      List<String> candidates = origPath == null ? List.of(rawPath) : List.of(rawPath, origPath);
      for (String candidatePath : candidates) {
        if (!patchPaths.contains(candidatePath) || !seen.add(candidatePath)) {
          continue;
        }
        String kind;
        String kindLabel;
        if ("??".equals(xy)) {
          kind = "UNTRACKED";
          kindLabel = "未跟踪文件";
        } else if (xy.charAt(0) != ' ' && xy.charAt(1) != ' ') {
          kind = "BOTH";
          kindLabel = "暂存与工作区改动";
        } else if (xy.charAt(0) != ' ') {
          kind = "STAGED";
          kindLabel = "暂存区改动";
        } else {
          kind = "MODIFIED";
          kindLabel = "本地未提交改动";
        }
        out.add(
            new WorkspaceOverlap(
                candidatePath,
                kind,
                kindLabel,
                "与本次补丁路径重叠；本次只读预检未触碰该文件，人工合入前请先保护并妥善处理本地改动"));
      }
    }
    out.sort(Comparator.comparing(WorkspaceOverlap::path));
    return out;
  }

  private boolean isValidGitRepo(String gitBin, Path repoRoot) {
    GitResult res = runGit(gitBin, repoRoot, "rev-parse", "--is-inside-work-tree");
    return res.ok() && "true".equalsIgnoreCase(res.stdout().trim());
  }

  private String gitShowText(String gitBin, Path repoRoot, String commitSha, String relPath) {
    GitResult res = runGit(gitBin, repoRoot, "show", commitSha + ":" + relPath);
    return res.ok() ? res.stdout() : null;
  }

  private String gitBlobId(String gitBin, Path repoRoot, String commitSha, String relPath) {
    GitResult res = runGit(gitBin, repoRoot, "rev-parse", "--verify", "--quiet", commitSha + ":" + relPath);
    return res.ok() ? res.stdout().trim().toLowerCase(Locale.ROOT) : "";
  }

  private record GitResult(int exitCode, String stdout, boolean truncated) {
    boolean ok() {
      return exitCode == 0 && !truncated;
    }
  }

  private GitResult runGit(String gitBin, Path repoRoot, String... gitArgs) {
    String nullDev = nullDevice();
    List<String> cmd = new ArrayList<>(gitArgs.length + 14);
    cmd.add(gitBin);
    cmd.add("--no-optional-locks");
    cmd.add("-C");
    cmd.add(repoRoot.toString());
    cmd.add("-c");
    cmd.add("core.hooksPath=" + nullDev);
    cmd.add("-c");
    cmd.add("core.fsmonitor=false");
    cmd.add("-c");
    cmd.add("core.attributesFile=" + nullDev);
    cmd.add("-c");
    cmd.add("core.quotepath=false");
    cmd.addAll(List.of(gitArgs));
    return execGitProcess(cmd, repoRoot);
  }

  private GitResult runGitInDir(String gitBin, Path workDir, String... gitArgs) {
    List<String> cmd = new ArrayList<>(gitArgs.length + 1);
    cmd.add(gitBin);
    cmd.addAll(List.of(gitArgs));
    return execGitProcess(cmd, workDir);
  }

  private GitResult execGitProcess(List<String> cmd, Path workDir) {
    String nullDev = nullDevice();
    Process process = null;
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd);
      pb.directory(workDir.toFile());
      pb.environment().keySet().removeIf(k -> k.toUpperCase(Locale.ROOT).startsWith("GIT_"));
      pb.environment().put("GIT_TERMINAL_PROMPT", "0");
      pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
      pb.environment().put("GIT_CONFIG_GLOBAL", nullDev);
      pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
      pb.redirectError(ProcessBuilder.Redirect.DISCARD);
      process = pb.start();
      try {
        process.getOutputStream().close();
      } catch (IOException ignored) {
      }
      final Process proc = process;
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      AtomicBoolean truncated = new AtomicBoolean(false);
      Thread reader =
          new Thread(
              () -> {
                try (InputStream in = proc.getInputStream()) {
                  byte[] buf = new byte[8192];
                  int n;
                  while ((n = in.read(buf)) != -1) {
                    int remaining = MAX_GIT_BYTES - out.size();
                    if (remaining > 0) {
                      out.write(buf, 0, Math.min(n, remaining));
                    }
                    if (n > remaining) {
                      truncated.set(true);
                      proc.destroyForcibly();
                      break;
                    }
                  }
                } catch (IOException ignored) {
                }
              },
              "preflight-git-reader");
      reader.setDaemon(true);
      reader.start();
      boolean finished = proc.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (!finished) {
        proc.destroyForcibly();
        reader.join(1000);
        return new GitResult(-1, "", true);
      }
      reader.join(2000);
      return new GitResult(proc.exitValue(), out.toString(StandardCharsets.UTF_8), truncated.get());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      if (process != null) process.destroyForcibly();
      return new GitResult(-1, "", true);
    } catch (Exception e) {
      if (process != null) process.destroyForcibly();
      return new GitResult(-1, "", true);
    }
  }

  // ---------- 规范中文报告（后端单一事实源，工作台原样展示与复制） ----------

  private static String renderChineseReport(PreflightReport r) {
    StringBuilder sb = new StringBuilder(2048);
    sb.append("# 交付预检报告（只读）\n\n");
    sb.append("- **综合结论**：").append(r.verdictLabel()).append("（").append(r.verdict()).append("）\n");
    sb.append("- **放行判定**：").append(r.releaseActionLabel()).append("\n");
    sb.append("- **隔离内容比对**：").append(r.contentVerdictLabel()).append("\n");
    sb.append("- **所属项目**：").append(r.projectName()).append("（").append(r.projectId()).append("）\n");
    sb.append("- **工单编号**：").append(r.shortRunId()).append("（完整：").append(r.runId()).append("）\n");
    if (!blank(r.runTitle())) {
      sb.append("- **工单标题**：").append(r.runTitle()).append("\n");
    }
    sb.append("- **目标分支 / 实时主线**：")
        .append(blank(r.targetBranch()) ? "未解析" : r.targetBranch())
        .append(" @ ")
        .append(blank(r.currentMainSha()) ? "无法解析" : shortSha(r.currentMainSha()));
    if (r.commitsAhead() >= 0 && !blank(r.baselineSha())) {
      sb.append("（相对基线 ").append(shortSha(r.baselineSha()));
      if (r.commitsAhead() == 0) {
        sb.append(" 无新增提交）");
      } else {
        sb.append(" 前进 ").append(r.commitsAhead()).append(" 个提交）");
      }
    }
    sb.append("\n");
    sb.append("- **检查时间（北京时间）**：").append(formatCnTime(r.checkedAt())).append("\n");
    sb.append("- **只读声明**：").append(r.readOnlyStatement()).append("\n\n");

    sb.append("## 一、版本绑定与八项证据链核对\n\n");
    sb.append("| 要素 | 状态 | 当前核验值 | 核对说明 |\n");
    sb.append("| --- | --- | --- | --- |\n");
    for (EvidenceItem item : r.evidences()) {
      sb.append("| ")
          .append(mdCell(item.label()))
          .append(" | ")
          .append(mdCell(item.statusLabel()))
          .append(" | ")
          .append(mdCell(blank(item.value()) ? "—" : item.value()))
          .append(" | ")
          .append(mdCell(item.detail()))
          .append(" |\n");
    }

    sb.append("\n## 二、关联主线提交与文件影响明细\n\n");
    if (r.relatedCommits().isEmpty()) {
      sb.append("- 关联主线提交：无（基线与主线一致，或主线未触及本补丁文件）。\n\n");
    } else {
      sb.append("经实际文件路径与差异核实的关联主线提交（共 ").append(r.relatedCommits().size()).append(" 个）：\n");
      for (RelatedCommit c : r.relatedCommits()) {
        sb.append("- `")
            .append(c.shortSha())
            .append("` ")
            .append(c.subject())
            .append("（触及本补丁 ")
            .append(c.touchedPatchFiles())
            .append(" 个文件：")
            .append(String.join("、", c.files()))
            .append("）\n");
      }
      sb.append("\n");
    }

    if (r.fileImpacts().isEmpty()) {
      sb.append("暂无可比对的补丁文件。\n\n");
    } else {
      sb.append("| 文件路径 | 共享文件 | 变更类型 | 隔离比对结论 | 关联提交 | 核对依据 |\n");
      sb.append("| --- | --- | --- | --- | --- | --- |\n");
      for (FileImpact f : r.fileImpacts()) {
        sb.append("| ")
            .append(mdCell(f.path()))
            .append(" | ")
            .append(f.sharedFile() ? "是" : "否")
            .append(" | ")
            .append(mdCell(f.changeTypeLabel()))
            .append(" | ")
            .append(mdCell(f.statusLabel()))
            .append(" | ")
            .append(f.relatedCommits().isEmpty() ? "—" : mdCell(String.join("、", f.relatedCommits())))
            .append(" | ")
            .append(mdCell(f.basis()))
            .append(" |\n");
      }
      sb.append("\n");
    }

    sb.append("## 三、共享文件逐项核对\n\n");
    if (r.sharedFiles().isEmpty()) {
      sb.append("本次补丁涉及的文件在基线至当前主线之间未发生主线交叉改动，无共享文件冲突面。\n\n");
    } else {
      for (int i = 0; i < r.sharedFiles().size(); i++) {
        FileImpact sf = r.sharedFiles().get(i);
        sb.append(i + 1)
            .append(". `")
            .append(sf.path())
            .append("` — **")
            .append(sf.statusLabel())
            .append("**")
            .append(
                sf.relatedCommits().isEmpty()
                    ? ""
                    : "（关联提交：" + String.join("、", sf.relatedCommits()) + "）")
            .append("：")
            .append(sf.basis());
        if (!blank(sf.conflictDetail())) {
          sb.append("；冲突详情：").append(sf.conflictDetail());
        }
        sb.append("\n");
      }
      sb.append("\n");
    }

    sb.append("## 四、本地工作区保护提示\n\n");
    if (r.workspaceOverlaps().isEmpty()) {
      sb.append("未发现与本补丁路径重叠的未跟踪文件或本地未提交改动；本次预检未触碰主线、工作区或远端。\n\n");
    } else {
      sb.append("检测到目标仓库本地工作区存在以下重叠路径（已严格保护、未改动）：\n");
      for (WorkspaceOverlap ov : r.workspaceOverlaps()) {
        sb.append("- `")
            .append(ov.path())
            .append("`（")
            .append(ov.kindLabel())
            .append("）：")
            .append(ov.note())
            .append("\n");
      }
      sb.append("\n");
    }

    sb.append("## 五、阻断原因与下一步建议\n\n");
    if (r.blockingReasons().isEmpty()) {
      sb.append("- **阻断原因**：无。\n");
    } else {
      sb.append("**阻断原因**：\n");
      for (int i = 0; i < r.blockingReasons().size(); i++) {
        sb.append(i + 1).append(". ").append(r.blockingReasons().get(i)).append("\n");
      }
    }
    if (!r.warnings().isEmpty()) {
      sb.append("\n**注意事项**：\n");
      for (String w : r.warnings()) {
        sb.append("- ").append(w).append("\n");
      }
    }
    sb.append("\n**下一步建议**：\n");
    for (int i = 0; i < r.nextSteps().size(); i++) {
      sb.append(i + 1).append(". ").append(r.nextSteps().get(i)).append("\n");
    }
    return sb.toString();
  }

  private static List<String> buildNextSteps(
      String verdict,
      String targetBranch,
      String currentMainSha,
      List<RelatedCommit> relatedCommits,
      List<EvidenceItem> evidences,
      List<WorkspaceOverlap> workspaceOverlaps,
      List<FileImpact> sharedFiles) {
    List<String> steps = new ArrayList<>();
    switch (verdict) {
      case ExternalDeliveryPreflightModels.VERDICT_INCLUDED -> {
        String commits = formatShortCommitList(relatedCommits);
        steps.add(
            "主线 "
                + (blank(targetBranch) ? "main" : targetBranch)
                + " 已完整包含本补丁变更"
                + (commits.isEmpty() ? "" : "（对应提交 " + commits + "）")
                + "，请勿重复合入或创建重复提交。");
        steps.add("如需收尾归档，请在原工单核对关联提交并保留原有会话、用量与审批记录。");
      }
      case ExternalDeliveryPreflightModels.VERDICT_CONFLICT -> {
        steps.add(
            "基于当前实时主线 "
                + (blank(targetBranch) ? "main" : targetBranch)
                + (blank(currentMainSha) ? "" : " @ " + shortSha(currentMainSha))
                + " 重新在隔离副本中整理补丁并解决上述冲突/分歧。");
        steps.add("完成新版本补丁后，重新执行编译验证、独立复核与本人审批，再重新发起交付预检。");
      }
      case ExternalDeliveryPreflightModels.VERDICT_REAPPROVAL_REQUIRED -> {
        for (EvidenceItem e : evidences) {
          if (ExternalDeliveryPreflightModels.EVIDENCE_PASS.equals(e.status())) continue;
          if ("humanDecision".equals(e.key())) {
            steps.add("请核对当前最终补丁与独立复核版本，在外部工作台由本人提交有效批准决定（不得使用内部审批替代）。");
          } else if ("independentReview".equals(e.key())) {
            steps.add("请对当前最终补丁版本重新发起独立复核并取得 PASS（0 阻断）回执。");
          } else if ("compileSummary".equals(e.key())) {
            steps.add("请按当前最终补丁版本执行离线编译并登记绑定到同一 patchSha256 的编译摘要。");
          } else if ("finalPatch".equals(e.key())) {
            steps.add("请核查补丁文件是否被改写或损坏，重新采集完整补丁并走完整复核审批链。");
          } else if ("project".equals(e.key())) {
            steps.add("请核对项目登记与清单命名空间（仅允许 external 外部工单），严禁与内部流程混用。");
          }
        }
        if (steps.isEmpty()) {
          steps.add("补齐上述缺失或失配的证据项后，重新点击「交付预检（只读）」核验。");
        }
      }
      default -> {
        steps.add(
            "八项证据链与隔离内容比对均已通过（实时主线 "
                + (blank(targetBranch) ? "main" : targetBranch)
                + " @ "
                + shortSha(currentMainSha)
                + "），可按项目既定人工合入流程处理；本预检不自动执行合并、提交、推送、建 PR 或部署。");
        if (!sharedFiles.isEmpty()) {
          steps.add("本补丁涉及 " + sharedFiles.size() + " 个共享文件，人工合入时建议按三方合并结果再次核对共享文件差异。");
        }
      }
    }
    if (!workspaceOverlaps.isEmpty()) {
      steps.add("目标仓库本地工作区存在重叠的未跟踪文件或本地未提交改动，任何后续人工操作前请先备份或妥善保护。");
    }
    return steps;
  }

  // ---------- 辅助方法与严格脱敏 ----------

  private String resolveGitBin() {
    List<String> candidates = new ArrayList<>();
    if (autonomyService != null && !blank(autonomyService.gitBin())) {
      candidates.add(autonomyService.gitBin().trim());
    }
    if (!blank(configuredGitBin)) {
      candidates.add(configuredGitBin);
    }
    candidates.add("/usr/bin/git");
    candidates.add("/opt/homebrew/bin/git");
    candidates.add("/usr/local/bin/git");
    for (String c : candidates) {
      if (blank(c)) continue;
      try {
        Path p = Paths.get(c);
        if (p.isAbsolute() && Files.isRegularFile(p) && Files.isExecutable(p)) {
          return p.toRealPath().toString();
        }
      } catch (Exception ignored) {
      }
    }
    return "";
  }

  private static Path resolveRepoRoot(JsonNode projectJson) {
    String rootStr = projectJson == null ? "" : text(projectJson, "root").trim();
    if (rootStr.isEmpty()) {
      return null;
    }
    try {
      Path p = Paths.get(rootStr);
      if (!p.isAbsolute()) {
        return null;
      }
      Path real = p.toRealPath();
      return Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS) ? real : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private String resolveTargetBranch(
      ExternalHubService.PreflightInput input, Path repoRoot, String gitBin) {
    String declared =
        firstNonBlank(
            text(input.worktreeJson(), "targetBranch"),
            text(input.worktreeJson(), "baseBranch"),
            text(input.manifest(), "targetBranch"),
            text(input.manifest(), "baseBranch"),
            text(input.projectJson(), "targetBranch"),
            text(input.projectJson(), "defaultBranch"),
            text(input.projectJson(), "branch"));
    if (!blank(declared)) {
      return declared.startsWith("refs/heads/")
          ? declared.substring("refs/heads/".length())
          : declared;
    }
    if (repoRoot != null && !gitBin.isEmpty()) {
      GitResult hasMain = runGit(gitBin, repoRoot, "rev-parse", "--verify", "--quiet", "refs/heads/main");
      if (hasMain.ok()) {
        return "main";
      }
      GitResult cur = runGit(gitBin, repoRoot, "symbolic-ref", "--short", "HEAD");
      if (cur.ok() && !cur.stdout().isBlank()) {
        return cur.stdout().trim();
      }
    }
    return "main";
  }

  private static String resolveBaselineSha(ExternalHubService.PreflightInput input) {
    String fromWt =
        firstNonBlank(
            text(input.worktreeJson(), "baseRevision"),
            text(input.worktreeJson(), "baseline"),
            text(input.worktreeJson(), "baseSha"));
    if (!blank(fromWt)) {
      return fromWt.trim().toLowerCase(Locale.ROOT);
    }
    String fromManifest =
        firstNonBlank(
            text(input.manifest(), "baseRevision"),
            text(input.manifest(), "baseline"),
            text(input.manifest(), "baseSha"));
    if (!blank(fromManifest)) {
      return fromManifest.trim().toLowerCase(Locale.ROOT);
    }
    if (input.revisions() != null) {
      for (int i = input.revisions().size() - 1; i >= 0; i--) {
        ExternalHubModels.RevisionRecord r = input.revisions().get(i);
        if (r != null && !blank(r.baseline())) {
          return r.baseline().trim().toLowerCase(Locale.ROOT);
        }
      }
    }
    return "";
  }

  private String sanitize(String raw, Path repoRoot) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    String s = SecretRedactor.redact(raw);
    if (repoRoot != null) {
      s = s.replace(repoRoot.toString(), "<repo>");
    }
    if (hubService.root() != null) {
      s = s.replace(hubService.root().toString(), "<external-data>");
    }
    s = AUTH_URL_RE.matcher(s).replaceAll("https://[已脱敏]@");
    s = ABS_PATH_RE.matcher(s).replaceAll("[已隐藏本机路径]");
    return s;
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
              });
    } catch (IOException ignored) {
    }
  }

  private static EvidenceItem evidence(
      String key, String label, String status, String value, String boundPatchSha, String detail) {
    return new EvidenceItem(
        key, label, status, evidenceStatusLabel(status), value, boundPatchSha, detail);
  }

  private static String evidenceStatusLabel(String status) {
    return switch (safe(status)) {
      case ExternalDeliveryPreflightModels.EVIDENCE_PASS -> "通过";
      case ExternalDeliveryPreflightModels.EVIDENCE_MISSING -> "缺失";
      case ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH -> "失配";
      case ExternalDeliveryPreflightModels.EVIDENCE_INVALID -> "无效";
      case ExternalDeliveryPreflightModels.EVIDENCE_FAILED -> "失败";
      default -> "未知";
    };
  }

  private static String verdictLabel(String verdict) {
    return switch (safe(verdict)) {
      case ExternalDeliveryPreflightModels.VERDICT_INCLUDED -> "已包含";
      case ExternalDeliveryPreflightModels.VERDICT_APPLICABLE -> "可直接应用";
      case ExternalDeliveryPreflightModels.VERDICT_CONFLICT -> "存在冲突";
      case ExternalDeliveryPreflightModels.VERDICT_REAPPROVAL_REQUIRED -> "需重新审批";
      default -> "未知";
    };
  }

  private static String contentVerdictLabel(String cv) {
    return switch (safe(cv)) {
      case ExternalDeliveryPreflightModels.CONTENT_INCLUDED -> "已包含";
      case ExternalDeliveryPreflightModels.CONTENT_APPLICABLE -> "可直接应用";
      case ExternalDeliveryPreflightModels.CONTENT_CONFLICT -> "存在冲突";
      default -> "无法比对";
    };
  }

  private static String fileStatusLabel(String status) {
    return switch (safe(status)) {
      case ExternalDeliveryPreflightModels.FILE_INCLUDED -> "已包含";
      case ExternalDeliveryPreflightModels.FILE_INCLUDED_INTEGRATED -> "已包含（经共享文档/多补丁整合）";
      case ExternalDeliveryPreflightModels.FILE_APPLICABLE -> "可直接应用";
      case ExternalDeliveryPreflightModels.FILE_CONFLICT -> "存在冲突";
      default -> "无法核对";
    };
  }

  private static String changeTypeLabel(String changeType) {
    return switch (safe(changeType)) {
      case "ADD" -> "新增";
      case "DELETE" -> "删除";
      case "RENAME" -> "重命名";
      case "BINARY" -> "二进制";
      default -> "修改";
    };
  }

  private static boolean isSafeBranchName(String branch) {
    return SAFE_BRANCH.matcher(branch).matches()
        && !branch.contains("..")
        && !branch.endsWith(".lock")
        && !branch.endsWith("/")
        && !branch.contains("//")
        && !branch.contains("@{");
  }

  static boolean isSafeRepoRelativePath(String path) {
    if (blank(path)
        || path.startsWith("/")
        || path.endsWith("/")
        || path.contains("\\")
        || path.contains("\0")
        || path.contains("\r")
        || path.contains("\n")) {
      return false;
    }
    for (String seg : path.split("/", -1)) {
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || ".git".equalsIgnoreCase(seg)) {
        return false;
      }
    }
    return true;
  }

  private static String[] parseDiffGitPaths(String diffGitLine) {
    String rest = diffGitLine.substring("diff --git ".length()).trim();
    if (rest.startsWith("\"")) {
      int closeFirst = findClosingQuote(rest, 1);
      if (closeFirst > 1 && closeFirst + 1 < rest.length()) {
        String p1 = stripDiffPrefix(rest.substring(0, closeFirst + 1), "a/");
        String p2 = stripDiffPrefix(rest.substring(closeFirst + 1).trim(), "b/");
        return new String[] {p1, p2};
      }
    }
    int quotedSecond = rest.indexOf(" \"b/");
    if (quotedSecond > 0) {
      String p1 = stripDiffPrefix(rest.substring(0, quotedSecond).trim(), "a/");
      String p2 = stripDiffPrefix(rest.substring(quotedSecond + 1).trim(), "b/");
      return new String[] {p1, p2};
    }
    int idx = rest.indexOf(" b/");
    if (idx > 0) {
      String p1 = stripDiffPrefix(rest.substring(0, idx).trim(), "a/");
      String p2 = stripDiffPrefix(rest.substring(idx + 1).trim(), "b/");
      return new String[] {p1, p2};
    }
    String fallback = unquoteGitPath(ExternalDiffParser.extractFileName(diffGitLine));
    return new String[] {fallback, fallback};
  }

  private static int findClosingQuote(String s, int from) {
    for (int i = from; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\\') {
        i += 1;
      } else if (c == '"') {
        return i;
      }
    }
    return -1;
  }

  private static String stripDiffPrefix(String raw, String prefix) {
    String u = unquoteGitPath(raw);
    return u.startsWith(prefix) ? u.substring(prefix.length()) : u;
  }

  private static String unquoteGitPath(String raw) {
    if (raw == null) return "";
    String s = raw.trim();
    if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
      String inner = s.substring(1, s.length() - 1);
      ByteArrayOutputStream bytes = new ByteArrayOutputStream(inner.length() * 2);
      for (int i = 0; i < inner.length(); ) {
        char c = inner.charAt(i);
        if (c == '\\' && i + 1 < inner.length()) {
          char next = inner.charAt(i + 1);
          if (next >= '0' && next <= '7' && i + 3 < inner.length()) {
            char d2 = inner.charAt(i + 2);
            char d3 = inner.charAt(i + 3);
            if (d2 >= '0' && d2 <= '7' && d3 >= '0' && d3 <= '7') {
              int val = ((next - '0') << 6) | ((d2 - '0') << 3) | (d3 - '0');
              if (val <= 0xFF) {
                bytes.write(val);
                i += 4;
                continue;
              }
            }
          }
          switch (next) {
            case '"' -> {
              bytes.write('"');
              i += 2;
            }
            case '\\' -> {
              bytes.write('\\');
              i += 2;
            }
            case 'a' -> {
              bytes.write(0x07);
              i += 2;
            }
            case 'b' -> {
              bytes.write(0x08);
              i += 2;
            }
            case 'f' -> {
              bytes.write(0x0c);
              i += 2;
            }
            case 'n' -> {
              bytes.write('\n');
              i += 2;
            }
            case 'r' -> {
              bytes.write('\r');
              i += 2;
            }
            case 't' -> {
              bytes.write('\t');
              i += 2;
            }
            case 'v' -> {
              bytes.write(0x0b);
              i += 2;
            }
            default -> {
              bytes.write('\\');
              i += 1;
            }
          }
        } else {
          int cp = inner.codePointAt(i);
          if (cp < 0x80) {
            bytes.write(cp);
          } else {
            byte[] utf8 = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
            bytes.write(utf8, 0, utf8.length);
          }
          i += Character.charCount(cp);
        }
      }
      return bytes.toString(StandardCharsets.UTF_8);
    }
    return s;
  }

  private static int countConflictMarkers(String merged) {
    if (merged == null || merged.isEmpty()) return 0;
    int count = 0;
    for (String line : splitLines(normEol(merged))) {
      if (line.startsWith("<<<<<<< ")) {
        count += 1;
      }
    }
    return count;
  }

  private static String formatShortCommitList(List<RelatedCommit> commits) {
    if (commits == null || commits.isEmpty()) return "";
    List<String> parts = new ArrayList<>();
    for (RelatedCommit c : commits) {
      parts.add(c.shortSha());
    }
    return String.join("、", parts);
  }

  private static String formatCnTime(String iso) {
    if (blank(iso)) return "—";
    try {
      return CN_TIME.format(Instant.parse(iso.trim()));
    } catch (Exception ignored) {
      return iso;
    }
  }

  private static String mdCell(String s) {
    return safe(s).replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
  }

  static String normEol(String text) {
    if (text == null) return "";
    return text.replace("\r\n", "\n").replace("\r", "\n");
  }

  static List<String> splitLines(String norm) {
    if (norm == null || norm.isEmpty()) {
      return List.of();
    }
    String[] arr = norm.split("\n", -1);
    int limit = (arr.length > 0 && norm.endsWith("\n")) ? arr.length - 1 : arr.length;
    List<String> out = new ArrayList<>(limit);
    for (int i = 0; i < limit; i++) {
      out.add(arr[i]);
    }
    return out;
  }

  private static String nullDevice() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
        ? "NUL"
        : "/dev/null";
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static String text(JsonNode n, String field) {
    return n == null ? "" : n.path(field).asText("");
  }

  private static String firstNonBlank(String... values) {
    for (String v : values) {
      if (!blank(v)) return v.trim();
    }
    return "";
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  private static String safe(String s) {
    return s == null ? "" : s;
  }

  private static String shortSha(String sha) {
    if (blank(sha)) return "";
    String s = sha.trim();
    return s.length() <= 12 ? s : s.substring(0, 12);
  }

  private static String clip(String s, int max) {
    if (s == null || s.length() <= max) return safe(s);
    return s.substring(0, Math.max(0, max - 1)) + "…";
  }
}
