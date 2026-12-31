package dev.sayhi.agent.hub.external;

import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.PreflightReport;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.RelatedCommit;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightService.ApplyResult;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightService.CommitDiffInfo;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightService.CommitMeta;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightService.HunkMatchSummary;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightService.ParsedFilePatch;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightService.ParsedHunk;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.CurrentContainmentInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.DeliveryEligibilityInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.HistoricalIntegrationInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.SourceMetadata;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.SubsequentChangeInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseSourceConfig.AuthoritativeMainlineProfile;
import dev.sayhi.agent.hub.external.ExternalReleaseSourceConfig.FreshnessCheck;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 纯只读、通用化、基于内容级证据的历史合入 / 后续演进 / 当前包含 / 隔离副本滞后核验引擎。
 *
 * <p>原则：绝不写死项目、提交、仓库名或本机路径；绝不凭提交说明、关联文件、同名分支或日志猜测合入；
 * 所有 Git 调用纯只读；覆盖 L1 单提交精确合入与 L2 共享文件整合提交；严格区分历史曾合入、后续改写或回退、
 * 当前包含、隔离副本滞后与交付预检门槛；证据不足一律未核实。
 */
final class ExternalHistoricalVerifier {

  private static final Pattern SHA40_RE = Pattern.compile("^[a-f0-9]{40}$");
  private static final String EMPTY_TREE_SHA = "4b825dc642cb6eb9a060e54bf8d69288fbee4904";
  private static final long GIT_TIMEOUT_SECONDS = 12L;
  private static final int MAX_GIT_BYTES = 16 * 1024 * 1024;
  private static final int MAX_CANDIDATE_COMMITS = 240;
  private static final int MAX_DEEP_INSPECT_COMMITS = 40;
  private static final int MAX_LATER_COMMITS = 40;
  private static final int MAX_SIBLING_RUNS_SCAN = 40;

  private final ExternalHubService hubService;
  private final ExternalReleaseSourceConfig sourceConfig;

  ExternalHistoricalVerifier(ExternalHubService hubService, ExternalReleaseSourceConfig sourceConfig) {
    this.hubService = hubService;
    this.sourceConfig = sourceConfig;
  }

  record VerificationOutcome(
      HistoricalIntegrationInfo historicalIntegration,
      SubsequentChangeInfo subsequentChange,
      CurrentContainmentInfo currentContainment,
      DeliveryEligibilityInfo deliveryEligibility,
      SourceMetadata isolatedWorkbenchSource,
      SourceMetadata authoritativeMainlineSource,
      Path effectiveMainlineRepo,
      String effectiveMainlineHeadSha,
      String effectiveMainlineBranch,
      boolean effectiveMainlineShallow,
      boolean lineageConflict,
      String lineageConflictReason) {}

  record GitResult(int exitCode, String stdout, boolean truncated, boolean timedOut) {
    GitResult(int exitCode, String stdout, boolean truncated) {
      this(exitCode, stdout, truncated, false);
    }

    boolean ok() {
      return exitCode == 0 && !truncated && !timedOut;
    }
  }

  private enum VerifySourceKind {
    AUTHORITATIVE_MAINLINE,
    REGISTERED_LOCAL_REPO,
    ISOLATED_NO_REMOTE_COPY
  }

  /** 祖先关系三态：确证祖先 / 确证非祖先 / 无法判定。命令失败、超时或读不到一律 UNKNOWN，绝不当作“非祖先”。 */
  enum Ancestry {
    ANCESTOR,
    NOT_ANCESTOR,
    UNKNOWN
  }

  /** 提交对象存在性三态：确证存在 / 确证不存在 / 读不到。跨仓库确证不存在不阻断改用各自仓库内的独立证据。 */
  enum ObjectPresence {
    PRESENT,
    ABSENT,
    UNKNOWN
  }

  private record CandidateCommit(
      String sha, String shortSha, String parentSha, String committedAt, String subject) {}

  private record CandidateListResult(
      List<CandidateCommit> commits,
      boolean failed,
      boolean timedOut,
      boolean truncated,
      boolean hitLimit,
      String reason) {}

  private record ChangedFilesResult(
      boolean ok, boolean timedOut, boolean truncated, Set<String> files, String errorNote) {}

  private record CommitDiffLoadResult(
      CommitDiffInfo diff, boolean abnormalFailure, String failureNote) {}

  private record GitTextRead(
      boolean ok, boolean abnormalFailure, String text, String failureNote) {}

  private record GitBlobRead(
      boolean ok, boolean abnormalFailure, String blobId, String failureNote) {}

  private record LaterCommitsResult(
      boolean ok, boolean hitLimit, List<RelatedCommit> commits, String errorNote) {}

  private record CommitEval(
      CandidateCommit commit,
      boolean exact,
      boolean combined,
      boolean partialAmbiguous,
      boolean inconclusive,
      int matchedFiles,
      int totalFiles,
      int hunksMatched,
      int hunksTotal,
      List<String> sharedFiles,
      boolean jointReconstructionVerified,
      String diagnostic) {}

  private record ContainmentEval(
      String status,
      String statusLabel,
      boolean reverted,
      List<RelatedCommit> laterCommits,
      String detail) {}

  VerificationOutcome verify(
      String projectId,
      String runId,
      ExternalHubService.PreflightInput input,
      PreflightReport preflight,
      String gitBin,
      Path workbenchRepo,
      String workbenchBranch,
      AuthoritativeMainlineProfile authProfile,
      String checkedAt,
      Function<String, String> sanitizer) {
    Instant now = Instant.now();

    // 1) 分别探测隔离工作副本（W_REPO）与权威只读主线（A_REPO）的只读元信息
    WorkbenchProbe wbProbe = probeWorkbench(gitBin, workbenchRepo, workbenchBranch, checkedAt, sanitizer);
    AuthoritativeProbe authProbe = probeAuthoritative(gitBin, authProfile, checkedAt, now, sanitizer);

    // 2) 选择本次历史内容证据核验来源：配置了独立权威只读主线时严格以其为准（不可用时绝不静默降级误判未合入）；
    //    未配置时区分“带远端本地登记仓库”与“无远端隔离副本”，后者不伪称权威主线，也不输出确凿否定。
    Path verifyRepo;
    String verifyHead;
    String verifyBranch;
    boolean verifyShallow;
    String verifiedAgainst;
    VerifySourceKind sourceKind = null;
    boolean authUnavailable = false;
    String authFailureCode = ExternalReleaseRecordModels.REASON_OK;
    String authFailureDetail = "";

    if (authProfile != null && authProfile.configured()) {
      if (authProbe.usable()) {
        verifyRepo = authProfile.repoPath();
        verifyHead = authProbe.headSha();
        verifyBranch = authProfile.shortBranch();
        verifyShallow = authProbe.shallow();
        sourceKind = VerifySourceKind.AUTHORITATIVE_MAINLINE;
        verifiedAgainst = "authoritative_mainline:" + authProfile.displayName();
      } else {
        verifyRepo = null;
        verifyHead = "";
        verifyBranch = authProfile.shortBranch();
        verifyShallow = false;
        verifiedAgainst = "authoritative_mainline:" + authProfile.displayName();
        authUnavailable = true;
        authFailureCode = authProbe.reasonCode();
        authFailureDetail = authProbe.detail();
      }
    } else if (wbProbe.usable()) {
      verifyRepo = workbenchRepo;
      verifyHead = wbProbe.headSha();
      verifyBranch = wbProbe.branch();
      verifyShallow = wbProbe.shallow();
      if (wbProbe.hasRemote()) {
        sourceKind = VerifySourceKind.REGISTERED_LOCAL_REPO;
        verifiedAgainst = "registered_local_repo";
      } else {
        sourceKind = VerifySourceKind.ISOLATED_NO_REMOTE_COPY;
        verifiedAgainst = "isolated_no_remote_copy";
      }
    } else {
      verifyRepo = null;
      verifyHead = "";
      verifyBranch = workbenchBranch;
      verifyShallow = false;
      verifiedAgainst = "unconfigured";
      authUnavailable = true;
      authFailureCode =
          wbProbe.reasonCode().isEmpty()
              ? ExternalReleaseRecordModels.REASON_NOT_CONFIGURED
              : wbProbe.reasonCode();
      authFailureDetail = wbProbe.detail();
    }

    // 3) 反串库谱系一致性校验（权威只读主线与隔离工作副本须存在共同根提交）
    boolean lineageConflict = false;
    String lineageConflictReason = "";
    if (!authUnavailable
        && authProfile != null
        && authProfile.configured()
        && authProbe.usable()
        && wbProbe.usable()
        && !sameRealPath(authProfile.repoPath(), workbenchRepo)) {
      if (!authProbe.shallow() && !wbProbe.shallow()) {
        Set<String> authRoots = rootCommits(gitBin, authProfile.repoPath(), authProbe.headSha());
        Set<String> wbRoots = rootCommits(gitBin, workbenchRepo, wbProbe.headSha());
        if (!authRoots.isEmpty() && !wbRoots.isEmpty()) {
          Set<String> inter = new LinkedHashSet<>(authRoots);
          inter.retainAll(wbRoots);
          if (inter.isEmpty()) {
            lineageConflict = true;
            lineageConflictReason =
                "权威只读主线来源（"
                    + authProfile.displayName()
                    + " · "
                    + shortSha(authProbe.headSha())
                    + "）与当前隔离工作副本（"
                    + shortSha(wbProbe.headSha())
                    + "）不存在共同根提交，判定为来源冲突，已停止历史合入核验。";
          }
        }
      }
    }

    SourceMetadata authSourceMeta =
        lineageConflict
            ? new SourceMetadata(
                "authoritativeMainline",
                authProbe.meta().displayName(),
                authProbe.meta().sourceType(),
                "",
                authProbe.meta().branch(),
                authProbe.meta().headSha(),
                authProbe.meta().headShortSha(),
                authProbe.meta().observedAt(),
                true,
                true,
                authProbe.meta().stale(),
                "CONFLICT",
                "来源冲突",
                ExternalReleaseRecordModels.REASON_SOURCE_CONFLICT,
                lineageConflictReason)
            : authProbe.meta();

    // 4) 前置校验：工单归属 + 批准补丁完整性与解析
    String manifestNs = input.manifest() == null ? "" : input.manifest().path("namespace").asText("").trim();
    boolean nsBad = !manifestNs.isEmpty() && !"external".equalsIgnoreCase(manifestNs);
    boolean patchIntegrityOk =
        !nsBad
            && !blank(input.manifestPatchSha256())
            && input.patchText() != null
            && !blank(input.actualPatchSha256())
            && input.manifestPatchSha256().equalsIgnoreCase(input.actualPatchSha256());

    List<ParsedFilePatch> parsedPatches =
        patchIntegrityOk ? ExternalDeliveryPreflightService.parseUnifiedPatch(input.patchText()) : List.of();
    boolean allSafePaths = !parsedPatches.isEmpty() && areAllPatchPathsSafe(parsedPatches);

    if (lineageConflict) {
      HistoricalIntegrationInfo hist =
          unverifiedHistorical(
              ExternalReleaseRecordModels.REASON_SOURCE_CONFLICT,
              parsedPatches.size(),
              verifiedAgainst,
              lineageConflictReason);
      SubsequentChangeInfo sub =
          new SubsequentChangeInfo(
              ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED,
              subsequentLabel(ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED),
              List.of(),
              "来源冲突，无法核对后续演进或回退。");
      CurrentContainmentInfo cont =
          new CurrentContainmentInfo(
              ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
              containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
              lineageConflictReason,
              ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
              containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
              -1,
              "来源冲突，无法对比隔离工作副本与权威主线。");
      DeliveryEligibilityInfo delivery = computeDeliveryEligibility(preflight, hist);
      return new VerificationOutcome(
          hist, sub, cont, delivery, wbProbe.meta(), authSourceMeta, null, "", verifyBranch, false, true, lineageConflictReason);
    }

    if (authUnavailable || verifyRepo == null || blank(verifyHead) || blank(gitBin)) {
      String reason =
          blank(authFailureDetail)
              ? "未配置或无法访问权威只读主线核验来源，历史合入状态保持未核实（不误报未合入或未发布）。"
              : authFailureDetail;
      HistoricalIntegrationInfo hist =
          unverifiedHistorical(
              blank(authFailureCode) ? ExternalReleaseRecordModels.REASON_NOT_CONFIGURED : authFailureCode,
              parsedPatches.size(),
              verifiedAgainst,
              reason);
      SubsequentChangeInfo sub =
          new SubsequentChangeInfo(
              ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED,
              subsequentLabel(ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED),
              List.of(),
              "缺少可读主线历史，无法判断合入后演进或回退。");
      // 权威主线不可用时不得仅凭预检“可直接应用”断言隔离副本不包含：
      // 隔离副本可能曾合入后被回退，浅历史副本更不足以给出肯定或否定结论，须在其自身历史上独立核验；
      // 无法展开自身历史检索时（缺少有效补丁/预检结果）同样没有完整检索结论，一律按未核实映射。
      WorkbenchContainmentResult wbCont;
      if (wbProbe.usable()
          && !blank(gitBin)
          && patchIntegrityOk
          && allSafePaths
          && preflight != null) {
        String wbBaseline =
            preflight.baselineSha() == null
                ? ""
                : preflight.baselineSha().trim().toLowerCase(Locale.ROOT);
        wbCont =
            evaluateWorkbenchByOwnHistory(
                    projectId,
                    runId,
                    gitBin,
                    workbenchRepo,
                    wbProbe,
                    wbBaseline,
                    parsedPatches,
                    preflight,
                    -1,
                    "权威只读主线本次不可用，改按隔离工作副本自身历史核验：",
                    sanitizer)
                .containment();
      } else {
        wbCont = ownContentContainment(preflight, wbProbe, false, -1, "");
      }
      CurrentContainmentInfo cont =
          new CurrentContainmentInfo(
              ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
              containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
              reason,
              wbCont.status(),
              containmentLabel(wbCont.status()),
              -1,
              wbCont.detail());
      DeliveryEligibilityInfo delivery = computeDeliveryEligibility(preflight, hist);
      return new VerificationOutcome(
          hist, sub, cont, delivery, wbProbe.meta(), authSourceMeta, null, "", verifyBranch, false, false, "");
    }

    if (!patchIntegrityOk || !allSafePaths) {
      String reason =
          nsBad
              ? "工单清单命名空间非法（非 external），拒绝执行历史内容核验。"
              : (!patchIntegrityOk
                  ? "缺少通过 SHA-256 校验的最终补丁产物，无法进行内容级历史合入核验（不靠提交说明或日志猜测）。"
                  : "最终补丁未解析出合法的统一 diff 文件路径，无法执行内容级历史合入核验。");
      HistoricalIntegrationInfo hist =
          unverifiedHistorical(
              ExternalReleaseRecordModels.REASON_MISSING_OR_INVALID_PATCH,
              parsedPatches.size(),
              verifiedAgainst,
              reason);
      SubsequentChangeInfo sub =
          new SubsequentChangeInfo(
              ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED,
              subsequentLabel(ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED),
              List.of(),
              "缺少有效补丁，无法评估后续演进或回退。");
      CurrentContainmentInfo cont =
          new CurrentContainmentInfo(
              ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
              containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
              reason,
              ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
              containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
              -1,
              reason);
      DeliveryEligibilityInfo delivery = computeDeliveryEligibility(preflight, hist);
      return new VerificationOutcome(
          hist, sub, cont, delivery, wbProbe.meta(), authSourceMeta, verifyRepo, verifyHead, verifyBranch, verifyShallow, false, "");
    }

    // 5) 在主线/本地核验来源祖先链上执行四步内容级核验（L1 精确单提交 + L2 共享文件整合提交）
    String baselineSha = preflight.baselineSha() == null ? "" : preflight.baselineSha().trim().toLowerCase(Locale.ROOT);
    Ancestry baselineAnc = baselineAncestry(gitBin, verifyRepo, baselineSha, verifyHead);

    HistoricalIntegrationInfo historical =
        searchHistoricalIntegration(
            projectId,
            runId,
            gitBin,
            verifyRepo,
            verifyHead,
            verifyBranch,
            verifyShallow,
            baselineSha,
            baselineAnc,
            parsedPatches,
            sourceKind,
            verifiedAgainst,
            sourceKind == VerifySourceKind.AUTHORITATIVE_MAINLINE && authProbe.meta().stale(),
            false,
            sanitizer);

    // 6) 后续演进 / 回退判定 + 权威主线当前包含 + 隔离工作副本当前包含（独立对照）
    SubsequentChangeInfo subsequent;
    String authContStatus;
    String authContDetail;
    ContainmentEval verifiedRepoContEval = null;

    if (isHistoricalVerified(historical.status())) {
      ContainmentEval repoEval =
          evaluateSubsequentAndContainment(
              gitBin,
              verifyRepo,
              historical.commitSha(),
              historical.parentSha(),
              verifyHead,
              verifyBranch,
              sourceKind,
              parsedPatches,
              sanitizer);
      verifiedRepoContEval = repoEval;
      // 逐文件比对已确认共享文件被改写（CONTAINMENT_PARTIAL，即使未能归因到具体后续提交）同样属于“后续有改动”，
      // 不得与同时输出的 PARTIAL 结论自相矛盾地显示为“无后续改动”。
      String subStatus;
      if (repoEval.reverted()) {
        subStatus = ExternalReleaseRecordModels.SUBSEQUENT_REVERTED;
      } else if (!repoEval.laterCommits().isEmpty()
          || ExternalReleaseRecordModels.CONTAINMENT_PARTIAL.equals(repoEval.status())) {
        subStatus = ExternalReleaseRecordModels.SUBSEQUENT_MODIFIED;
      } else if (ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED.equals(repoEval.status())) {
        subStatus = ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED;
      } else {
        subStatus = ExternalReleaseRecordModels.SUBSEQUENT_UNCHANGED;
      }
      subsequent =
          new SubsequentChangeInfo(
              subStatus, subsequentLabel(subStatus), repoEval.laterCommits(), repoEval.detail());
      if (sourceKind == VerifySourceKind.AUTHORITATIVE_MAINLINE) {
        authContStatus = repoEval.status();
        authContDetail = repoEval.detail();
      } else {
        authContStatus = ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
        authContDetail =
            sourceKind == VerifySourceKind.ISOLATED_NO_REMOTE_COPY
                ? "未配置独立权威只读主线来源，无远端隔离工作副本无法代表权威主线，权威主线当前包含状态保持未核实（仅在无远端隔离副本中核实到历史合入提交 "
                    + historical.commitShortSha()
                    + "）。"
                : "未配置独立权威只读主线来源，权威主线当前包含状态保持未核实（仅在本地登记仓库中核实到历史合入提交 "
                    + historical.commitShortSha()
                    + "）。";
      }
    } else if (ExternalReleaseRecordModels.HISTORICAL_NOT_FOUND.equals(historical.status())) {
      if (sourceKind == VerifySourceKind.AUTHORITATIVE_MAINLINE) {
        subsequent =
            new SubsequentChangeInfo(
                ExternalReleaseRecordModels.SUBSEQUENT_NOT_APPLICABLE,
                subsequentLabel(ExternalReleaseRecordModels.SUBSEQUENT_NOT_APPLICABLE),
                List.of(),
                "权威主线历史中尚未检出该补丁合入记录，无后续演进。");
        authContStatus = ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED;
        authContDetail =
            "权威主线 " + verifyBranch + "（" + shortSha(verifyHead) + "）当前不包含本补丁内容。";
      } else {
        subsequent =
            new SubsequentChangeInfo(
                ExternalReleaseRecordModels.SUBSEQUENT_NOT_APPLICABLE,
                subsequentLabel(ExternalReleaseRecordModels.SUBSEQUENT_NOT_APPLICABLE),
                List.of(),
                "本地登记仓库历史中尚未检出该补丁合入记录，无后续演进（未配置独立权威只读主线）。");
        authContStatus = ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
        authContDetail =
            "未配置独立权威只读主线来源，权威主线当前包含状态保持未核实；本地登记仓库 "
                + verifyBranch
                + "（"
                + shortSha(verifyHead)
                + "）当前不包含本补丁内容。";
      }
    } else {
      subsequent =
          new SubsequentChangeInfo(
              ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED,
              subsequentLabel(ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED),
              List.of(),
              "历史合入尚未核实，无法评估合入后演进或回退。");
      authContStatus = ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
      authContDetail = historical.detail();
    }

    // 6.1) 权威主线快照过期时，只对截至观测时刻可证明的事实负责：
    //      “当前无后续改动 / 当前完整包含 / 当前不包含”超出过期快照的证明边界，必须降级为未核实；
    //      但截至观测时刻已确证的部分偏移与回退属历史事实，必须在明细中明确保留，不得随状态一并抹平。
    if (sourceKind == VerifySourceKind.AUTHORITATIVE_MAINLINE && authProbe.meta().stale()) {
      String staleNote =
          "权威只读主线快照已超过新鲜度阈值（观测时刻 "
              + safe(authProbe.meta().observedAt())
              + "），以下结论仅截至该过期观测时刻，当前状态未核实：";
      String staleSubStatus =
          ExternalReleaseRecordModels.SUBSEQUENT_UNCHANGED.equals(subsequent.status())
              ? ExternalReleaseRecordModels.SUBSEQUENT_UNVERIFIED
              : subsequent.status();
      // “已回退 / 已改写共享文件”仅是截至观测时刻的历史事实；独立短标签必须自带该限定与“当前未核实”，
      // 否则单独暴露给工作台/同源报告子字段时会越过过期快照证明边界断言当前演进结论。
      boolean asOfOnlySubsequent =
          ExternalReleaseRecordModels.SUBSEQUENT_REVERTED.equals(staleSubStatus)
              || ExternalReleaseRecordModels.SUBSEQUENT_MODIFIED.equals(staleSubStatus);
      subsequent =
          new SubsequentChangeInfo(
              staleSubStatus,
              asOfOnlySubsequent
                  ? subsequentLabel(staleSubStatus) + "（截至观测时刻 · 当前未核实）"
                  : subsequentLabel(staleSubStatus),
              subsequent.laterCommits(),
              staleNote + subsequent.detail());
      String asOfFact =
          ExternalReleaseRecordModels.SUBSEQUENT_REVERTED.equals(staleSubStatus)
              ? "截至该观测时刻已确证补丁净变更被后续提交回退（历史事实，当前是否仍然如此未核实）；"
              : (ExternalReleaseRecordModels.CONTAINMENT_PARTIAL.equals(authContStatus)
                  ? "截至该观测时刻已确证已合入内容因后续改动出现部分偏移/冲突（历史事实，当前是否仍然如此未核实）；"
                  : "");
      authContStatus = ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
      authContDetail = staleNote + asOfFact + authContDetail;
    }

    // 7) 独立评估隔离工作副本（W_HEAD）的当前包含状态（重点区分“副本停留在早于合入提交的旧版本”）
    WorkbenchContainmentResult wbCont =
        evaluateWorkbenchContainment(
            projectId,
            runId,
            gitBin,
            verifyRepo,
            verifyHead,
            sourceKind,
            verifiedRepoContEval,
            workbenchRepo,
            wbProbe,
            historical,
            baselineSha,
            parsedPatches,
            preflight,
            sanitizer);

    CurrentContainmentInfo currentContainment =
        new CurrentContainmentInfo(
            authContStatus,
            containmentLabel(authContStatus),
            authContDetail,
            wbCont.status(),
            containmentLabel(wbCont.status()),
            wbCont.commitsBehind(),
            wbCont.detail());

    // 8) 交付预检许可（严格独立于历史合入展示，绝不放宽门槛或解锁旧补丁）
    DeliveryEligibilityInfo delivery = computeDeliveryEligibility(preflight, historical);

    return new VerificationOutcome(
        historical,
        subsequent,
        currentContainment,
        delivery,
        wbProbe.meta(),
        authSourceMeta,
        verifyRepo,
        verifyHead,
        verifyBranch,
        verifyShallow,
        false,
        "");
  }

  // ---------- 核心四步历史内容核验（L1 精确单提交 + L2 多变更共享文件整合提交） ----------

  private HistoricalIntegrationInfo searchHistoricalIntegration(
      String projectId,
      String runId,
      String gitBin,
      Path repo,
      String headSha,
      String branchLabel,
      boolean shallow,
      String baselineSha,
      Ancestry baselineAncestry,
      List<ParsedFilePatch> patches,
      VerifySourceKind sourceKind,
      String verifiedAgainst,
      boolean sourceStale,
      // ownCopyScope=true：本次检索只用于判定“该仓库自身祖先链的有界完整检索是否结束且未命中”，
      // 结论仅代表该副本自身历史，绝不外推为权威主线未合入；权威主线结论仍由 ownCopyScope=false 的主路径给出。
      boolean ownCopyScope,
      Function<String, String> sanitizer) {
    String repoScope = repoScopeLabel(sourceKind);
    List<String> incompleteReasons = new ArrayList<>();

    Set<String> targetPaths = collectPatchPaths(patches);
    CandidateListResult candResult =
        listCandidateCommits(gitBin, repo, baselineAncestry == Ancestry.ANCESTOR ? baselineSha : "", headSha, targetPaths, sanitizer);
    if (candResult.failed()) {
      addIncompleteReason(incompleteReasons, candResult.reason());
    } else if (candResult.hitLimit()) {
      addIncompleteReason(incompleteReasons, candResult.reason());
    }

    List<CandidateCommit> fullCoverageCandidates = new ArrayList<>();
    for (CandidateCommit c : candResult.commits()) {
      // 必须验证真实提交处于当前核验来源祖先链
      Ancestry anc = checkAncestry(gitBin, repo, c.sha(), headSha);
      if (anc == Ancestry.UNKNOWN) {
        addIncompleteReason(
            incompleteReasons, "祖先链核验（merge-base --is-ancestor）在候选提交 " + c.shortSha() + " 处失败或超时");
        continue;
      }
      if (anc == Ancestry.NOT_ANCESTOR) continue;

      ChangedFilesResult cf = listFilesChangedInCommit(gitBin, repo, c.parentSha(), c.sha());
      if (!cf.ok()) {
        addIncompleteReason(
            incompleteReasons, "读取候选提交 " + c.shortSha() + " 变更文件列表失败（" + cf.errorNote() + "）");
        continue;
      }
      if (commitCoversAllPatchFiles(patches, cf.files())) {
        if (fullCoverageCandidates.size() >= MAX_DEEP_INSPECT_COMMITS) {
          addIncompleteReason(
              incompleteReasons,
              "满足文件覆盖条件的候选提交超过深度核验上限（"
                  + MAX_DEEP_INSPECT_COMMITS
                  + " 笔），更早候选提交未能全部核验");
          break;
        }
        fullCoverageCandidates.add(c);
      }
    }

    // 延迟加载同项目同伴补丁（仅在候选提交需要 L2 共享文件整合核验时使用，纯只读）
    List<List<ParsedFilePatch>> siblingPatchesCache = null;

    CommitEval bestExact = null;
    CommitEval bestCombined = null;
    CommitEval bestAmbiguous = null;

    Path tempDir = null;
    try {
      tempDir = Files.createTempDirectory("sayhi-hist-verify-");
      // 优先从最早引入的候选提交开始检查（candidates 为 git log 倒序，最新在前，反向遍历更贴近真实首次合入点）
      for (int i = fullCoverageCandidates.size() - 1; i >= 0; i--) {
        CandidateCommit cand = fullCoverageCandidates.get(i);
        // 快速 L1 精确核验
        CommitEval eval =
            evaluateCandidateCommit(
                gitBin,
                repo,
                tempDir,
                cand,
                baselineSha,
                baselineAncestry,
                patches,
                null,
                sanitizer);
        if (eval.exact()) {
          bestExact = eval;
          break;
        }
        if (eval.combined()) {
          if (bestCombined == null) bestCombined = eval;
          continue;
        }
        if (eval.inconclusive()) {
          addIncompleteReason(
              incompleteReasons,
              "候选提交 "
                  + cand.shortSha()
                  + " 深度内容核验受限（"
                  + (blank(eval.diagnostic()) ? "Git 读取失败、超时或输出截断" : eval.diagnostic())
                  + "）");
        }
        // 若共享文件在整合提交中导致单补丁 L2 仍未完全解释，尝试同项目同伴批准补丁组合重建
        if (eval.partialAmbiguous()) {
          if (siblingPatchesCache == null) {
            siblingPatchesCache = loadSiblingApprovedPatches(projectId, runId, targetPaths);
          }
          if (!siblingPatchesCache.isEmpty()) {
            CommitEval jointEval =
                evaluateCandidateCommit(
                    gitBin,
                    repo,
                    tempDir,
                    cand,
                    baselineSha,
                    baselineAncestry,
                    patches,
                    siblingPatchesCache,
                    sanitizer);
            if (jointEval.combined()) {
              if (bestCombined == null) bestCombined = jointEval;
              continue;
            }
            if (jointEval.inconclusive()) {
              addIncompleteReason(
                  incompleteReasons,
                  "候选提交 "
                      + cand.shortSha()
                      + " 同伴补丁组合重建受限（"
                      + (blank(jointEval.diagnostic()) ? "Git 读取失败、超时或输出截断" : jointEval.diagnostic())
                      + "）");
            }
          }
          if (bestAmbiguous == null || eval.hunksMatched() > bestAmbiguous.hunksMatched()) {
            bestAmbiguous = eval;
          }
        }
      }
    } catch (IOException e) {
      return unverifiedHistorical(
          ExternalReleaseRecordModels.REASON_INSUFFICIENT_CONTENT_EVIDENCE,
          patches.size(),
          verifiedAgainst,
          "创建只读隔离比对临时目录失败，无法完成历史内容核验。");
    } finally {
      deleteRecursively(tempDir);
    }

    if (bestExact != null) {
      CandidateCommit c = bestExact.commit();
      String staleNote = sourceStale ? "（注意：权威只读主线镜像已超过新鲜度阈值，该结论仅截至观测时刻有效）" : "";
      String detail =
          "已在"
              + repoScope
              + " "
              + branchLabel
              + " 祖先链上经内容级核验确认：提交 "
              + c.shortSha()
              + "（父提交 "
              + shortSha(c.parentSha())
              + "）精确包含本工单获批补丁全部 "
              + bestExact.matchedFiles()
              + "/"
              + bestExact.totalFiles()
              + " 个文件变更"
              + staleNote
              + "。";
      return new HistoricalIntegrationInfo(
          ExternalReleaseRecordModels.HISTORICAL_VERIFIED_EXACT,
          historicalLabel(ExternalReleaseRecordModels.HISTORICAL_VERIFIED_EXACT),
          sourceStale ? ExternalReleaseRecordModels.REASON_EVIDENCE_STALE : ExternalReleaseRecordModels.REASON_OK,
          c.sha(),
          c.shortSha(),
          c.parentSha(),
          shortSha(c.parentSha()),
          c.subject(),
          c.committedAt(),
          "EXACT",
          bestExact.matchedFiles(),
          bestExact.totalFiles(),
          bestExact.hunksMatched(),
          bestExact.hunksTotal(),
          List.of(),
          false,
          verifiedAgainst,
          detail);
    }

    if (bestCombined != null) {
      CandidateCommit c = bestCombined.commit();
      String staleNote = sourceStale ? "（注意：权威只读主线镜像已超过新鲜度阈值）" : "";
      String sharedNote =
          bestCombined.sharedFiles().isEmpty()
              ? ""
              : "，共享文件：" + String.join("、", bestCombined.sharedFiles());
      String jointNote = bestCombined.jointReconstructionVerified() ? "（已通过同项目同伴补丁组合重建佐证）" : "";
      String detail =
          "已在"
              + repoScope
              + " "
              + branchLabel
              + " 祖先链上经整合提交内容级核验确认：提交 "
              + c.shortSha()
              + "（父提交 "
              + shortSha(c.parentSha())
              + "）一次整合了多份变更，其中完整包含本工单获批补丁全部 "
              + bestCombined.matchedFiles()
              + "/"
              + bestCombined.totalFiles()
              + " 个文件及 "
              + bestCombined.hunksMatched()
              + "/"
              + bestCombined.hunksTotal()
              + " 处实质变更"
              + sharedNote
              + jointNote
              + staleNote
              + "。";
      return new HistoricalIntegrationInfo(
          ExternalReleaseRecordModels.HISTORICAL_VERIFIED_COMBINED,
          historicalLabel(ExternalReleaseRecordModels.HISTORICAL_VERIFIED_COMBINED),
          sourceStale ? ExternalReleaseRecordModels.REASON_EVIDENCE_STALE : ExternalReleaseRecordModels.REASON_OK,
          c.sha(),
          c.shortSha(),
          c.parentSha(),
          shortSha(c.parentSha()),
          c.subject(),
          c.committedAt(),
          "COMBINED",
          bestCombined.matchedFiles(),
          bestCombined.totalFiles(),
          bestCombined.hunksMatched(),
          bestCombined.hunksTotal(),
          bestCombined.sharedFiles(),
          bestCombined.jointReconstructionVerified(),
          verifiedAgainst,
          detail);
    }

    // 未命中精确或整合合入：严格区分“证据不足/检索不完整/未配置权威主线（UNVERIFIED）”与“完整主线确凿未检出（NOT_FOUND）”
    if (shallow) {
      return unverifiedHistorical(
          ExternalReleaseRecordModels.REASON_INCOMPLETE_HISTORY,
          patches.size(),
          verifiedAgainst,
          repoScope + "为浅历史（shallow clone），无法追溯完整祖先链，历史合入保持未核实（不误报未合入或未发布）。");
    }
    // 副本自身历史范围：基线“确证”不在副本祖先链（副本 HEAD 早于基线或基线对象缺失）时本次已按根到 HEAD 的全量
    // 第一父链有界检索，不能因此判为检索不完整；基线等于 HEAD 的空区间同样属于完整检索。
    // 但祖先关系“读不到”（超时/截断/异常/空值 → UNKNOWN）属三态中的未核实，副本自身范围同样不得滑向 NOT_FOUND。
    if (!blank(baselineSha)
        && baselineAncestry != Ancestry.ANCESTOR
        && (!ownCopyScope || baselineAncestry == Ancestry.UNKNOWN)) {
      boolean unreadable = baselineAncestry == Ancestry.UNKNOWN;
      return unverifiedHistorical(
          unreadable
              ? ExternalReleaseRecordModels.REASON_INCOMPLETE_HISTORY
              : ExternalReleaseRecordModels.REASON_BASELINE_NOT_IN_HISTORY,
          patches.size(),
          verifiedAgainst,
          "工单开发基线 "
              + shortSha(baselineSha)
              + (unreadable
                  ? " 与当前核验来源（" + repoScope + " " + branchLabel + " · " + shortSha(headSha) + "）的祖先关系核验失败或超时"
                  : " 不在当前核验来源（" + repoScope + " " + branchLabel + " · " + shortSha(headSha) + "）祖先链中（仓库可能滞后于基线或发生历史分叉）")
              + "，历史合入保持未核实。");
    }
    if (!incompleteReasons.isEmpty()) {
      return unverifiedHistorical(
          ExternalReleaseRecordModels.REASON_INCOMPLETE_HISTORY,
          patches.size(),
          verifiedAgainst,
          "在"
              + repoScope
              + " "
              + branchLabel
              + "（"
              + shortSha(headSha)
              + "）上执行历史合入检索未完整覆盖全部候选提交："
              + String.join("；", incompleteReasons)
              + "；历史合入保持未核实，绝不漏检误报未合入。");
    }
    if (bestAmbiguous != null) {
      return new HistoricalIntegrationInfo(
          ExternalReleaseRecordModels.HISTORICAL_UNVERIFIED,
          historicalLabel(ExternalReleaseRecordModels.HISTORICAL_UNVERIFIED),
          ExternalReleaseRecordModels.REASON_INSUFFICIENT_CONTENT_EVIDENCE,
          "",
          "",
          "",
          "",
          "",
          "",
          "NONE",
          bestAmbiguous.matchedFiles(),
          bestAmbiguous.totalFiles(),
          bestAmbiguous.hunksMatched(),
          bestAmbiguous.hunksTotal(),
          bestAmbiguous.sharedFiles(),
          false,
          verifiedAgainst,
          "在"
              + repoScope
              + "祖先链候选提交 "
              + bestAmbiguous.commit().shortSha()
              + " 上仅核实到部分内容证据（文件 "
              + bestAmbiguous.matchedFiles()
              + "/"
              + bestAmbiguous.totalFiles()
              + "，hunk "
              + bestAmbiguous.hunksMatched()
              + "/"
              + bestAmbiguous.hunksTotal()
              + "），未达到 100% 内容证明标准："
              + bestAmbiguous.diagnostic()
              + "；保持未核实，绝不靠提交说明猜测。");
    }
    if (sourceStale) {
      return unverifiedHistorical(
          ExternalReleaseRecordModels.REASON_EVIDENCE_STALE,
          patches.size(),
          verifiedAgainst,
          "截至过期观测时刻的权威主线历史中未检出本补丁，但权威主线快照已超过新鲜度阈值，最新状态保持未核实。");
    }
    if (ownCopyScope) {
      // 走到这里说明：非浅历史、候选检索未超上限、无读取异常、无半匹配歧义 —— 副本自身历史检索确已完整结束且未命中。
      return notFoundHistorical(
          patches,
          verifiedAgainst,
          "已在"
              + repoScope
              + " "
              + branchLabel
              + "（"
              + shortSha(headSha)
              + "）自身第一父祖先链上完成有界完整检索，未检出本工单获批补丁的合入提交；该结论仅代表该副本自身历史，不代表权威主线未合入。");
    }
    if (sourceKind == VerifySourceKind.ISOLATED_NO_REMOTE_COPY) {
      return unverifiedHistorical(
          ExternalReleaseRecordModels.REASON_NOT_CONFIGURED,
          patches.size(),
          verifiedAgainst,
          "当前未配置独立的权威只读主线来源；仅在无远端隔离工作副本 "
              + branchLabel
              + "（"
              + shortSha(headSha)
              + "）的祖先链中未检出匹配提交。无远端隔离副本可能滞后于真实主线，不能据此判定权威主线未合入，历史合入保持未核实。");
    }
    if (blank(baselineSha)) {
      return unverifiedHistorical(
          ExternalReleaseRecordModels.REASON_INSUFFICIENT_CONTENT_EVIDENCE,
          patches.size(),
          verifiedAgainst,
          "在" + repoScope + "近期祖先链中未检出匹配的内容证据，且工单缺少开发基线记录，保守标记为未核实。");
    }

    String notFoundDetail =
        sourceKind == VerifySourceKind.AUTHORITATIVE_MAINLINE
            ? "已在完整权威主线 "
                + branchLabel
                + "（基线 "
                + shortSha(baselineSha)
                + " 至 HEAD "
                + shortSha(headSha)
                + "）的祖先链上完成内容级检索，未发现包含本工单获批补丁的合入提交。"
            : "已在本地登记仓库 "
                + branchLabel
                + "（基线 "
                + shortSha(baselineSha)
                + " 至 HEAD "
                + shortSha(headSha)
                + "，未配置独立权威只读主线）的祖先链上完成内容级检索，未发现包含本工单获批补丁的合入提交。";
    return notFoundHistorical(patches, verifiedAgainst, notFoundDetail);
  }

  private CommitEval evaluateCandidateCommit(
      String gitBin,
      Path repo,
      Path tempDir,
      CandidateCommit cand,
      String baselineSha,
      Ancestry baselineAncestry,
      List<ParsedFilePatch> patches,
      List<List<ParsedFilePatch>> siblingPatches,
      Function<String, String> sanitizer)
      throws IOException {
    String parentSha = cand.parentSha();
    boolean baselineBeforeParent = false;
    boolean baselineCheckError = false;
    if (baselineAncestry == Ancestry.ANCESTOR && !blank(parentSha) && !EMPTY_TREE_SHA.equals(parentSha)) {
      if (baselineSha.equals(parentSha)) {
        baselineBeforeParent = true;
      } else {
        Ancestry anc = checkAncestry(gitBin, repo, baselineSha, parentSha);
        baselineBeforeParent = anc == Ancestry.ANCESTOR;
        baselineCheckError = anc == Ancestry.UNKNOWN;
      }
    }

    int exactFiles = 0;
    int combinedFiles = 0;
    int hunksMatchedTotal = 0;
    int hunksTotalAll = 0;
    List<String> sharedFiles = new ArrayList<>();
    boolean jointUsed = false;
    boolean anyInconclusive = baselineCheckError;
    List<String> unmatchedNotes = new ArrayList<>();
    if (baselineCheckError) {
      unmatchedNotes.add("基线与父提交祖先关系核验失败或超时");
    }

    int idx = 0;
    for (ParsedFilePatch fp : patches) {
      idx += 1;
      int fhTotal = Math.max(1, fp.hunks().size());
      hunksTotalAll += fhTotal;
      FileCommitCheck fc =
          checkFileInCommit(
              gitBin,
              repo,
              tempDir,
              idx,
              cand,
              parentSha,
              baselineSha,
              baselineBeforeParent,
              fp,
              siblingPatches,
              sanitizer);
      if (fc.exact()) {
        exactFiles += 1;
        hunksMatchedTotal += fhTotal;
      } else if (fc.combined()) {
        combinedFiles += 1;
        hunksMatchedTotal += fhTotal;
        sharedFiles.add(fp.displayPath());
        if (fc.jointReconstructed()) jointUsed = true;
      } else {
        hunksMatchedTotal += Math.min(fhTotal, fc.partialHunksMatched());
        if (fc.inconclusive()) anyInconclusive = true;
        if (!blank(fc.note())) unmatchedNotes.add(fp.displayPath() + "：" + fc.note());
      }
    }

    int totalFiles = patches.size();
    int totalMatched = exactFiles + combinedFiles;
    boolean isExact = totalFiles > 0 && exactFiles == totalFiles;
    boolean isCombined = !isExact && totalFiles > 0 && totalMatched == totalFiles;
    boolean partialAmbiguous =
        !isExact && !isCombined && (totalMatched > 0 || hunksMatchedTotal > 0);
    boolean inconclusive = !isExact && !isCombined && anyInconclusive;
    String diag = unmatchedNotes.isEmpty() ? "" : String.join("；", unmatchedNotes);

    return new CommitEval(
        cand,
        isExact,
        isCombined,
        partialAmbiguous,
        inconclusive,
        totalMatched,
        totalFiles,
        hunksMatchedTotal,
        hunksTotalAll,
        List.copyOf(sharedFiles),
        jointUsed,
        diag);
  }

  private record FileCommitCheck(
      boolean exact,
      boolean combined,
      boolean jointReconstructed,
      boolean inconclusive,
      int partialHunksMatched,
      String note) {}

  private FileCommitCheck checkFileInCommit(
      String gitBin,
      Path repo,
      Path tempDir,
      int idx,
      CandidateCommit cand,
      String parentSha,
      String baselineSha,
      boolean baselineBeforeParent,
      ParsedFilePatch fp,
      List<List<ParsedFilePatch>> siblingPatches,
      Function<String, String> sanitizer)
      throws IOException {
    String changeType = fp.changeType();
    String oldPath = fp.oldPath();
    String newPath = fp.newPath();

    if ("BINARY".equals(changeType)) {
      GitBlobRead pBlobRead =
          (blank(oldPath) || EMPTY_TREE_SHA.equals(parentSha))
              ? new GitBlobRead(false, false, "", "")
              : gitBlobIdChecked(gitBin, repo, parentSha, oldPath);
      GitBlobRead cBlobRead =
          blank(newPath)
              ? new GitBlobRead(false, false, "", "")
              : gitBlobIdChecked(gitBin, repo, cand.sha(), newPath);
      if (pBlobRead.abnormalFailure() || cBlobRead.abnormalFailure()) {
        String note =
            pBlobRead.abnormalFailure() ? pBlobRead.failureNote() : cBlobRead.failureNote();
        return new FileCommitCheck(false, false, false, true, 0, "读取二进制对象摘要受限（" + note + "）");
      }
      String pBlob = pBlobRead.blobId();
      String cBlob = cBlobRead.blobId();
      if (!blank(fp.newIndexBlob()) && !blank(cBlob) && cBlob.startsWith(fp.newIndexBlob()) && !cBlob.equals(pBlob)) {
        return new FileCommitCheck(true, false, false, false, 1, "");
      }
      return new FileCommitCheck(false, false, false, false, 0, "二进制对象摘要未匹配");
    }

    if ("DELETE".equals(changeType)) {
      GitTextRead pRead =
          EMPTY_TREE_SHA.equals(parentSha)
              ? new GitTextRead(false, false, null, "")
              : gitShowTextChecked(gitBin, repo, parentSha, oldPath);
      GitTextRead cRead = gitShowTextChecked(gitBin, repo, cand.sha(), oldPath);
      if (pRead.abnormalFailure() || cRead.abnormalFailure()) {
        String note = pRead.abnormalFailure() ? pRead.failureNote() : cRead.failureNote();
        return new FileCommitCheck(false, false, false, true, 0, "读取删除前后文件内容受限（" + note + "）");
      }
      String pText = pRead.text();
      String cText = cRead.text();
      if (pText == null || cText != null) {
        return new FileCommitCheck(false, false, false, false, 0, "删除前后文件存在状态与补丁不符");
      }
      if (!fp.hunks().isEmpty()) {
        ApplyResult preCheck = ExternalDeliveryPreflightService.applyHunksToText(pText, fp.hunks(), false);
        if (!preCheck.ok()) {
          if (!baselineBeforeParent) {
            return new FileCommitCheck(false, false, false, false, 0, "待删文件内容与父提交 pre-image 不符");
          }
          GitTextRead bRead = gitShowTextChecked(gitBin, repo, baselineSha, oldPath);
          if (bRead.abnormalFailure()) {
            return new FileCommitCheck(false, false, false, true, 0, "读取基线文件内容受限（" + bRead.failureNote() + "）");
          }
          String bText = bRead.text();
          if (bText == null || !ExternalDeliveryPreflightService.applyHunksToText(bText, fp.hunks(), false).ok()) {
            return new FileCommitCheck(false, false, false, false, 0, "待删文件内容与补丁 pre-image 不符");
          }
        }
      }
      return new FileCommitCheck(true, false, false, false, Math.max(1, fp.hunks().size()), "");
    }

    if ("ADD".equals(changeType)) {
      ApplyResult built = ExternalDeliveryPreflightService.applyHunksToText("", fp.hunks(), true);
      if (!built.ok()) {
        return new FileCommitCheck(false, false, false, false, 0, "新增文件补丁无法还原");
      }
      String patchedText = built.content();
      GitTextRead pRead =
          EMPTY_TREE_SHA.equals(parentSha)
              ? new GitTextRead(false, false, null, "")
              : gitShowTextChecked(gitBin, repo, parentSha, newPath);
      GitTextRead cRead = gitShowTextChecked(gitBin, repo, cand.sha(), newPath);
      if (pRead.abnormalFailure() || cRead.abnormalFailure()) {
        String note = pRead.abnormalFailure() ? pRead.failureNote() : cRead.failureNote();
        return new FileCommitCheck(false, false, false, true, 0, "读取新增文件内容受限（" + note + "）");
      }
      String pText = pRead.text();
      String cText = cRead.text();
      if (cText == null) {
        return new FileCommitCheck(false, false, false, false, 0, "提交中不存在新增文件");
      }
      if (pText == null && ExternalDeliveryPreflightService.normEol(cText).equals(ExternalDeliveryPreflightService.normEol(patchedText))) {
        return new FileCommitCheck(true, false, false, false, Math.max(1, fp.hunks().size()), "");
      }
      // L2：单提交整合多份变更到同一新增文件
      CommitDiffLoadResult diffLoad = loadSingleCommitFileDiff(gitBin, repo, cand, fp, sanitizer);
      if (diffLoad.abnormalFailure()) {
        return new FileCommitCheck(false, false, false, true, 0, "读取提交文件差异受限（" + diffLoad.failureNote() + "）");
      }
      CommitDiffInfo commitDiff = diffLoad.diff();
      HunkMatchSummary hm =
          ExternalDeliveryPreflightService.evaluateHunksContained(
              cText, pText == null ? "" : pText, fp.hunks(), commitDiff == null ? List.of() : List.of(commitDiff), false);
      if (hm.hunksTotal() > 0 && hm.hunksMatched() == hm.hunksTotal()) {
        return new FileCommitCheck(false, true, false, false, hm.hunksMatched(), "");
      }
      return new FileCommitCheck(false, false, false, false, hm.hunksMatched(), "新增文件内容仅匹配 " + hm.hunksMatched() + "/" + hm.hunksTotal() + " 处");
    }

    // MODIFY / RENAME
    GitTextRead pRead =
        EMPTY_TREE_SHA.equals(parentSha)
            ? new GitTextRead(false, false, null, "")
            : gitShowTextChecked(gitBin, repo, parentSha, oldPath);
    GitTextRead cRead = gitShowTextChecked(gitBin, repo, cand.sha(), newPath);
    if (pRead.abnormalFailure() || cRead.abnormalFailure()) {
      String note = pRead.abnormalFailure() ? pRead.failureNote() : cRead.failureNote();
      return new FileCommitCheck(false, false, false, true, 0, "读取父提交或目标提交文件受限（" + note + "）");
    }
    String pText = pRead.text();
    String cText = cRead.text();
    if (pText == null || cText == null) {
      return new FileCommitCheck(false, false, false, false, 0, "父提交或目标提交缺少对应文件");
    }
    if ("RENAME".equals(changeType)) {
      GitTextRead oldInC = gitShowTextChecked(gitBin, repo, cand.sha(), oldPath);
      if (oldInC.abnormalFailure()) {
        return new FileCommitCheck(false, false, false, true, 0, "检查重命名原路径受限（" + oldInC.failureNote() + "）");
      }
      if (oldInC.text() != null) {
        return new FileCommitCheck(false, false, false, false, 0, "重命名原路径在提交中仍存在");
      }
    }

    // L1a：直接将获批补丁正向应用到父提交 P，精确比对结果与 C 一致
    ApplyResult appliedOnParent = ExternalDeliveryPreflightService.applyHunksToText(pText, fp.hunks(), false);
    if (appliedOnParent.ok()
        && ExternalDeliveryPreflightService.normEol(appliedOnParent.content())
            .equals(ExternalDeliveryPreflightService.normEol(cText))) {
      return new FileCommitCheck(true, false, false, false, Math.max(1, fp.hunks().size()), "");
    }

    // L1b：若开发基线 B 早于父提交 P（中间有其他提交改动了该文件的不同区域），在隔离临时目录做三方合并 (P, B, apply(B, patch))
    String patchedOnBase = null;
    boolean mergeAbnormal = false;
    String mergeAbnormalNote = "";
    if (baselineBeforeParent) {
      GitTextRead bRead = gitShowTextChecked(gitBin, repo, baselineSha, oldPath);
      if (bRead.abnormalFailure()) {
        mergeAbnormal = true;
        mergeAbnormalNote = "读取基线文件受限（" + bRead.failureNote() + "）";
      } else if (bRead.text() != null) {
        String bText = bRead.text();
        ApplyResult appliedOnBase = ExternalDeliveryPreflightService.applyHunksToText(bText, fp.hunks(), false);
        if (appliedOnBase.ok()) {
          patchedOnBase = appliedOnBase.content();
          if (ExternalDeliveryPreflightService.normEol(pText).equals(ExternalDeliveryPreflightService.normEol(bText))
              && ExternalDeliveryPreflightService.normEol(patchedOnBase)
                  .equals(ExternalDeliveryPreflightService.normEol(cText))) {
            return new FileCommitCheck(true, false, false, false, Math.max(1, fp.hunks().size()), "");
          }
          GitResult threeWay = mergeTextsInTemp(gitBin, tempDir, "l1-" + idx, pText, bText, patchedOnBase);
          if (isAbnormalMergeFailure(threeWay)) {
            mergeAbnormal = true;
            mergeAbnormalNote = "三方合并（L1）执行超时、截断或异常";
          } else if (threeWay.ok()
              && ExternalDeliveryPreflightService.normEol(threeWay.stdout())
                  .equals(ExternalDeliveryPreflightService.normEol(cText))) {
            return new FileCommitCheck(true, false, false, false, Math.max(1, fp.hunks().size()), "");
          }
        }
      }
    }

    // 到此 L1 精确单提交未完全相等 → 进入 L2 共享文件整合提交核验（须同时验证 P->C 实际差异）
    CommitDiffLoadResult diffLoad = loadSingleCommitFileDiff(gitBin, repo, cand, fp, sanitizer);
    if (diffLoad.abnormalFailure() || diffLoad.diff() == null) {
      return new FileCommitCheck(
          false,
          false,
          false,
          true,
          0,
          "无法读取该提交对该文件的实际 diff（" + (blank(diffLoad.failureNote()) ? "执行异常" : diffLoad.failureNote()) + "）");
    }
    CommitDiffInfo commitDiff = diffLoad.diff();

    // L2a：若单补丁与同伴变更位于共享文件的不同区域，三方合并 (ours=C, base=P, theirs=appliedOnParent) 应零净增量且有实际差异佐证
    if (appliedOnParent.ok()) {
      GitResult containmentMerge =
          mergeTextsInTemp(gitBin, tempDir, "l2c-" + idx, cText, pText, appliedOnParent.content());
      if (isAbnormalMergeFailure(containmentMerge)) {
        mergeAbnormal = true;
        mergeAbnormalNote = "三方合并（L2）执行超时、截断或异常";
      } else if (containmentMerge.ok()
          && ExternalDeliveryPreflightService.normEol(containmentMerge.stdout())
              .equals(ExternalDeliveryPreflightService.normEol(cText))) {
        HunkMatchSummary verifyDiff =
            ExternalDeliveryPreflightService.evaluateHunksContained(
                cText, pText, fp.hunks(), List.of(commitDiff), false);
        if (verifyDiff.hunksTotal() > 0 && verifyDiff.hunksMatched() == verifyDiff.hunksTotal()) {
          return new FileCommitCheck(false, true, false, false, verifyDiff.hunksMatched(), "");
        }
      }
    }

    // L2b：若提供了同项目同伴批准补丁，尝试在只读临时目录中将本补丁与同伴补丁叠加到 P，核验是否精确重建 C
    if (siblingPatches != null && !siblingPatches.isEmpty() && appliedOnParent.ok()) {
      String targetPath = fp.displayPath();
      for (List<ParsedFilePatch> sibList : siblingPatches) {
        for (ParsedFilePatch sibFp : sibList) {
          if (!targetPath.equals(sibFp.displayPath()) || !"MODIFY".equals(sibFp.changeType())) continue;
          ApplyResult sibOnP = ExternalDeliveryPreflightService.applyHunksToText(pText, sibFp.hunks(), false);
          if (!sibOnP.ok()) continue;
          GitResult combined =
              mergeTextsInTemp(gitBin, tempDir, "l2j-" + idx, appliedOnParent.content(), pText, sibOnP.content());
          if (isAbnormalMergeFailure(combined)) {
            mergeAbnormal = true;
            mergeAbnormalNote = "同伴补丁组合三方合并执行超时、截断或异常";
            continue;
          }
          if (combined.ok()
              && ExternalDeliveryPreflightService.normEol(combined.stdout())
                  .equals(ExternalDeliveryPreflightService.normEol(cText))) {
            return new FileCommitCheck(false, true, true, false, Math.max(1, fp.hunks().size()), "");
          }
        }
      }
    }

    // L2c：结构化逐 hunk 内容证据核验（要求 100% 实质变更覆盖 + 有效 pre-image 校验 + P->C 真实 diff 佐证）
    boolean preImageValid = appliedOnParent.ok() || patchedOnBase != null || preImageLinesPresentInParent(pText, fp.hunks());
    if (!preImageValid) {
      return new FileCommitCheck(
          false,
          false,
          false,
          mergeAbnormal,
          0,
          mergeAbnormal ? mergeAbnormalNote : "补丁 pre-image（删除行/基线）与该提交父基线不符");
    }
    HunkMatchSummary hm =
        ExternalDeliveryPreflightService.evaluateHunksContained(
            cText, pText, fp.hunks(), List.of(commitDiff), false);
    if (hm.hunksTotal() > 0 && hm.hunksMatched() == hm.hunksTotal()) {
      return new FileCommitCheck(false, true, false, false, hm.hunksMatched(), "");
    }
    String missNote = "共享文件仅匹配 " + hm.hunksMatched() + "/" + hm.hunksTotal() + " 处实质 hunk";
    return new FileCommitCheck(
        false,
        false,
        false,
        mergeAbnormal,
        hm.hunksMatched(),
        mergeAbnormal ? (missNote + "（" + mergeAbnormalNote + "）") : missNote);
  }

  private static boolean preImageLinesPresentInParent(String pText, List<ParsedHunk> hunks) {
    Set<String> parentTrimmed = new LinkedHashSet<>();
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(pText))) {
      String t = line.trim();
      if (!t.isEmpty()) parentTrimmed.add(t);
    }
    int checked = 0;
    for (ParsedHunk h : hunks) {
      for (String d : h.delLines()) {
        String t = d.trim();
        if (t.isEmpty()) continue;
        checked += 1;
        if (!parentTrimmed.contains(t)) return false;
      }
    }
    if (checked > 0) return true;
    for (ParsedHunk h : hunks) {
      for (String c : h.ctxLines()) {
        String t = c.trim();
        if (t.length() >= 4 && parentTrimmed.contains(t)) return true;
      }
    }
    return false;
  }

  // ---------- 第四步：后续演进 / 回退（C -> A_HEAD）与权威主线当前包含 ----------

  private ContainmentEval evaluateSubsequentAndContainment(
      String gitBin,
      Path repo,
      String mergedCommitSha,
      String parentSha,
      String headSha,
      String branchLabel,
      VerifySourceKind sourceKind,
      List<ParsedFilePatch> patches,
      Function<String, String> sanitizer) {
    String scope = repoScopeLabel(sourceKind);
    if (mergedCommitSha.equals(headSha)) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_FULL,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_FULL),
          false,
          List.of(),
          "历史合入提交 " + shortSha(mergedCommitSha) + " 即为" + scope + " " + branchLabel + " 当前 HEAD，无后续改动且完整包含。");
    }

    Set<String> patchPaths = collectPatchPaths(patches);
    LaterCommitsResult laterRes =
        listLaterTouchingCommits(gitBin, repo, mergedCommitSha, headSha, patchPaths, sanitizer);
    if (!laterRes.ok()) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
          false,
          List.of(),
          "检索合入提交 "
              + shortSha(mergedCommitSha)
              + " 之后的后续提交失败（"
              + laterRes.errorNote()
              + "），后续演进与当前包含保持未核实。");
    }
    List<RelatedCommit> laterCommits = laterRes.commits();
    if (laterRes.hitLimit()) {
      // 检索被上限截断意味着可能漏掉更早的后续提交（含合并回退），不得据此断言“无后续改动/完整包含”。
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
          false,
          laterCommits,
          "合入提交 "
              + shortSha(mergedCommitSha)
              + " 之后触及本补丁文件的提交超过单次检索上限（"
              + MAX_LATER_COMMITS
              + " 笔），无法完整核实后续演进与当前包含，保持未核实。");
    }

    // 返回“无后续改动 / 完整包含”之前，必须核实 headSha 与合入提交在目标路径上的对象/内容确实一致：
    // 路径过滤的历史简化可能漏掉合并提交（合并回退），不能仅凭“未检出后续提交”断言。
    PathsIdenticalCheck identical = verifyPathsIdenticalBetween(gitBin, repo, mergedCommitSha, headSha, patchPaths);
    if (!identical.known()) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
          false,
          laterCommits,
          "无法核实"
              + scope
              + "当前 HEAD（"
              + shortSha(headSha)
              + "）与合入提交 "
              + shortSha(mergedCommitSha)
              + " 在本补丁目标路径上的内容是否一致（"
              + identical.note()
              + "），后续演进与当前包含保持未核实。");
    }
    if (laterCommits.isEmpty() && identical.identical()) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_FULL,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_FULL),
          false,
          List.of(),
          "合入提交 "
              + shortSha(mergedCommitSha)
              + " 之后至"
              + scope
              + "当前 HEAD（"
              + shortSha(headSha)
              + "）未再触及本补丁文件，且目标路径内容与合入提交一致，当前仍完整包含全部变更。");
    }

    // 检查当前 HEAD 是否仍完整包含本补丁净变更，或已被后续提交改写 / 回退
    int fullFiles = 0;
    int revertedFiles = 0;
    int netChangedFiles = 0;
    List<String> divergedFiles = new ArrayList<>();

    Path tempDir = null;
    try {
      tempDir = Files.createTempDirectory("sayhi-hist-head-");
      int idx = 0;
      for (ParsedFilePatch fp : patches) {
        idx += 1;
        HeadFileState st =
            inspectFileAtHead(gitBin, repo, tempDir, idx, parentSha, mergedCommitSha, headSha, fp, sanitizer);
        if (st.unreadable()) {
          return new ContainmentEval(
              ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
              containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
              false,
              laterCommits,
              "读取"
                  + scope
                  + "当前 HEAD（"
                  + shortSha(headSha)
                  + "）上 "
                  + fp.displayPath()
                  + " 的内容失败（"
                  + st.note()
                  + "），后续演进与当前包含保持未核实。");
        }
        if (st.hasNetChange()) netChangedFiles += 1;
        if (st.fullyContained()) {
          fullFiles += 1;
        } else {
          divergedFiles.add(fp.displayPath());
          if (st.reverted()) revertedFiles += 1;
        }
      }
    } catch (IOException ignored) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED),
          false,
          laterCommits,
          "合入后检测到后续提交改动共享文件，但当前 HEAD 隔离复核失败。");
    } finally {
      deleteRecursively(tempDir);
    }

    if (fullFiles == patches.size()) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_FULL,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_FULL),
          false,
          laterCommits,
          laterCommits.isEmpty()
              ? "合入提交 "
                  + shortSha(mergedCommitSha)
                  + " 之后未检出可归因的后续提交，目标路径内容经逐文件比对未覆写本补丁净变更，"
                  + scope
                  + "当前仍完整包含。"
              : "合入提交 "
                  + shortSha(mergedCommitSha)
                  + " 之后有 "
                  + laterCommits.size()
                  + " 笔后续提交触及共享文件（"
                  + formatShortRelated(laterCommits)
                  + "），但未覆写本补丁净变更，"
                  + scope
                  + "当前仍完整包含。");
    }

    String laterRef =
        laterCommits.isEmpty()
            ? "未检出可归因的后续提交（按目标路径内容比对判定）"
            : "后续提交（" + formatShortRelated(laterCommits) + "）";

    if (netChangedFiles > 0 && revertedFiles >= netChangedFiles) {
      return new ContainmentEval(
          ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED,
          containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED),
          true,
          laterCommits,
          "本工单曾于 "
              + shortSha(mergedCommitSha)
              + " 合入"
              + scope
              + "，但"
              + laterRef
              + "已将补丁净变更整体回退恢复至合入前形态，当前不再包含。");
    }

    return new ContainmentEval(
        ExternalReleaseRecordModels.CONTAINMENT_PARTIAL,
        containmentLabel(ExternalReleaseRecordModels.CONTAINMENT_PARTIAL),
        false,
        laterCommits,
        "本工单已于 "
            + shortSha(mergedCommitSha)
            + " 历史合入"
            + scope
            + "；因"
            + laterRef
            + "改写了共享文件（"
            + String.join("、", divergedFiles)
            + "），原补丁在当前 HEAD 上呈现部分偏移/冲突，该冲突属于合入后正常演进，并非未合入。");
  }

  private record HeadFileState(
      boolean hasNetChange, boolean fullyContained, boolean reverted, boolean unreadable, String note) {
    HeadFileState(boolean hasNetChange, boolean fullyContained, boolean reverted) {
      this(hasNetChange, fullyContained, reverted, false, "");
    }

    /** 读取失败（超时/截断/执行异常）：属于“读不到”，必须降级未核实，不得当作“已回退”或“完整包含”。 */
    static HeadFileState unreadable(String note) {
      return new HeadFileState(false, false, false, true, note);
    }
  }

  private HeadFileState inspectFileAtHead(
      String gitBin,
      Path repo,
      Path tempDir,
      int idx,
      String parentSha,
      String mergedCommitSha,
      String headSha,
      ParsedFilePatch fp,
      Function<String, String> sanitizer)
      throws IOException {
    String ct = fp.changeType();
    String oldPath = fp.oldPath();
    String newPath = fp.newPath();

    if ("BINARY".equals(ct)) {
      GitBlobRead pRead =
          EMPTY_TREE_SHA.equals(parentSha)
              ? new GitBlobRead(false, false, "", "")
              : gitBlobIdChecked(gitBin, repo, parentSha, oldPath);
      GitBlobRead cRead = gitBlobIdChecked(gitBin, repo, mergedCommitSha, newPath);
      GitBlobRead hRead = gitBlobIdChecked(gitBin, repo, headSha, newPath);
      if (pRead.abnormalFailure() || cRead.abnormalFailure() || hRead.abnormalFailure()) {
        return HeadFileState.unreadable(
            "读取二进制对象失败（" + readFailureNote(pRead.failureNote(), cRead.failureNote(), hRead.failureNote()) + "）");
      }
      if (!hRead.ok()) {
        // 当前 HEAD 无该路径：仅当合入提交确有该对象、而合入前不存在时，才可判定为已回退。
        return new HeadFileState(true, false, cRead.ok() && !pRead.ok());
      }
      if (cRead.ok() && cRead.blobId().equals(hRead.blobId())) return new HeadFileState(true, true, false);
      if (pRead.ok() && pRead.blobId().equals(hRead.blobId())) return new HeadFileState(true, false, true);
      return new HeadFileState(true, false, false);
    }

    if ("DELETE".equals(ct)) {
      GitTextRead pRead =
          EMPTY_TREE_SHA.equals(parentSha)
              ? new GitTextRead(false, false, null, "")
              : gitShowTextChecked(gitBin, repo, parentSha, oldPath);
      GitTextRead hRead = gitShowTextChecked(gitBin, repo, headSha, oldPath);
      if (pRead.abnormalFailure() || hRead.abnormalFailure()) {
        return HeadFileState.unreadable(
            "读取文件内容失败（" + readFailureNote(pRead.failureNote(), hRead.failureNote()) + "）");
      }
      String pText = pRead.ok() ? pRead.text() : null;
      String hText = hRead.ok() ? hRead.text() : null;
      if (hText == null) return new HeadFileState(true, true, false);
      boolean rev = pText != null && ExternalDeliveryPreflightService.normEol(pText).equals(ExternalDeliveryPreflightService.normEol(hText));
      return new HeadFileState(true, false, rev);
    }

    if ("ADD".equals(ct)) {
      GitTextRead cRead = gitShowTextChecked(gitBin, repo, mergedCommitSha, newPath);
      GitTextRead hRead = gitShowTextChecked(gitBin, repo, headSha, newPath);
      if (cRead.abnormalFailure() || hRead.abnormalFailure()) {
        return HeadFileState.unreadable(
            "读取文件内容失败（" + readFailureNote(cRead.failureNote(), hRead.failureNote()) + "）");
      }
      String cText = cRead.ok() ? cRead.text() : null;
      String hText = hRead.ok() ? hRead.text() : null;
      if (hText == null) return new HeadFileState(true, false, true);
      if (cText != null && ExternalDeliveryPreflightService.normEol(cText).equals(ExternalDeliveryPreflightService.normEol(hText))) {
        return new HeadFileState(true, true, false);
      }
      RangeDiffLoadResult range =
          loadHeadRangeDiffs(gitBin, repo, parentSha, mergedCommitSha, headSha, fp, sanitizer);
      if (range.abnormalFailure()) return HeadFileState.unreadable(range.failureNote());
      HunkMatchSummary hm =
          ExternalDeliveryPreflightService.evaluateHunksContained(hText, "", fp.hunks(), range.diffs(), false);
      if (hm.hunksTotal() > 0 && hm.hunksMatched() == hm.hunksTotal()) {
        return new HeadFileState(true, true, false);
      }
      // 差异列表被上限截断时不得断言“不包含”：合入提交自身的新增行可能落在未取到的更早区间。
      if (range.hitLimit()) return HeadFileState.unreadable(rangeLimitNote());
      return new HeadFileState(true, false, false);
    }

    // MODIFY / RENAME
    GitTextRead pRead =
        EMPTY_TREE_SHA.equals(parentSha)
            ? new GitTextRead(false, false, null, "")
            : gitShowTextChecked(gitBin, repo, parentSha, oldPath);
    GitTextRead cRead = gitShowTextChecked(gitBin, repo, mergedCommitSha, newPath);
    GitTextRead hRead = gitShowTextChecked(gitBin, repo, headSha, newPath);
    if (pRead.abnormalFailure() || cRead.abnormalFailure() || hRead.abnormalFailure()) {
      return HeadFileState.unreadable(
          "读取文件内容失败（" + readFailureNote(pRead.failureNote(), cRead.failureNote(), hRead.failureNote()) + "）");
    }
    String pText = pRead.ok() ? pRead.text() : null;
    String cText = cRead.ok() ? cRead.text() : null;
    String hText = hRead.ok() ? hRead.text() : null;
    if ("RENAME".equals(ct) && hText == null) {
      GitTextRead hOldRead = gitShowTextChecked(gitBin, repo, headSha, oldPath);
      if (hOldRead.abnormalFailure()) return HeadFileState.unreadable(hOldRead.failureNote());
      String hOld = hOldRead.ok() ? hOldRead.text() : null;
      boolean rev = hOld != null && pText != null && ExternalDeliveryPreflightService.normEol(hOld).equals(ExternalDeliveryPreflightService.normEol(pText));
      return new HeadFileState(true, false, rev);
    }
    if (hText == null) {
      return new HeadFileState(true, false, false);
    }
    if (cText != null && ExternalDeliveryPreflightService.normEol(cText).equals(ExternalDeliveryPreflightService.normEol(hText))) {
      return new HeadFileState(true, true, false);
    }

    // 三方合并检查 P->C 补丁净变更是否仍完整留在 HEAD 中
    if (pText != null) {
      ApplyResult applied = ExternalDeliveryPreflightService.applyHunksToText(pText, fp.hunks(), false);
      if (applied.ok()) {
        GitResult m = mergeTextsInTemp(gitBin, tempDir, "hd-" + idx, hText, pText, applied.content());
        if (isAbnormalMergeFailure(m)) {
          return HeadFileState.unreadable(
              "三方合并复核异常（exit=" + (m == null ? "未知" : m.exitCode()) + "）");
        }
        if (m.ok() && ExternalDeliveryPreflightService.normEol(m.stdout()).equals(ExternalDeliveryPreflightService.normEol(hText))) {
          return new HeadFileState(true, true, false);
        }
      }
    }

    // 逐 hunk 检查是否仍 100% 保留
    RangeDiffLoadResult range =
        loadHeadRangeDiffs(gitBin, repo, parentSha, mergedCommitSha, headSha, fp, sanitizer);
    if (range.abnormalFailure()) return HeadFileState.unreadable(range.failureNote());
    HunkMatchSummary hm =
        ExternalDeliveryPreflightService.evaluateHunksContained(
            hText, pText == null ? "" : pText, fp.hunks(), range.diffs(), false);
    if (hm.hunksTotal() > 0 && hm.hunksMatched() == hm.hunksTotal()) {
      return new HeadFileState(true, true, false);
    }
    // 差异列表被上限截断时，后续回退启发式缺少完整证据，禁止据此判定部分偏移或已回退。
    if (range.hitLimit()) return HeadFileState.unreadable(rangeLimitNote());

    // 回退检测：对比 A_HEAD 与合入前基线 P
    if (pText != null && ExternalDeliveryPreflightService.normEol(hText).equals(ExternalDeliveryPreflightService.normEol(pText))) {
      return new HeadFileState(true, false, true);
    }
    boolean hunkReverted = isPatchRevertedInHead(hText, fp.hunks());
    return new HeadFileState(true, false, hunkReverted);
  }

  private static String readFailureNote(String... notes) {
    List<String> parts = new ArrayList<>();
    for (String n : notes) {
      if (n != null && !n.isBlank() && !parts.contains(n)) parts.add(n);
    }
    return parts.isEmpty() ? "读取异常" : String.join("；", parts);
  }

  private static boolean isPatchRevertedInHead(String headText, List<ParsedHunk> hunks) {
    Set<String> headLines = new LinkedHashSet<>();
    for (String l : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(headText))) {
      String t = l.trim();
      if (!t.isEmpty()) headLines.add(t);
    }
    int totalAdded = 0;
    int remainingAdded = 0;
    int totalDeleted = 0;
    int restoredDeleted = 0;

    for (ParsedHunk h : hunks) {
      Set<String> delOrCtx = new LinkedHashSet<>();
      for (String c : h.ctxLines()) {
        String t = c.trim();
        if (!t.isEmpty()) delOrCtx.add(t);
      }
      for (String d : h.delLines()) {
        String t = d.trim();
        if (!t.isEmpty()) delOrCtx.add(t);
      }
      Set<String> addSet = new LinkedHashSet<>();
      for (String a : h.addLines()) {
        String t = a.trim();
        if (!t.isEmpty()) addSet.add(t);
      }
      for (String a : addSet) {
        if (!delOrCtx.contains(a)) {
          totalAdded += 1;
          if (headLines.contains(a)) remainingAdded += 1;
        }
      }
      for (String d : h.delLines()) {
        String t = d.trim();
        if (!t.isEmpty() && !addSet.contains(t)) {
          totalDeleted += 1;
          if (headLines.contains(t)) restoredDeleted += 1;
        }
      }
    }
    if (totalAdded == 0 && totalDeleted == 0) return false;
    boolean addedMostlyGone = totalAdded == 0 || (remainingAdded * 10 <= totalAdded);
    boolean deletedMostlyBack = totalDeleted == 0 || (restoredDeleted * 10 >= totalDeleted * 9);
    // 若只有新增行无删除行，要求全部新增行消失才判为回退（否则更可能是后续演进重写）
    if (totalDeleted == 0) {
      return totalAdded > 0 && remainingAdded == 0;
    }
    return addedMostlyGone && deletedMostlyBack;
  }

  // ---------- 隔离工作副本对照（区分旧版本快照滞后） ----------

  private record WorkbenchContainmentResult(String status, int commitsBehind, String detail) {}

  /** integrationVerified=副本自身历史上核实到合入证据；searchComplete=自身检索完整结束且确未命中（不等于未命中）。 */
  private record WorkbenchOwnHistoryResult(
      WorkbenchContainmentResult containment, boolean integrationVerified, boolean searchComplete) {}

  private WorkbenchContainmentResult evaluateWorkbenchContainment(
      String projectId,
      String runId,
      String gitBin,
      Path verifyRepo,
      String verifyHead,
      VerifySourceKind sourceKind,
      ContainmentEval verifiedRepoContEval,
      Path workbenchRepo,
      WorkbenchProbe wbProbe,
      HistoricalIntegrationInfo historical,
      String baselineSha,
      List<ParsedFilePatch> patches,
      PreflightReport preflight,
      Function<String, String> sanitizer) {
    if (!wbProbe.usable()) {
      return new WorkbenchContainmentResult(
          ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED, -1, wbProbe.detail());
    }

    String wbHead = wbProbe.headSha();
    String wbBranch = wbProbe.branch();
    VerifySourceKind wbKind =
        wbProbe.hasRemote() ? VerifySourceKind.REGISTERED_LOCAL_REPO : VerifySourceKind.ISOLATED_NO_REMOTE_COPY;
    int behind = -1;
    // 情况 2 确证“副本早于合入提交 C 且 C 不在其祖先链”后才置真；仅此分支允许在双重肯定证据下判“旧快照滞后”。
    boolean olderSnapshotScope = false;
    String ownPrefix = "";

    if (isHistoricalVerified(historical.status())) {
      // 未配置独立权威只读主线时，verifyRepo 即为隔离工作副本自身，直接复用其评估结果，不伪称“与权威主线同步”
      if (sourceKind != VerifySourceKind.AUTHORITATIVE_MAINLINE && verifiedRepoContEval != null) {
        return new WorkbenchContainmentResult(
            verifiedRepoContEval.status(), -1, wbLabel(wbProbe) + "：" + verifiedRepoContEval.detail());
      }

      String mergedCommit = historical.commitSha();

      // 情况 1：隔离副本 HEAD 与权威主线 HEAD 相同，直接复用权威主线当前包含判断
      if (wbHead.equals(verifyHead)) {
        ContainmentEval eval =
            verifiedRepoContEval != null
                ? verifiedRepoContEval
                : evaluateSubsequentAndContainment(
                    gitBin,
                    verifyRepo,
                    mergedCommit,
                    historical.parentSha(),
                    wbHead,
                    wbBranch,
                    VerifySourceKind.AUTHORITATIVE_MAINLINE,
                    patches,
                    sanitizer);
        return new WorkbenchContainmentResult(
            eval.status(), 0, wbLabel(wbProbe) + "与权威主线同步：" + eval.detail());
      }

      // 情况 2：W_HEAD 是否落后于合入提交 C（历史项目副本仍停留在更早版本）。
      // 祖先关系一律三态：确证不存在/非祖先才继续按各自仓库内证据推导；
      // 读不到（超时、截断、异常、空值）一律降级未核实，绝不把命令失败当作“非祖先”。
      Ancestry wbHeadAnc = ancestryIn(gitBin, verifyRepo, wbHead, verifyHead);
      if (wbHeadAnc == Ancestry.UNKNOWN) {
        return unverifiedWorkbench(wbProbe, "核验其 HEAD 与主线 HEAD 的祖先关系失败或超时");
      }
      if (wbHeadAnc == Ancestry.ANCESTOR) {
        behind = countCommitsBetween(gitBin, verifyRepo, wbHead, verifyHead);
        Ancestry mergedAnc =
            mergedCommit.equals(wbHead) ? Ancestry.ANCESTOR : ancestryIn(gitBin, verifyRepo, mergedCommit, wbHead);
        if (mergedAnc == Ancestry.UNKNOWN) {
          return unverifiedWorkbench(wbProbe, "核验合入提交是否已在副本祖先链中失败或超时");
        }
        olderSnapshotScope = mergedAnc == Ancestry.NOT_ANCESTOR;
        if (olderSnapshotScope) {
          ownPrefix = wbLabel(wbProbe) + "早于权威主线合入提交 " + historical.commitShortSha() + "：";
        }
      }

      // 情况 3：合入提交 C 已存在于隔离工作副本祖先链中（情况 2 已确证滞后时不再重复判定）
      if (!olderSnapshotScope) {
        Ancestry mergedInWb = ancestryIn(gitBin, workbenchRepo, mergedCommit, wbHead);
        if (mergedInWb == Ancestry.UNKNOWN) {
          return unverifiedWorkbench(wbProbe, "核验合入提交与副本 HEAD 的祖先关系失败或超时");
        }
        if (mergedInWb == Ancestry.ANCESTOR) {
          ContainmentEval wbEval =
              evaluateSubsequentAndContainment(
                  gitBin,
                  workbenchRepo,
                  mergedCommit,
                  historical.parentSha(),
                  wbHead,
                  wbBranch,
                  wbKind,
                  patches,
                  sanitizer);
          return new WorkbenchContainmentResult(wbEval.status(), behind, wbEval.detail());
        }
      }
      // 情况 4（合入提交 C 不在隔离副本祖先链中，可能为 squash/rebase 或副本以独立提交合入）
      // 与“历史合入未核实/未检出”共用方法末尾的同一出口，按隔离副本自身历史独立核验。
    }

    // 出口一：不同仓库、或同一仓库但不同 HEAD（主检索范围≠副本自身历史），一律按副本自身历史独立核验；
    // 绝不只凭“合入提交对象不存在于隔离副本”断言不包含，也不把预检冲突当作“已合入后偏移”。
    if (olderSnapshotScope || !sameRealPath(verifyRepo, workbenchRepo) || !verifyHead.equals(wbHead)) {
      String prefix =
          olderSnapshotScope
              ? ownPrefix
              : (isHistoricalVerified(historical.status())
                  ? "权威主线合入提交 "
                      + historical.commitShortSha()
                      + " 不在隔离工作副本祖先链中（可能为 squash/rebase 或副本以独立提交合入）。"
                  : "本次核验来源未核实到本补丁的历史合入记录。");
      // 祖先关系只证明先后，不证明内容缺失：先按副本自身历史与当前内容独立核验，
      // 核实到自身更早合入或当前内容已包含时不得判为滞后。
      WorkbenchOwnHistoryResult own =
          evaluateWorkbenchByOwnHistory(
              projectId, runId, gitBin, workbenchRepo, wbProbe, baselineSha, patches, preflight, behind, prefix, sanitizer);
      if (!olderSnapshotScope
          || own.integrationVerified()
          || ExternalReleaseRecordModels.CONTAINMENT_FULL.equals(own.containment().status())) {
        return own.containment();
      }
      // “旧版本快照未包含”必须同时具备两项肯定证据：副本当前内容可干净套用本补丁（明确不含），
      // 且其自身历史检索完整并确未命中；检索不完整/超时/浅历史/预检冲突一律保留自身未核实结论。
      if (own.searchComplete()
          && ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED.equals(own.containment().status())) {
        return new WorkbenchContainmentResult(
            ExternalReleaseRecordModels.CONTAINMENT_OLDER_SNAPSHOT,
            behind,
            wbLabel(wbProbe)
                + "停留在早于合入提交 "
                + historical.commitShortSha()
                + " 的旧版本快照"
                + (behind > 0 ? "（落后权威主线 " + behind + " 个提交）" : "")
                + "，其自身历史已完整检索且当前内容可干净套用本补丁，未包含属副本滞后，并非未合入。");
      }
      return own.containment();
    }

    // 出口二：主检索与副本共用同一仓库与同一 HEAD —— 主路径检索即副本自身检索，
    // 直接复用其完整性结论（不重复遍历）；检索未完整结束时绝不凭“当前可干净套用”断言副本不包含。
    return ownContentContainment(preflight, wbProbe, searchCompletedWithoutHit(historical), -1, "");
  }

  /**
   * 在隔离工作副本自身历史上独立核验“是否曾合入 / 当前是否仍完整包含”。权威主线与隔离副本可能以各自独立的
   * 提交合入同一改动（C_auth != C_wb），须按副本自身的合入提交与其父提交核验；未核实到证据时预检冲突只报未核实。
   */
  private WorkbenchOwnHistoryResult evaluateWorkbenchByOwnHistory(
      String projectId,
      String runId,
      String gitBin,
      Path workbenchRepo,
      WorkbenchProbe wbProbe,
      String baselineSha,
      List<ParsedFilePatch> patches,
      PreflightReport preflight,
      int behind,
      String prefix,
      Function<String, String> sanitizer) {
    String wbHead = wbProbe.headSha();
    String wbBranch = wbProbe.branch();
    VerifySourceKind wbKind =
        wbProbe.hasRemote() ? VerifySourceKind.REGISTERED_LOCAL_REPO : VerifySourceKind.ISOLATED_NO_REMOTE_COPY;
    Ancestry wbBaselineAncestry = baselineAncestry(gitBin, workbenchRepo, baselineSha, wbHead);

    HistoricalIntegrationInfo wbHist =
        searchHistoricalIntegration(
            projectId,
            runId,
            gitBin,
            workbenchRepo,
            wbHead,
            wbBranch,
            wbProbe.shallow(),
            baselineSha,
            wbBaselineAncestry,
            patches,
            wbKind,
            "isolated_workbench_copy",
            false,
            true,
            sanitizer);

    if (isHistoricalVerified(wbHist.status())) {
      ContainmentEval wbEval =
          evaluateSubsequentAndContainment(
              gitBin,
              workbenchRepo,
              wbHist.commitSha(),
              wbHist.parentSha(),
              wbHead,
              wbBranch,
              wbKind,
              patches,
              sanitizer);
      return new WorkbenchOwnHistoryResult(
          new WorkbenchContainmentResult(
              wbEval.status(),
              behind,
              prefix + "已在隔离工作副本自身历史中核实到合入提交 " + wbHist.commitShortSha() + "：" + wbEval.detail()),
          true,
          true);
    }

    boolean searchComplete = searchCompletedWithoutHit(wbHist);
    return new WorkbenchOwnHistoryResult(
        ownContentContainment(
            preflight,
            wbProbe,
            searchComplete,
            behind,
            prefix
                + "未在隔离工作副本自身历史中核实到本补丁的合入证据（"
                + wbHist.detail()
                + "），不据此推断已合入或未合入。"),
        false,
        searchComplete);
  }

  /**
   * 隔离副本“当前内容比对 → 包含状态”的唯一出口：只有副本自身历史检索已完整结束且未命中时，
   * “当前内容可干净套用”才构成“副本当前不含本补丁”的确凿证据；检索不完整/超时/浅历史/读不到一律降级未核实，
   * 绝不把证据不足转成否定结论。
   */
  private static WorkbenchContainmentResult ownContentContainment(
      PreflightReport preflight,
      WorkbenchProbe wbProbe,
      boolean searchCompletedWithoutHit,
      int behind,
      String prefix) {
    String status = workbenchOnlyContainmentStatus(preflight, wbProbe.usable(), wbProbe.shallow());
    String guard = "";
    if (!searchCompletedWithoutHit && ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED.equals(status)) {
      status = ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
      guard = "其自身历史检索未完整结束，不能据此断言副本未包含本补丁；";
    }
    return new WorkbenchContainmentResult(
        status, behind, prefix + guard + workbenchOnlyContainmentDetail(preflight, wbProbe));
  }

  /**
   * 检索是否“已完整结束且确未命中”。仅两种出口代表候选提交已全部核验完毕：NOT_FOUND，以及未配置权威主线时
   * 对无远端隔离副本返回的 NOT_CONFIGURED（二者都排在浅历史/超上限/读取异常/半匹配歧义/基线不可核验之后）；
   * 其余未核实原因一律视为检索未完整结束。
   */
  private static boolean searchCompletedWithoutHit(HistoricalIntegrationInfo h) {
    if (h == null) return false;
    String status = safe(h.status());
    if (ExternalReleaseRecordModels.HISTORICAL_NOT_FOUND.equals(status)) return true;
    return ExternalReleaseRecordModels.HISTORICAL_UNVERIFIED.equals(status)
        && ExternalReleaseRecordModels.REASON_NOT_CONFIGURED.equals(h.reasonCode());
  }

  /** 祖先/对象判定读不到时的统一出口：保持未核实，绝不把命令失败当作“非祖先/不存在”继续推导。 */
  private static WorkbenchContainmentResult unverifiedWorkbench(WorkbenchProbe wbProbe, String note) {
    return new WorkbenchContainmentResult(
        ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED,
        -1,
        wbLabel(wbProbe)
            + note
            + "，无法判定其与主线合入提交的先后与包含关系，当前包含保持未核实（不据此推断已包含或未包含）。");
  }

  private static String wbLabel(WorkbenchProbe wbProbe) {
    return "隔离工作副本（" + wbProbe.branch() + " @ " + shortSha(wbProbe.headSha()) + "）";
  }

  private static String workbenchOnlyContainmentStatus(PreflightReport preflight, boolean wbUsable, boolean wbShallow) {
    if (!wbUsable || preflight == null) return ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
    // 浅历史副本无法追溯完整祖先链，既不能证明“从未合入”，也不能证明“当前完整包含”，一律降级未核实。
    if (wbShallow) return ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
    return switch (safe(preflight.contentVerdict())) {
      case ExternalDeliveryPreflightModels.CONTENT_INCLUDED ->
          ExternalReleaseRecordModels.CONTAINMENT_FULL;
      // 预检冲突只说明“当前无法干净套用”，可能来自从未合入 + 其他分叉改动同一区域，
      // 也可能来自已合入后被改写；未在隔离副本核实到历史合入证据前，绝不映射为“已合入后部分偏移”。
      case ExternalDeliveryPreflightModels.CONTENT_CONFLICT ->
          ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
      case ExternalDeliveryPreflightModels.CONTENT_APPLICABLE ->
          ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED;
      default -> ExternalReleaseRecordModels.CONTAINMENT_UNVERIFIED;
    };
  }

  private static String workbenchOnlyContainmentDetail(PreflightReport preflight, WorkbenchProbe wbProbe) {
    if (!wbProbe.usable()) return wbProbe.detail();
    if (preflight == null) return "缺少隔离工作副本比对结果。";
    return wbLabel(wbProbe) + "自身内容比对结论：" + preflight.contentVerdictLabel() + "。";
  }

  // ---------- 维度 5：交付预检许可（严格独立，不以历史结果解锁旧补丁或降低门槛） ----------

  private static DeliveryEligibilityInfo computeDeliveryEligibility(
      PreflightReport preflight, HistoricalIntegrationInfo historical) {
    if (preflight == null) {
      return new DeliveryEligibilityInfo(
          ExternalReleaseRecordModels.DELIVERY_UNVERIFIED,
          deliveryLabel(ExternalReleaseRecordModels.DELIVERY_UNVERIFIED),
          false,
          "",
          "未知",
          "缺少交付预检结果，保持停止放行（不降低交付门槛）。");
    }
    // 强防重放保护：一旦权威主线证实本补丁已历史合入，即使本地隔离副本处于旧快照而使预检显示可应用，也必须禁止再次交付旧补丁
    if (isHistoricalVerified(historical.status())) {
      if (preflight.allowDelivery()) {
        return new DeliveryEligibilityInfo(
            ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED,
            deliveryLabel(ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED),
            false,
            preflight.verdict(),
            preflight.verdictLabel(),
            "权威主线已核实历史合入提交 "
                + historical.commitShortSha()
                + "，虽当前隔离副本滞后导致预检显示可应用，仍严格禁止重放旧补丁。");
      }
      if (ExternalDeliveryPreflightModels.VERDICT_CONFLICT.equals(preflight.verdict())) {
        return new DeliveryEligibilityInfo(
            ExternalReleaseRecordModels.DELIVERY_BLOCKED_CONFLICT,
            deliveryLabel(ExternalReleaseRecordModels.DELIVERY_BLOCKED_CONFLICT),
            false,
            preflight.verdict(),
            preflight.verdictLabel(),
            "交付预检保持严格拦截（当前存在冲突/演进分歧）；历史已合入仅解释事实，绝不解锁旧补丁或降低交付门槛。");
      }
      return new DeliveryEligibilityInfo(
          ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED,
          deliveryLabel(ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED),
          false,
          preflight.verdict(),
          preflight.verdictLabel(),
          "本工单已历史合入主线（" + historical.commitShortSha() + "），禁止再次交付或重放旧补丁。");
    }

    return switch (safe(preflight.verdict())) {
      case ExternalDeliveryPreflightModels.VERDICT_INCLUDED ->
          new DeliveryEligibilityInfo(
              ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED,
              deliveryLabel(ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED),
              false,
              preflight.verdict(),
              preflight.verdictLabel(),
              "交付预检确认目标分支已包含全部变更，禁止重复合入。");
      case ExternalDeliveryPreflightModels.VERDICT_CONFLICT ->
          new DeliveryEligibilityInfo(
              ExternalReleaseRecordModels.DELIVERY_BLOCKED_CONFLICT,
              deliveryLabel(ExternalReleaseRecordModels.DELIVERY_BLOCKED_CONFLICT),
              false,
              preflight.verdict(),
              preflight.verdictLabel(),
              "交付预检发现冲突或无法核对，保持停止放行，须基于最新主线重整并重新复核审批。");
      case ExternalDeliveryPreflightModels.VERDICT_REAPPROVAL_REQUIRED ->
          new DeliveryEligibilityInfo(
              ExternalReleaseRecordModels.DELIVERY_BLOCKED_REAPPROVAL,
              deliveryLabel(ExternalReleaseRecordModels.DELIVERY_BLOCKED_REAPPROVAL),
              false,
              preflight.verdict(),
              preflight.verdictLabel(),
              "交付预检要求补齐证据或重新审批，保持停止放行。");
      case ExternalDeliveryPreflightModels.VERDICT_APPLICABLE ->
          new DeliveryEligibilityInfo(
              preflight.allowDelivery()
                  ? ExternalReleaseRecordModels.DELIVERY_ALLOWED
                  : ExternalReleaseRecordModels.DELIVERY_BLOCKED_REAPPROVAL,
              deliveryLabel(
                  preflight.allowDelivery()
                      ? ExternalReleaseRecordModels.DELIVERY_ALLOWED
                      : ExternalReleaseRecordModels.DELIVERY_BLOCKED_REAPPROVAL),
              preflight.allowDelivery(),
              preflight.verdict(),
              preflight.verdictLabel(),
              preflight.allowDelivery()
                  ? "交付预检全部通过（仅只读报告，不执行发布或合并）。"
                  : "交付预检未放行，保持拦截。");
      default ->
          new DeliveryEligibilityInfo(
              ExternalReleaseRecordModels.DELIVERY_UNVERIFIED,
              deliveryLabel(ExternalReleaseRecordModels.DELIVERY_UNVERIFIED),
              false,
              preflight.verdict(),
              preflight.verdictLabel(),
              "交付预检状态未知，保持停止放行。");
    };
  }

  // ---------- 探测隔离工作副本与权威只读主线 ----------

  private record WorkbenchProbe(
      boolean usable,
      String branch,
      String headSha,
      boolean shallow,
      boolean hasRemote,
      String reasonCode,
      String detail,
      SourceMetadata meta) {}

  private WorkbenchProbe probeWorkbench(
      String gitBin, Path wbRepo, String fallbackBranch, String checkedAt, Function<String, String> sanitizer) {
    if (wbRepo == null || blank(gitBin)) {
      String detail = blank(gitBin) ? "本机未找到可用 Git 可执行文件。" : "已登记项目缺少有效的本地工作副本目录。";
      SourceMetadata meta =
          new SourceMetadata(
              "isolatedWorkbench",
              "isolated-workbench",
              "isolated_local_copy",
              "",
              safe(fallbackBranch),
              "",
              "",
              // 未取得任何本地观测时观测时间如实留空，绝不以核对时间冒充
              "",
              wbRepo != null,
              false,
              false,
              "UNAVAILABLE",
              "不可访问",
              ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE,
              detail);
      return new WorkbenchProbe(false, safe(fallbackBranch), "", false, false, ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE, detail, meta);
    }
    if (!isValidGitDir(gitBin, wbRepo)) {
      String detail = "项目登记工作目录不是可读 Git 仓库。";
      SourceMetadata meta =
          new SourceMetadata(
              "isolatedWorkbench",
              "isolated-workbench",
              "isolated_local_copy",
              "",
              safe(fallbackBranch),
              "",
              "",
              // 未取得任何本地观测时观测时间如实留空，绝不以核对时间冒充
              "",
              true,
              false,
              false,
              "UNAVAILABLE",
              "无效仓库",
              ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE,
              detail);
      return new WorkbenchProbe(false, safe(fallbackBranch), "", false, false, ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE, detail, meta);
    }

    GitResult sym = runGitReadOnly(gitBin, wbRepo, "symbolic-ref", "--short", "HEAD");
    String branch = sym.ok() && !sym.stdout().isBlank() ? sym.stdout().trim() : safe(fallbackBranch);
    GitResult headRes = runGitReadOnly(gitBin, wbRepo, "rev-parse", "--verify", "--quiet", "HEAD");
    String headSha = headRes.ok() ? headRes.stdout().trim().toLowerCase(Locale.ROOT) : "";
    if (!SHA40_RE.matcher(headSha).matches()) {
      String detail = "无法解析隔离工作副本当前 HEAD。";
      SourceMetadata meta =
          new SourceMetadata(
              "isolatedWorkbench",
              "isolated-workbench",
              "isolated_local_copy",
              "",
              branch,
              "",
              "",
              // 未解析到 HEAD 即无本地观测，观测时间如实留空
              "",
              true,
              false,
              false,
              "UNAVAILABLE",
              "HEAD 不可解析",
              ExternalReleaseRecordModels.REASON_INCOMPLETE_HISTORY,
              detail);
      return new WorkbenchProbe(false, branch, "", false, false, ExternalReleaseRecordModels.REASON_INCOMPLETE_HISTORY, detail, meta);
    }
    boolean shallow = isShallowRepo(gitBin, wbRepo);
    GitResult remoteCheck = runGitReadOnly(gitBin, wbRepo, "remote");
    boolean hasRemote = remoteCheck.ok() && !remoteCheck.stdout().isBlank();
    String detail =
        "本机隔离工作副本（分支 "
            + (blank(branch) ? "detached" : branch)
            + " · "
            + (hasRemote ? "存在本地 remote 配置" : "无远端隔离副本")
            + (shallow ? " · 浅历史" : "")
            + "）。";
    SourceMetadata meta =
        new SourceMetadata(
            "isolatedWorkbench",
            "isolated-workbench",
            hasRemote ? "local_worktree" : "isolated_no_remote_copy",
            "",
            branch,
            headSha,
            shortSha(headSha),
            // 本次确实只读读取到隔离副本 HEAD，属于真实本地观测时刻
            checkedAt,
            true,
            true,
            false,
            "READY",
            "可读",
            ExternalReleaseRecordModels.REASON_OK,
            sanitizer.apply(detail));
    return new WorkbenchProbe(true, branch, headSha, shallow, hasRemote, ExternalReleaseRecordModels.REASON_OK, detail, meta);
  }

  private record AuthoritativeProbe(
      boolean usable,
      String headSha,
      boolean shallow,
      String reasonCode,
      String detail,
      SourceMetadata meta) {}

  private AuthoritativeProbe probeAuthoritative(
      String gitBin,
      AuthoritativeMainlineProfile profile,
      String checkedAt,
      Instant now,
      Function<String, String> sanitizer) {
    if (profile == null || !profile.configured()) {
      String detail = "未为当前已登记项目配置独立权威只读主线来源（无远端隔离副本不能替代完整权威主线）。";
      SourceMetadata meta =
          new SourceMetadata(
              "authoritativeMainline",
              "未配置独立权威主线",
              "",
              "",
              "",
              "",
              "",
              "",
              false,
              false,
              false,
              "NOT_CONFIGURED",
              "未配置",
              ExternalReleaseRecordModels.REASON_NOT_CONFIGURED,
              detail);
      return new AuthoritativeProbe(false, "", false, ExternalReleaseRecordModels.REASON_NOT_CONFIGURED, detail, meta);
    }
    if (!profile.valid() || profile.repoPath() == null) {
      String status =
          ExternalReleaseSourceConfig.REASON_SOURCE_CONFLICT.equals(profile.reasonCode())
              ? "CONFLICT"
              : (ExternalReleaseSourceConfig.REASON_PERMISSION_DENIED.equals(profile.reasonCode())
                  ? "PERMISSION_DENIED"
                  : "UNAVAILABLE");
      String statusLabel =
          ExternalReleaseSourceConfig.REASON_SOURCE_CONFLICT.equals(profile.reasonCode())
              ? "来源冲突"
              : (ExternalReleaseSourceConfig.REASON_PERMISSION_DENIED.equals(profile.reasonCode())
                  ? "权限不足"
                  : "不可访问");
      SourceMetadata meta =
          new SourceMetadata(
              "authoritativeMainline",
              profile.displayName(),
              profile.sourceType(),
              "",
              profile.shortBranch(),
              "",
              "",
              "",
              true,
              false,
              false,
              status,
              statusLabel,
              mapConfigReasonCode(profile.reasonCode()),
              sanitizer.apply(profile.detail()));
      return new AuthoritativeProbe(false, "", false, mapConfigReasonCode(profile.reasonCode()), profile.detail(), meta);
    }
    if (blank(gitBin) || !isValidGitDir(gitBin, profile.repoPath())) {
      String detail = "配置的权威只读主线来源不是有效的只读 Git 仓库或裸库镜像。";
      SourceMetadata meta =
          new SourceMetadata(
              "authoritativeMainline",
              profile.displayName(),
              profile.sourceType(),
              "",
              profile.shortBranch(),
              "",
              "",
              "",
              true,
              false,
              false,
              "UNAVAILABLE",
              "不可用",
              ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE,
              detail);
      return new AuthoritativeProbe(false, "", false, ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE, detail, meta);
    }

    GitResult refRes =
        runGitReadOnly(gitBin, profile.repoPath(), "rev-parse", "--verify", "--quiet", profile.targetRef());
    String headSha = refRes.ok() ? refRes.stdout().trim().toLowerCase(Locale.ROOT) : "";
    if (!SHA40_RE.matcher(headSha).matches()) {
      String detail = "权威只读主线来源中未解析到目标引用 " + profile.shortBranch() + "。";
      SourceMetadata meta =
          new SourceMetadata(
              "authoritativeMainline",
              profile.displayName(),
              profile.sourceType(),
              "",
              profile.shortBranch(),
              "",
              "",
              "",
              true,
              false,
              false,
              "UNAVAILABLE",
              "目标引用缺失",
              ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE,
              detail);
      return new AuthoritativeProbe(false, "", false, ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE, detail, meta);
    }

    boolean shallow = isShallowRepo(gitBin, profile.repoPath());
    String observedIso =
        sourceConfig.resolveObservedTimestamp(
            profile.declaredObservedAt(), profile.metadataFile(), profile.repoPath(), profile.targetRef());
    // 缺少真实观测时间时绝不回退为本次核对时间：那会伪造观测时间、绕过 maxStaleSeconds 新鲜度校验，
    // 并在滞后镜像上误报“主线未检出合入 / 不包含”。此处如实留空并整体降级为未核实。
    if (blank(observedIso)) {
      String unknownDetail =
          "权威只读主线（"
              + profile.displayName()
              + " · "
              + profile.shortBranch()
              + " @ "
              + shortSha(headSha)
              + "）缺少可核验的真实观测时间（未声明 observedAt，且元数据文件与引用文件时间均不可用），"
              + "无法证明该只读镜像仍覆盖最新合入；历史合入与权威主线当前包含保持未核实（不以核对时间冒充观测时间）。";
      SourceMetadata unknownMeta =
          new SourceMetadata(
              "authoritativeMainline",
              profile.displayName(),
              profile.sourceType(),
              "",
              profile.shortBranch(),
              headSha,
              shortSha(headSha),
              "",
              true,
              true,
              false,
              "UNVERIFIED",
              "未核实（观测时间未知）",
              ExternalReleaseRecordModels.REASON_EVIDENCE_OBSERVED_AT_UNKNOWN,
              sanitizer.apply(unknownDetail));
      return new AuthoritativeProbe(
          false,
          "",
          shallow,
          ExternalReleaseRecordModels.REASON_EVIDENCE_OBSERVED_AT_UNKNOWN,
          unknownDetail,
          unknownMeta);
    }
    FreshnessCheck fresh = ExternalReleaseSourceConfig.checkFreshness(observedIso, profile.maxStaleSeconds(), now);

    String status = fresh.stale() ? "STALE" : (shallow ? "INCOMPLETE" : "VERIFIED");
    String statusLabel = fresh.stale() ? "证据已过期" : (shallow ? "浅历史（受限）" : "可读（权威）");
    String reasonCode =
        fresh.stale()
            ? ExternalReleaseRecordModels.REASON_EVIDENCE_STALE
            : (shallow ? ExternalReleaseRecordModels.REASON_INCOMPLETE_HISTORY : ExternalReleaseRecordModels.REASON_OK);
    String detail =
        "权威只读主线（"
            + profile.displayName()
            + " · "
            + profile.shortBranch()
            + " @ "
            + shortSha(headSha)
            + "）；"
            + fresh.note()
            + (shallow ? "（注意：该镜像为浅历史，祖先链可能不完整）" : "");
    SourceMetadata meta =
        new SourceMetadata(
            "authoritativeMainline",
            profile.displayName(),
            profile.sourceType(),
            "",
            profile.shortBranch(),
            headSha,
            shortSha(headSha),
            blank(fresh.observedAt()) ? observedIso : fresh.observedAt(),
            true,
            true,
            fresh.stale(),
            status,
            statusLabel,
            reasonCode,
            sanitizer.apply(detail));
    return new AuthoritativeProbe(true, headSha, shallow, reasonCode, detail, meta);
  }

  // ---------- 同项目同伴补丁读取（仅用于 L2 共享文件整合提交组合重建，严格只读） ----------

  private List<List<ParsedFilePatch>> loadSiblingApprovedPatches(
      String projectId, String selfRunId, Set<String> targetPaths) {
    List<List<ParsedFilePatch>> out = new ArrayList<>();
    try {
      List<ExternalHubModels.RunSummary> runs = hubService.listRuns(projectId);
      int scanned = 0;
      for (ExternalHubModels.RunSummary rs : runs) {
        if (scanned >= MAX_SIBLING_RUNS_SCAN) break;
        if (rs == null || selfRunId.equals(rs.runId())) continue;
        scanned += 1;
        try {
          ExternalHubService.PreflightInput sib = hubService.loadPreflightInput(projectId, rs.runId());
          if (blank(sib.manifestPatchSha256())
              || sib.patchText() == null
              || !sib.manifestPatchSha256().equalsIgnoreCase(sib.actualPatchSha256())) {
            continue;
          }
          List<ParsedFilePatch> parsed = ExternalDeliveryPreflightService.parseUnifiedPatch(sib.patchText());
          if (parsed.isEmpty()) continue;
          boolean overlaps = false;
          for (ParsedFilePatch fp : parsed) {
            if (targetPaths.contains(fp.displayPath())) {
              overlaps = true;
              break;
            }
          }
          if (overlaps) out.add(parsed);
        } catch (RuntimeException ignored) {
          // 跳过不可读历史工单
        }
      }
    } catch (RuntimeException ignored) {
      return List.of();
    }
    return out;
  }

  // ---------- 纯只读 Git 命令辅助 ----------

  boolean isValidGitDir(String gitBin, Path repo) {
    GitResult res = runGitReadOnly(gitBin, repo, "rev-parse", "--git-dir");
    return res.ok() && !res.stdout().isBlank();
  }

  boolean isShallowRepo(String gitBin, Path repo) {
    GitResult res = runGitReadOnly(gitBin, repo, "rev-parse", "--is-shallow-repository");
    return res.ok() && "true".equalsIgnoreCase(res.stdout().trim());
  }

  /**
   * 提交对象存在性三态。{@code rev-parse --verify --quiet <sha>^{commit}} 退出码 1 表示该仓库确证无法解析为提交
   * （跨仓库确证不存在，不阻断改用各自仓库内证据）；超时/截断/其余退出码（仓库不可读等）一律读不到。
   */
  ObjectPresence commitObjectPresence(String gitBin, Path repo, String sha) {
    if (!SHA40_RE.matcher(safe(sha)).matches()) return ObjectPresence.UNKNOWN;
    GitResult res = runGitReadOnly(gitBin, repo, "rev-parse", "--verify", "--quiet", sha + "^{commit}");
    if (res.timedOut() || res.truncated()) return ObjectPresence.UNKNOWN;
    if (res.exitCode() == 0) return ObjectPresence.PRESENT;
    return res.exitCode() == 1 ? ObjectPresence.ABSENT : ObjectPresence.UNKNOWN;
  }

  /**
   * “该提交在本仓库是否为另一提交的祖先”的唯一三态出口：对象确证不存在视为 NOT_ANCESTOR（跨仓库确证不存在，
   * 不阻断改用各自仓库内证据）；超时/截断/异常/空值一律 UNKNOWN。
   */
  private Ancestry ancestryIn(String gitBin, Path repo, String ancestorSha, String descendantSha) {
    if (!SHA40_RE.matcher(safe(ancestorSha)).matches()) return Ancestry.UNKNOWN;
    ObjectPresence presence = commitObjectPresence(gitBin, repo, ancestorSha);
    if (presence == ObjectPresence.PRESENT) return checkAncestry(gitBin, repo, ancestorSha, descendantSha);
    return presence == ObjectPresence.ABSENT ? Ancestry.NOT_ANCESTOR : Ancestry.UNKNOWN;
  }

  /** 基线为空视为 NOT_ANCESTOR（改按根到 HEAD 全量检索）；其余同 ancestryIn。 */
  private Ancestry baselineAncestry(String gitBin, Path repo, String baselineSha, String headSha) {
    return blank(baselineSha) ? Ancestry.NOT_ANCESTOR : ancestryIn(gitBin, repo, baselineSha, headSha);
  }

  /** 祖先关系三态：仅退出码 0/1 才是确证是/否；超时、截断、其余退出码与非法入参一律 UNKNOWN。 */
  Ancestry checkAncestry(String gitBin, Path repo, String ancestorSha, String descendantSha) {
    if (!SHA40_RE.matcher(safe(ancestorSha)).matches() || !SHA40_RE.matcher(safe(descendantSha)).matches()) {
      return Ancestry.UNKNOWN;
    }
    GitResult res = runGitReadOnly(gitBin, repo, "merge-base", "--is-ancestor", ancestorSha, descendantSha);
    if (res.timedOut() || res.truncated()) return Ancestry.UNKNOWN;
    if (res.exitCode() == 0) return Ancestry.ANCESTOR;
    return res.exitCode() == 1 ? Ancestry.NOT_ANCESTOR : Ancestry.UNKNOWN;
  }

  Set<String> rootCommits(String gitBin, Path repo, String headSha) {
    GitResult res = runGitReadOnly(gitBin, repo, "rev-list", "--max-parents=0", headSha);
    if (!res.ok() || res.stdout().isBlank()) return Set.of();
    Set<String> out = new LinkedHashSet<>();
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(res.stdout()))) {
      String s = line.trim().toLowerCase(Locale.ROOT);
      if (SHA40_RE.matcher(s).matches()) out.add(s);
    }
    return out;
  }

  int countCommitsBetween(String gitBin, Path repo, String fromSha, String toSha) {
    GitResult res = runGitReadOnly(gitBin, repo, "rev-list", "--count", fromSha + ".." + toSha);
    if (!res.ok()) return -1;
    try {
      return Integer.parseInt(res.stdout().trim());
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private CandidateListResult listCandidateCommits(
      String gitBin,
      Path repo,
      String baselineSha,
      String headSha,
      Set<String> paths,
      Function<String, String> sanitizer) {
    String range = blank(baselineSha) ? headSha : (baselineSha + ".." + headSha);
    // --first-parent 才把遍历限制在主线第一父链上：旁支提交即使已合并，其内容若未被合并点相对第一父的净差异接纳，
    // 就不算主线合入记录；--show-pulls 额外纳入“相对第一父有改动、但与后续父提交 TREESAME”的合并提交，避免漏检与占用上限。
    List<String> args = new ArrayList<>();
    args.add("log");
    args.add("--no-color");
    args.add("--first-parent");
    args.add("--show-pulls");
    args.add("-n");
    args.add(Integer.toString(MAX_CANDIDATE_COMMITS + 1));
    args.add("--format=%H%x1f%h%x1f%P%x1f%aI%x1f%s");
    args.add(range);
    args.add("--");
    args.addAll(paths);

    GitResult res = runGitReadOnly(gitBin, repo, args.toArray(String[]::new));
    if (!res.ok()) {
      String reason =
          res.timedOut()
              ? "候选提交检索（git log）超时"
              : (res.truncated()
                  ? "候选提交检索（git log）输出超出上限被截断"
                  : "候选提交检索（git log）执行失败（exit=" + res.exitCode() + "）");
      return new CandidateListResult(List.of(), true, res.timedOut(), res.truncated(), false, reason);
    }

    List<CandidateCommit> out = new ArrayList<>(parseCandidateLines(res.stdout(), sanitizer));

    // 按本次 -n <上限+1> 的原始返回条数判定是否被截断（而非合并去重后的条数），避免静默漏检更早提交。
    boolean hitLimit = out.size() > MAX_CANDIDATE_COMMITS;
    List<CandidateCommit> bounded =
        hitLimit ? new ArrayList<>(out.subList(0, MAX_CANDIDATE_COMMITS)) : out;
    String reason =
        hitLimit
            ? "候选提交数量超过单次检索上限（" + MAX_CANDIDATE_COMMITS + " 笔），存在未纳入扫描的更早历史提交"
            : "";
    return new CandidateListResult(bounded, false, false, false, hitLimit, reason);
  }

  private List<CandidateCommit> parseCandidateLines(String stdout, Function<String, String> sanitizer) {
    if (stdout == null || stdout.isBlank()) return List.of();
    List<CandidateCommit> out = new ArrayList<>();
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(stdout))) {
      if (line.isBlank()) continue;
      String[] parts = line.split("\u001f", 5);
      if (parts.length < 5) continue;
      String sha = parts[0].trim().toLowerCase(Locale.ROOT);
      if (!SHA40_RE.matcher(sha).matches()) continue;
      String parentsRaw = parts[2].trim();
      String firstParent =
          parentsRaw.isEmpty()
              ? EMPTY_TREE_SHA
              : parentsRaw.split("\\s+")[0].trim().toLowerCase(Locale.ROOT);
      out.add(
          new CandidateCommit(
              sha,
              parts[1].trim().toLowerCase(Locale.ROOT),
              firstParent,
              parts[3].trim(),
              sanitizer.apply(parts[4].trim())));
    }
    return out;
  }

  private ChangedFilesResult listFilesChangedInCommit(
      String gitBin, Path repo, String parentSha, String commitSha) {
    GitResult res =
        runGitReadOnly(gitBin, repo, "diff-tree", "--no-commit-id", "--name-only", "-r", parentSha, commitSha);
    if (!res.ok()) {
      String note =
          res.timedOut()
              ? "git diff-tree 超时"
              : (res.truncated() ? "git diff-tree 输出超限截断" : "git diff-tree 失败（exit=" + res.exitCode() + "）");
      return new ChangedFilesResult(false, res.timedOut(), res.truncated(), Set.of(), note);
    }
    if (res.stdout().isBlank()) {
      return new ChangedFilesResult(true, false, false, Set.of(), "");
    }
    Set<String> out = new LinkedHashSet<>();
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(res.stdout()))) {
      if (!line.isBlank()) out.add(line.trim());
    }
    return new ChangedFilesResult(true, false, false, out, "");
  }

  private record PathsIdenticalCheck(boolean known, boolean identical, String note) {}

  /** 树级核对两提交在目标路径上是否完全一致：直接比较两棵树，不经过路径历史简化，不会因合并提交 TREESAME 漏检。 */
  private PathsIdenticalCheck verifyPathsIdenticalBetween(
      String gitBin, Path repo, String fromSha, String toSha, Set<String> paths) {
    if (blank(gitBin) || repo == null || blank(fromSha) || blank(toSha) || paths == null || paths.isEmpty()) {
      return new PathsIdenticalCheck(false, false, "缺少可比对的提交或目标路径");
    }
    List<String> args = new ArrayList<>();
    args.add("diff");
    args.add("--no-color");
    args.add("--name-only");
    args.add(fromSha);
    args.add(toSha);
    args.add("--");
    args.addAll(paths);
    GitResult res = runGitReadOnly(gitBin, repo, args.toArray(String[]::new));
    if (res.timedOut()) return new PathsIdenticalCheck(false, false, "git diff 超时");
    if (res.truncated()) return new PathsIdenticalCheck(false, false, "git diff 输出超限截断");
    if (res.exitCode() < 0) return new PathsIdenticalCheck(false, false, "git diff 执行异常");
    if (!res.ok()) {
      return new PathsIdenticalCheck(false, false, "git diff 失败（exit=" + res.exitCode() + "）");
    }
    return new PathsIdenticalCheck(true, res.stdout().isBlank(), "");
  }

  private CommitDiffLoadResult loadSingleCommitFileDiff(
      String gitBin, Path repo, CandidateCommit cand, ParsedFilePatch fp, Function<String, String> sanitizer) {
    List<String> args = new ArrayList<>();
    args.add("diff");
    args.add("--no-color");
    args.add("-U0");
    args.add(cand.parentSha());
    args.add(cand.sha());
    args.add("--");
    if (!blank(fp.oldPath())) args.add(fp.oldPath());
    if (!blank(fp.newPath()) && !fp.newPath().equals(fp.oldPath())) args.add(fp.newPath());

    GitResult res = runGitReadOnly(gitBin, repo, args.toArray(String[]::new));
    if (!res.ok()) {
      String note =
          res.timedOut()
              ? "git diff 超时"
              : (res.truncated() ? "git diff 输出超限截断" : "git diff 失败（exit=" + res.exitCode() + "）");
      return new CommitDiffLoadResult(null, true, note);
    }

    Set<String> added = new LinkedHashSet<>();
    Set<String> removed = new LinkedHashSet<>();
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(res.stdout()))) {
      collectDiffLine(line, added, removed);
    }
    CommitMeta meta = new CommitMeta(cand.sha(), cand.shortSha(), cand.committedAt(), sanitizer.apply(cand.subject()));
    return new CommitDiffLoadResult(new CommitDiffInfo(meta, added, removed), false, "");
  }

  private static void collectDiffLine(String line, Set<String> added, Set<String> removed) {
    if (line.startsWith("+") && !line.startsWith("+++ ")) {
      String t = line.substring(1).trim();
      if (!t.isEmpty()) added.add(t);
    } else if (line.startsWith("-") && !line.startsWith("--- ")) {
      String t = line.substring(1).trim();
      if (!t.isEmpty()) removed.add(t);
    }
  }

  private record RangeDiffLoadResult(
      List<CommitDiffInfo> diffs, boolean abnormalFailure, String failureNote, boolean hitLimit) {}

  /**
   * 读取 parentSha..headSha 区间内触及该文件的提交差异；超过单次检索上限即标记 hitLimit，此时合入提交自身区间
   * 可能落在被截断的更早区间内，须单独补取 parentSha..mergedCommitSha。hitLimit 为真时只允许肯定或未核实结论。
   */
  private RangeDiffLoadResult loadHeadRangeDiffs(
      String gitBin,
      Path repo,
      String parentSha,
      String mergedCommitSha,
      String headSha,
      ParsedFilePatch fp,
      Function<String, String> sanitizer) {
    RangeDiffLoadResult full = loadRangeFileDiffs(gitBin, repo, parentSha, headSha, fp, sanitizer);
    if (full.abnormalFailure() || !full.hitLimit()) return full;
    RangeDiffLoadResult mergeSide = loadRangeFileDiffs(gitBin, repo, parentSha, mergedCommitSha, fp, sanitizer);
    if (mergeSide.abnormalFailure()) return mergeSide;
    List<CommitDiffInfo> diffs = new ArrayList<>(mergeSide.diffs());
    diffs.addAll(full.diffs());
    return new RangeDiffLoadResult(diffs, false, "", true);
  }

  private static String rangeLimitNote() {
    return "合入提交前后触及该文件的提交超过单次检索上限（"
        + MAX_LATER_COMMITS
        + " 笔），后续差异可能不完整，无法确证当前是否仍完整包含或已回退";
  }

  private RangeDiffLoadResult loadRangeFileDiffs(
      String gitBin, Path repo, String fromSha, String toSha, ParsedFilePatch fp, Function<String, String> sanitizer) {
    if (blank(toSha) || toSha.equals(fromSha)) {
      return new RangeDiffLoadResult(List.of(), false, "", false);
    }
    String revRange = (blank(fromSha) || EMPTY_TREE_SHA.equals(fromSha)) ? toSha : (fromSha + ".." + toSha);
    List<String> args = new ArrayList<>();
    args.addAll(
        List.of(
            "log",
            "-p",
            // 合并提交只取相对第一父的净差异（-m 会把主线本就存在的旧行标成 '+'）；
            // --first-parent 才把遍历限制在主线第一父链上，避免展开被丢弃的旁支普通提交。
            "--diff-merges=first-parent",
            "--first-parent",
            // 路径限定下默认历史简化会把“相对第一父有改动、但与后续父提交 TREESAME”的干净合入合并提交裁剪掉，
            // --show-pulls 让这类合并提交仍输出相对第一父的净差异，避免把主线合入误判为缺少历史提交佐证。
            "--show-pulls",
            "--no-color",
            "-U0",
            "-n",
            Integer.toString(MAX_LATER_COMMITS + 1),
            "--format=SAYHI_COMMIT%x1f%H%x1f%h%x1f%aI%x1f%s",
            revRange,
            "--"));
    if (!blank(fp.oldPath())) args.add(fp.oldPath());
    if (!blank(fp.newPath()) && !fp.newPath().equals(fp.oldPath())) args.add(fp.newPath());

    GitResult res = runGitReadOnly(gitBin, repo, args.toArray(String[]::new));
    if (!res.ok()) {
      // 读不到后续提交差异属于“无法核实”，不得静默当作“无后续改动证据”参与包含判定。
      String note =
          res.timedOut()
              ? "读取后续提交差异（git log -p）超时"
              : (res.truncated()
                  ? "读取后续提交差异（git log -p）输出超限截断"
                  : "读取后续提交差异（git log -p）失败（exit=" + res.exitCode() + "）");
      return new RangeDiffLoadResult(List.of(), true, note, false);
    }
    if (res.stdout().isBlank()) return new RangeDiffLoadResult(List.of(), false, "", false);

    List<CommitDiffInfo> out = new ArrayList<>();
    Set<String> distinctShas = new LinkedHashSet<>();
    CommitMeta curMeta = null;
    Set<String> curAdded = null;
    Set<String> curRemoved = null;
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(res.stdout()))) {
      if (line.startsWith("SAYHI_COMMIT\u001f")) {
        if (curMeta != null) out.add(new CommitDiffInfo(curMeta, curAdded, curRemoved));
        String[] parts = line.split("\u001f", 5);
        if (parts.length >= 5) {
          curMeta =
              new CommitMeta(
                  parts[1].trim().toLowerCase(Locale.ROOT),
                  parts[2].trim().toLowerCase(Locale.ROOT),
                  parts[3].trim(),
                  sanitizer.apply(parts[4].trim()));
          distinctShas.add(curMeta.sha());
          curAdded = new LinkedHashSet<>();
          curRemoved = new LinkedHashSet<>();
        } else {
          curMeta = null;
        }
        continue;
      }
      if (curMeta == null) continue;
      collectDiffLine(line, curAdded, curRemoved);
    }
    if (curMeta != null) out.add(new CommitDiffInfo(curMeta, curAdded, curRemoved));
    // 按本次 -n <上限+1> 的原始返回提交数（合并提交按 sha 去重）判定截断，避免静默漏取更早的提交差异。
    return new RangeDiffLoadResult(out, false, "", distinctShas.size() > MAX_LATER_COMMITS);
  }

  private LaterCommitsResult listLaterTouchingCommits(
      String gitBin,
      Path repo,
      String fromSha,
      String toSha,
      Set<String> patchPaths,
      Function<String, String> sanitizer) {
    // 单次路径过滤检索：--first-parent 把遍历限制在主线第一父链上（合并点丢弃的旁支提交不计入主线演进）；
    // --show-pulls 额外纳入“相对第一父有改动、但与后续父提交 TREESAME”的合并提交，避免无关合并占用 -n 上限。
    List<String> args = new ArrayList<>();
    args.addAll(
        List.of(
            "log",
            "--no-color",
            "--name-only",
            "--first-parent",
            "--show-pulls",
            "-n",
            Integer.toString(MAX_LATER_COMMITS + 1),
            "--format=SAYHI_LATER%x1f%H%x1f%h%x1f%aI%x1f%s%x1f%P",
            fromSha + ".." + toSha,
            "--"));
    args.addAll(patchPaths);

    GitResult res = runGitReadOnly(gitBin, repo, args.toArray(String[]::new));
    if (!res.ok()) {
      String note =
          res.timedOut()
              ? "git log 超时"
              : (res.truncated() ? "git log 输出超限截断" : "git log 失败（exit=" + res.exitCode() + "）");
      return new LaterCommitsResult(false, false, List.of(), note);
    }

    Map<String, List<String>> filesBySha = new LinkedHashMap<>();
    Map<String, CommitMeta> metaBySha = new LinkedHashMap<>();
    Map<String, String> parentsBySha = new LinkedHashMap<>();
    String currentSha = null;
    for (String line : ExternalDeliveryPreflightService.splitLines(ExternalDeliveryPreflightService.normEol(res.stdout()))) {
      if (line.startsWith("SAYHI_LATER\u001f")) {
        String[] parts = line.split("\u001f", 6);
        if (parts.length >= 6) {
          String sha = parts[1].trim().toLowerCase(Locale.ROOT);
          currentSha = sha;
          metaBySha.put(
              sha,
              new CommitMeta(
                  sha,
                  parts[2].trim().toLowerCase(Locale.ROOT),
                  parts[3].trim(),
                  sanitizer.apply(parts[4].trim())));
          filesBySha.putIfAbsent(sha, new ArrayList<>());
          parentsBySha.put(sha, parts[5].trim());
        } else {
          currentSha = null;
        }
        continue;
      }
      if (currentSha != null && !line.isBlank()) {
        String p = line.trim();
        if (patchPaths.contains(p)) {
          List<String> list = filesBySha.get(currentSha);
          if (list != null && !list.contains(p)) list.add(p);
        }
      }
    }

    // 按本次 -n <上限+1> 的原始返回条数判定截断（而非过滤后的条数），避免静默漏检更早的后续提交。
    int rawCount = metaBySha.size();
    List<RelatedCommit> out = new ArrayList<>();
    for (Map.Entry<String, CommitMeta> e : metaBySha.entrySet()) {
      String sha = e.getKey();
      CommitMeta m = e.getValue();
      List<String> files = filesBySha.getOrDefault(sha, List.of());
      String parentsRaw = parentsBySha.getOrDefault(sha, "").trim();
      String[] parents = parentsRaw.isEmpty() ? new String[0] : parentsRaw.split("\\s+");
      if (parents.length >= 2) {
        // 合并提交不带 -m 时不输出文件名：统一按第一父提交读取净差异文件，
        // 第二父链上的单独改动不算主线已接纳的后续改动。
        String firstParent = parents[0].trim().toLowerCase(Locale.ROOT);
        if (!SHA40_RE.matcher(firstParent).matches()) {
          return new LaterCommitsResult(
              false, false, List.of(), "后续合并提交 " + shortSha(sha) + " 缺少可核验的第一父提交");
        }
        ChangedFilesResult cf = listFilesChangedInCommit(gitBin, repo, firstParent, sha);
        if (!cf.ok()) {
          return new LaterCommitsResult(
              false,
              false,
              List.of(),
              "读取后续合并提交 " + shortSha(sha) + " 相对第一父提交的变更文件失败（" + cf.errorNote() + "）");
        }
        List<String> touched = new ArrayList<>();
        for (String f : cf.files()) {
          if (patchPaths.contains(f) && !touched.contains(f)) touched.add(f);
        }
        if (touched.isEmpty()) continue;
        files = touched;
      }
      out.add(new RelatedCommit(m.sha(), m.shortSha(), m.subject(), m.committedAt(), files.size(), List.copyOf(files)));
    }

    boolean hitLimit = rawCount > MAX_LATER_COMMITS;
    List<RelatedCommit> bounded =
        hitLimit
            ? List.copyOf(out.subList(0, Math.min(out.size(), MAX_LATER_COMMITS)))
            : List.copyOf(out);
    return new LaterCommitsResult(true, hitLimit, bounded, "");
  }

  private GitTextRead gitShowTextChecked(String gitBin, Path repo, String commitSha, String relPath) {
    if (blank(commitSha) || blank(relPath) || EMPTY_TREE_SHA.equals(commitSha)) {
      return new GitTextRead(false, false, null, "");
    }
    GitResult res = runGitReadOnly(gitBin, repo, "show", commitSha + ":" + relPath);
    if (res.ok()) {
      return new GitTextRead(true, false, res.stdout(), "");
    }
    if (res.timedOut()) {
      return new GitTextRead(false, true, null, "git show 超时");
    }
    if (res.truncated()) {
      return new GitTextRead(false, true, null, "git show 输出超限截断");
    }
    if (res.exitCode() < 0) {
      return new GitTextRead(false, true, null, "git show 执行异常");
    }
    return new GitTextRead(false, false, null, "");
  }

  private GitBlobRead gitBlobIdChecked(String gitBin, Path repo, String commitSha, String relPath) {
    if (blank(commitSha) || blank(relPath) || EMPTY_TREE_SHA.equals(commitSha)) {
      return new GitBlobRead(false, false, "", "");
    }
    GitResult res = runGitReadOnly(gitBin, repo, "rev-parse", "--verify", "--quiet", commitSha + ":" + relPath);
    if (res.ok()) {
      return new GitBlobRead(true, false, res.stdout().trim().toLowerCase(Locale.ROOT), "");
    }
    if (res.timedOut()) {
      return new GitBlobRead(false, true, "", "git rev-parse 超时");
    }
    if (res.truncated()) {
      return new GitBlobRead(false, true, "", "git rev-parse 输出超限截断");
    }
    if (res.exitCode() < 0) {
      return new GitBlobRead(false, true, "", "git rev-parse 执行异常");
    }
    return new GitBlobRead(false, false, "", "");
  }

  private static boolean isAbnormalMergeFailure(GitResult r) {
    return r == null || r.timedOut() || r.truncated() || r.exitCode() < 0;
  }

  private GitResult mergeTextsInTemp(
      String gitBin, Path tempDir, String prefix, String ours, String base, String theirs)
      throws IOException {
    Path oursFile = tempDir.resolve(prefix + "-ours.txt");
    Path baseFile = tempDir.resolve(prefix + "-base.txt");
    Path theirsFile = tempDir.resolve(prefix + "-theirs.txt");
    Files.writeString(oursFile, ExternalDeliveryPreflightService.normEol(ours), StandardCharsets.UTF_8);
    Files.writeString(baseFile, ExternalDeliveryPreflightService.normEol(base), StandardCharsets.UTF_8);
    Files.writeString(theirsFile, ExternalDeliveryPreflightService.normEol(theirs), StandardCharsets.UTF_8);
    List<String> cmd =
        List.of(
            gitBin,
            "merge-file",
            "-p",
            oursFile.getFileName().toString(),
            baseFile.getFileName().toString(),
            theirsFile.getFileName().toString());
    return execGitProcess(cmd, tempDir);
  }

  GitResult runGitReadOnly(String gitBin, Path repo, String... gitArgs) {
    String nullDev = nullDevice();
    List<String> cmd = new ArrayList<>(gitArgs.length + 22);
    cmd.add(gitBin);
    cmd.add("--no-optional-locks");
    cmd.add("-C");
    cmd.add(repo.toString());
    cmd.add("-c");
    cmd.add("core.hooksPath=" + nullDev);
    cmd.add("-c");
    cmd.add("core.fsmonitor=false");
    cmd.add("-c");
    cmd.add("core.attributesFile=" + nullDev);
    cmd.add("-c");
    cmd.add("core.quotepath=false");
    cmd.add("-c");
    cmd.add("core.sshCommand=false");
    cmd.add("-c");
    cmd.add("credential.helper=");
    cmd.add("-c");
    cmd.add("protocol.ext.allow=never");
    cmd.add("-c");
    cmd.add("gc.auto=0");
    cmd.addAll(List.of(gitArgs));
    return execGitProcess(cmd, repo);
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
                    if (remaining > 0) out.write(buf, 0, Math.min(n, remaining));
                    if (n > remaining) {
                      truncated.set(true);
                      proc.destroyForcibly();
                      break;
                    }
                  }
                } catch (IOException ignored) {
                }
              },
              "hist-verify-git-reader");
      reader.setDaemon(true);
      reader.start();
      boolean finished = proc.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (!finished) {
        proc.destroyForcibly();
        reader.join(1000);
        return new GitResult(-1, "", true, true);
      }
      reader.join(1500);
      if (reader.isAlive()) {
        truncated.set(true);
      }
      return new GitResult(proc.exitValue(), out.toString(StandardCharsets.UTF_8), truncated.get(), false);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      if (process != null) process.destroyForcibly();
      return new GitResult(-1, "", false, true);
    } catch (Exception e) {
      if (process != null) process.destroyForcibly();
      return new GitResult(-1, "", false, false);
    }
  }

  // ---------- 工具方法与文案映射 ----------

  private static String repoScopeLabel(VerifySourceKind kind) {
    if (kind == null) return "核验仓库";
    return switch (kind) {
      case AUTHORITATIVE_MAINLINE -> "权威主线";
      case REGISTERED_LOCAL_REPO -> "本地登记仓库（未配置独立权威主线）";
      case ISOLATED_NO_REMOTE_COPY -> "本地无远端隔离副本（未配置独立权威主线）";
    };
  }

  private static void addIncompleteReason(List<String> reasons, String reason) {
    if (blank(reason) || reasons.size() >= 3 || reasons.contains(reason)) return;
    reasons.add(reason);
  }

  private static boolean areAllPatchPathsSafe(List<ParsedFilePatch> patches) {
    for (ParsedFilePatch fp : patches) {
      if (!ExternalDeliveryPreflightService.isSafeRepoRelativePath(fp.displayPath())) return false;
      if (!blank(fp.oldPath()) && !ExternalDeliveryPreflightService.isSafeRepoRelativePath(fp.oldPath())) return false;
      if (!blank(fp.newPath()) && !ExternalDeliveryPreflightService.isSafeRepoRelativePath(fp.newPath())) return false;
    }
    return true;
  }

  private static Set<String> collectPatchPaths(List<ParsedFilePatch> patches) {
    Set<String> paths = new LinkedHashSet<>();
    for (ParsedFilePatch fp : patches) {
      if (!blank(fp.oldPath())) paths.add(fp.oldPath());
      if (!blank(fp.newPath())) paths.add(fp.newPath());
    }
    return paths;
  }

  private static boolean commitCoversAllPatchFiles(List<ParsedFilePatch> patches, Set<String> touched) {
    if (touched.isEmpty()) return false;
    for (ParsedFilePatch fp : patches) {
      boolean hit =
          (!blank(fp.newPath()) && touched.contains(fp.newPath()))
              || (!blank(fp.oldPath()) && touched.contains(fp.oldPath()));
      if (!hit) return false;
    }
    return true;
  }

  private static int countTotalHunks(List<ParsedFilePatch> patches) {
    int n = 0;
    for (ParsedFilePatch fp : patches) {
      n += Math.max(1, fp.hunks().size());
    }
    return n;
  }

  private static boolean sameRealPath(Path a, Path b) {
    if (a == null || b == null) return false;
    try {
      return a.toRealPath().equals(b.toRealPath());
    } catch (IOException e) {
      return a.normalize().equals(b.normalize());
    }
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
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

  static boolean isHistoricalVerified(String status) {
    return ExternalReleaseRecordModels.HISTORICAL_VERIFIED_EXACT.equals(status)
        || ExternalReleaseRecordModels.HISTORICAL_VERIFIED_COMBINED.equals(status);
  }

  private static HistoricalIntegrationInfo unverifiedHistorical(
      String reasonCode, int totalFiles, String verifiedAgainst, String detail) {
    return new HistoricalIntegrationInfo(
        ExternalReleaseRecordModels.HISTORICAL_UNVERIFIED,
        historicalLabel(ExternalReleaseRecordModels.HISTORICAL_UNVERIFIED),
        reasonCode,
        "",
        "",
        "",
        "",
        "",
        "",
        "NONE",
        0,
        totalFiles,
        0,
        0,
        List.of(),
        false,
        verifiedAgainst,
        detail);
  }

  private static HistoricalIntegrationInfo notFoundHistorical(
      List<ParsedFilePatch> patches, String verifiedAgainst, String detail) {
    return new HistoricalIntegrationInfo(
        ExternalReleaseRecordModels.HISTORICAL_NOT_FOUND,
        historicalLabel(ExternalReleaseRecordModels.HISTORICAL_NOT_FOUND),
        ExternalReleaseRecordModels.REASON_OK,
        "",
        "",
        "",
        "",
        "",
        "",
        "NONE",
        0,
        patches.size(),
        0,
        countTotalHunks(patches),
        List.of(),
        false,
        verifiedAgainst,
        detail);
  }

  static String historicalLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.HISTORICAL_VERIFIED_EXACT -> "已核实（精确单提交合入）";
      case ExternalReleaseRecordModels.HISTORICAL_VERIFIED_COMBINED -> "已核实（整合提交内容核实）";
      case ExternalReleaseRecordModels.HISTORICAL_NOT_FOUND -> "主线未检出合入";
      default -> "历史合入未核实";
    };
  }

  static String subsequentLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.SUBSEQUENT_UNCHANGED -> "无后续改动";
      case ExternalReleaseRecordModels.SUBSEQUENT_MODIFIED -> "后续提交改写了共享文件";
      case ExternalReleaseRecordModels.SUBSEQUENT_REVERTED -> "后续提交已回退";
      case ExternalReleaseRecordModels.SUBSEQUENT_NOT_APPLICABLE -> "不适用";
      default -> "未核实";
    };
  }

  static String containmentLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.CONTAINMENT_FULL -> "完整包含";
      case ExternalReleaseRecordModels.CONTAINMENT_PARTIAL -> "因后续改动部分偏移/冲突";
      case ExternalReleaseRecordModels.CONTAINMENT_OLDER_SNAPSHOT -> "旧版本快照未包含（副本滞后）";
      case ExternalReleaseRecordModels.CONTAINMENT_NOT_CONTAINED -> "不包含";
      default -> "未核实";
    };
  }

  static String deliveryLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.DELIVERY_ALLOWED -> "预检通过（仅只读，不自动发布）";
      case ExternalReleaseRecordModels.DELIVERY_BLOCKED_INTEGRATED -> "禁止再次交付（已合入防重放）";
      case ExternalReleaseRecordModels.DELIVERY_BLOCKED_CONFLICT -> "禁止再次交付（当前基线冲突）";
      case ExternalReleaseRecordModels.DELIVERY_BLOCKED_REAPPROVAL -> "禁止交付（需补齐证据或重新审批）";
      default -> "未放行（未核实）";
    };
  }

  private static String mapConfigReasonCode(String code) {
    return switch (safe(code)) {
      case ExternalReleaseSourceConfig.REASON_NOT_CONFIGURED ->
          ExternalReleaseRecordModels.REASON_NOT_CONFIGURED;
      case ExternalReleaseSourceConfig.REASON_SOURCE_CONFLICT ->
          ExternalReleaseRecordModels.REASON_SOURCE_CONFLICT;
      case ExternalReleaseSourceConfig.REASON_PERMISSION_DENIED ->
          ExternalReleaseRecordModels.REASON_PERMISSION_DENIED;
      case ExternalReleaseSourceConfig.REASON_INVALID_CONFIG ->
          ExternalReleaseRecordModels.REASON_INVALID_CONFIG;
      default -> ExternalReleaseRecordModels.REASON_OFFLINE_OR_UNREACHABLE;
    };
  }

  private static String formatShortRelated(List<RelatedCommit> commits) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < Math.min(commits.size(), 5); i++) {
      out.add(commits.get(i).shortSha());
    }
    return String.join("、", out) + (commits.size() > 5 ? " 等 " + commits.size() + " 笔" : "");
  }

  private static String nullDevice() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
        ? "NUL"
        : "/dev/null";
  }

  private static String shortSha(String s) {
    if (blank(s)) return "";
    String t = s.trim();
    return t.length() <= 12 ? t : t.substring(0, 12);
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  private static String safe(String s) {
    return s == null ? "" : s;
  }
}
