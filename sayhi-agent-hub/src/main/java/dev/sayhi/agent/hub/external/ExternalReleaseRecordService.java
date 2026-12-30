package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.EvidenceItem;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.PreflightReport;
import dev.sayhi.agent.hub.external.ExternalDeliveryPreflightModels.RelatedCommit;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.ApprovalInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.AssociationInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.CommitRemoteCheck;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.EvidenceBundle;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.LocalEvidence;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.LocalMergeInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.PullRequestInfo;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.ReleaseRecord;
import dev.sayhi.agent.hub.external.ExternalReleaseRecordModels.RemoteEvidence;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * SH-09 本机 Hub 只读发布记录服务。
 *
 * <p>严格边界：
 * <ul>
 *   <li>与工作台共用同一份结构化发布记录与同源中文报告（单一事实源）；</li>
 *   <li>覆盖直接推送主线与通过 PR 两条路线，明确区分审批、本地合入、远端实际进度与 PR 进展；</li>
 *   <li>用项目、工单、精确版本与目标校验来源四元组显式关联内部开发流程发布回执，禁止按分支名或标题自动认领；</li>
 *   <li>完整保留本地证据与远端证据差异，绝不凭本地合入或审批通过推断 GitHub 已收到；</li>
 *   <li>远端只允许在已有授权与登记目标范围内执行 HTTP GET 只读核查，缺权限绝不显示成功；</li>
 *   <li>严禁输出或保存令牌、本机私有路径或敏感参数；重复查看与刷新零副作用。</li>
 * </ul>
 */
@Service
public class ExternalReleaseRecordService {

  private static final String READ_ONLY_STATEMENT =
      "本发布记录严格只读：重复查看或刷新不会创建分支或 PR，不会触发推送、合并、发布或部署，也不会修改原内部回执、外部工单、审批或用量记录。";
  private static final String APPROVAL_INDEPENDENCE_NOTICE =
      "审批通过仅代表本人已确认外部补丁版本，并不代表已本地合入、已推送到目标分支或 PR 已合并。";

  private static final Pattern REPOSITORY_RE =
      Pattern.compile("^[a-zA-Z0-9][\\w-]*/[a-zA-Z0-9][\\w.-]*$");
  private static final Pattern SHA40_RE = Pattern.compile("^[a-f0-9]{40}$");
  private static final Pattern SHA64_RE = Pattern.compile("^[a-f0-9]{64}$");
  private static final Pattern REQUEST_ID_RE = Pattern.compile("^[a-z0-9][a-z0-9-]{0,79}$");
  private static final Pattern PR_URL_RE =
      Pattern.compile("^https://github\\.com/([a-zA-Z0-9][\\w-]*/[a-zA-Z0-9][\\w.-]*)/pull/([1-9]\\d*)$");
  private static final Pattern SAFE_BRANCH_RE =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$");
  private static final Pattern ABS_PATH_RE =
      Pattern.compile("(?i)(?:/(?:Users|home|private|var|tmp|root|etc|opt|Library)/[^\\s'\"`<>|;]+|[A-Z]:\\\\[^\\s'\"`<>|;]+)");
  private static final Pattern AUTH_URL_RE =
      Pattern.compile("(?i)https?://[^/\\s:@]+:[^/\\s@]+@");
  private static final Pattern SENSITIVE_QUERY_RE =
      Pattern.compile("(?i)([?&](?:token|access_token|auth|key|secret|signature|sig|credential|password)=)[^&\\s]+");

  private static final long GIT_TIMEOUT_SECONDS = 8L;
  private static final int MAX_GIT_BYTES = 2 * 1024 * 1024;
  private static final long MAX_RECEIPT_BYTES = 512 * 1024;
  private static final int MAX_INTERNAL_JOBS_SCAN = 200;
  private static final int MAX_COMMIT_REMOTE_CHECKS = 8;
  private static final Duration HTTP_CONNECT_TIMEOUT = Duration.ofSeconds(4);
  private static final Duration HTTP_REQUEST_TIMEOUT = Duration.ofSeconds(8);
  private static final DateTimeFormatter CN_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

  private final ExternalHubService hubService;
  private final ExternalDeliveryPreflightService preflightService;
  private final ExternalAutonomyService autonomyService;
  private final ProjectProperties projectProperties;
  private final ObjectMapper mapper;
  private final String configuredGitBin;
  private final String devProfilePath;
  private final boolean remoteCheckEnabled;
  private final String githubApiBase;
  private final String githubToken;
  private final HttpClient httpClient;

  @Autowired
  public ExternalReleaseRecordService(
      ExternalHubService hubService,
      ExternalDeliveryPreflightService preflightService,
      @Autowired(required = false) ExternalAutonomyService autonomyService,
      @Autowired(required = false) ProjectProperties projectProperties,
      ObjectMapper mapper,
      @Value("${sayhi.hub.preflight.git-bin:}") String configuredGitBin,
      @Value("${SAYHI_DEV_PROFILE:}") String devProfilePath,
      @Value("${sayhi.hub.release.remote-check-enabled:true}") boolean remoteCheckEnabled,
      @Value("${sayhi.hub.release.github-api-base:https://api.github.com}") String githubApiBase,
      @Value("${SAYHI_GITHUB_TOKEN:}") String githubToken) {
    this(
        hubService,
        preflightService,
        autonomyService,
        projectProperties,
        mapper,
        configuredGitBin,
        devProfilePath,
        remoteCheckEnabled,
        githubApiBase,
        githubToken,
        HttpClient.newBuilder()
            .connectTimeout(HTTP_CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());
  }

  ExternalReleaseRecordService(
      ExternalHubService hubService,
      ExternalDeliveryPreflightService preflightService,
      ExternalAutonomyService autonomyService,
      ProjectProperties projectProperties,
      ObjectMapper mapper,
      String configuredGitBin,
      String devProfilePath,
      boolean remoteCheckEnabled,
      String githubApiBase,
      String githubToken,
      HttpClient httpClient) {
    this.hubService = hubService;
    this.preflightService = preflightService;
    this.autonomyService = autonomyService;
    this.projectProperties = projectProperties;
    this.mapper = mapper;
    this.configuredGitBin = configuredGitBin == null ? "" : configuredGitBin.trim();
    this.devProfilePath = devProfilePath == null ? "" : devProfilePath.trim();
    this.remoteCheckEnabled = remoteCheckEnabled;
    this.githubApiBase = normalizeApiBase(githubApiBase);
    this.githubToken = githubToken == null ? "" : githubToken.trim();
    this.httpClient = httpClient;
  }

  /** 生成与工作台完全同源的只读发布记录（零副作用）。 */
  public ReleaseRecord releaseRecord(String projectId, String runId) {
    ExternalHubService.PreflightInput input = hubService.loadPreflightInput(projectId, runId);
    PreflightReport preflight = preflightService.preflight(projectId, runId);
    String checkedAt = Instant.now().toString();
    String projectName =
        blank(input.project().name()) ? input.project().projectId() : input.project().name();
    String runTitle = sanitize(text(input.manifest(), "title"), null);
    String shortRunId = shortSha(runId);

    String gitBin = resolveGitBin();
    Path repoRoot = resolveRepoRoot(input.projectJson());
    String targetBranch = preflight.targetBranch();
    String currentPatchSha = preflight.patchSha256();
    String baselineSha = preflight.baselineSha();

    List<String> warnings = new ArrayList<>();

    // 1) 登记目标仓库核对（仅限已登记项目与单一 GitHub origin，禁止越界）
    TargetRepoResolution repoRes = resolveRegisteredTargetRepo(projectId, input.projectJson(), repoRoot, gitBin);
    if (!blank(repoRes.warning())) {
      warnings.add(repoRes.warning());
    }
    String targetRepo = repoRes.repository();

    // 2) 独立审批状态（复用 SH-08 外部命名空间决策核验；严禁与内部审批或发布完成混淆）
    ApprovalInfo approval = deriveApproval(input, preflight, repoRoot);

    // 3) 本地合入状态与本地提交（复用 SH-08 隔离内容核验与实时主线提交；严禁凭此推断远端已收到）
    LocalMergeResolution localRes =
        deriveLocalMerge(input, preflight, repoRoot, gitBin, targetBranch);
    LocalMergeInfo localMerge = localRes.info();

    // 4) 四元组显式关联内部开发流程发布回执（项目、工单、精确版本、目标校验来源；绝不按分支名或标题自动认领）
    InternalLinkResolution linkRes =
        resolveInternalReceiptAssociation(
            projectId,
            runId,
            currentPatchSha,
            baselineSha,
            targetRepo,
            targetBranch,
            input,
            localMerge,
            repoRoot);
    AssociationInfo association = linkRes.association();
    InternalReceiptChain linkedReceipt = linkRes.receipt();

    // 5) 判定发布路线（直推主线 vs 通过 PR）与当前主本地提交
    String route;
    String localCommit = "";
    String localCommitShort = "";
    if (linkedReceipt != null && linkedReceipt.hasPrOrBranchRoute()) {
      route = ExternalReleaseRecordModels.ROUTE_PULL_REQUEST;
      localCommit = firstNonBlank(linkedReceipt.commit(), localMerge.localCommit());
      localCommitShort = shortSha(localCommit);
    } else if (linkRes.explicitDirectPr() != null) {
      route = ExternalReleaseRecordModels.ROUTE_PULL_REQUEST;
      localCommit = firstNonBlank(linkRes.explicitDirectPr().headCommit(), localMerge.localCommit());
      localCommitShort = shortSha(localCommit);
    } else if (!blank(targetBranch)) {
      route = ExternalReleaseRecordModels.ROUTE_DIRECT_PUSH;
      localCommit = localMerge.localCommit();
      localCommitShort = localMerge.localCommitShort();
    } else {
      route = ExternalReleaseRecordModels.ROUTE_UNKNOWN;
      localCommit = localMerge.localCommit();
      localCommitShort = localMerge.localCommitShort();
    }

    // 6) 本地远端跟踪引用（仅作本地缓存参考，绝不充当远端实时证明）
    String localTrackingSha =
        (repoRoot != null && !gitBin.isEmpty() && !blank(targetBranch) && isSafeBranchName(targetBranch))
            ? resolveLocalTrackingRef(gitBin, repoRoot, targetBranch)
            : "";
    String localTrackingNote =
        blank(localTrackingSha)
            ? "本地未检出 refs/remotes/origin/" + (blank(targetBranch) ? "main" : targetBranch)
            : "本地缓存引用 refs/remotes/origin/"
                + targetBranch
                + " 指向 "
                + shortSha(localTrackingSha)
                + "（仅为本地缓存，非远端实时证据）";

    // 7) 构造本地证据轨
    LocalEvidence localEvidence =
        buildLocalEvidence(
            checkedAt,
            preflight,
            approval,
            localMerge,
            association,
            linkedReceipt,
            localTrackingSha,
            localTrackingNote,
            repoRoot);

    // 8) 远端只读核查（严格门禁：已有授权 + 登记目标白名单 + HTTP GET 只读）
    RemoteCheckOutcome remoteOutcome =
        verifyRemoteReadOnly(
            checkedAt,
            route,
            repoRes,
            targetRepo,
            targetBranch,
            localMerge,
            association,
            linkedReceipt,
            linkRes.explicitDirectPr(),
            preflight,
            repoRoot);

    // 9) 综合计算远端发布进度（清楚区分未发布/未核实/无权限/过期/已推送/PR进行中/已合并/PR已关闭未合并/不一致）
    ProgressResolution progressRes =
        computeRemoteProgress(
            route,
            preflight,
            approval,
            localMerge,
            association,
            linkedReceipt,
            linkRes.explicitDirectPr(),
            remoteOutcome,
            repoRes);

    // 10) 显式汇总本地证据与远端证据的差异（完整保留差异，绝不用本地覆盖或推断远端）
    List<String> differences =
        buildEvidenceDifferences(
            route,
            approval,
            localMerge,
            association,
            linkedReceipt,
            localTrackingSha,
            remoteOutcome,
            progressRes,
            warnings);

    EvidenceBundle evidence =
        new EvidenceBundle(localEvidence, remoteOutcome.remoteEvidence(), List.copyOf(differences));

    String lastVerifiedAt = remoteOutcome.remoteEvidence().lastVerifiedAt();

    ReleaseRecord draft =
        new ReleaseRecord(
            checkedAt,
            lastVerifiedAt,
            projectId,
            projectName,
            runId,
            shortRunId,
            runTitle,
            route,
            routeLabel(route),
            targetRepo,
            targetBranch,
            localCommit,
            localCommitShort,
            approval,
            localMerge,
            progressRes.progress(),
            remoteProgressLabel(progressRes.progress()),
            progressRes.success(),
            remoteOutcome.pullRequest(),
            association,
            evidence,
            List.copyOf(warnings),
            true,
            READ_ONLY_STATEMENT,
            "");

    String reportText = sanitize(renderChineseReport(draft), repoRoot);
    return new ReleaseRecord(
        draft.checkedAt(),
        draft.lastVerifiedAt(),
        draft.projectId(),
        draft.projectName(),
        draft.runId(),
        draft.shortRunId(),
        draft.runTitle(),
        draft.route(),
        draft.routeLabel(),
        draft.targetRepo(),
        draft.targetBranch(),
        draft.localCommit(),
        draft.localCommitShort(),
        draft.approval(),
        draft.localMerge(),
        draft.remoteProgress(),
        draft.remoteProgressLabel(),
        draft.remoteSuccess(),
        draft.pullRequest(),
        draft.association(),
        draft.evidence(),
        draft.warnings(),
        draft.readOnlyGuaranteed(),
        draft.readOnlyStatement(),
        reportText);
  }

  // ---------- 1. 登记目标仓库核对 ----------

  private record TargetRepoResolution(
      String repository, boolean targetAuthorized, String unauthorizedReason, String warning) {}

  private TargetRepoResolution resolveRegisteredTargetRepo(
      String projectId, JsonNode projectJson, Path repoRoot, String gitBin) {
    String declaredRepo =
        firstNonBlank(
            text(projectJson, "repository"),
            text(projectJson, "githubRepository"),
            text(projectJson, "githubRepo"),
            text(projectJson, "remoteRepo"));
    String profileRepo = readDevProfileRepositoryIfSameProject(projectId);
    String originRepo =
        (repoRoot != null && !gitBin.isEmpty()) ? resolveOriginGithubRepo(gitBin, repoRoot) : "";

    if (!blank(declaredRepo) && !REPOSITORY_RE.matcher(declaredRepo).matches()) {
      return new TargetRepoResolution(
          "",
          false,
          "项目登记的远端仓库标识格式非法，拒绝发起远端核查",
          "项目登记配置中的 repository 字段格式不合法，已跳过远端只读核查。");
    }
    if (!blank(profileRepo) && !blank(declaredRepo) && !profileRepo.equalsIgnoreCase(declaredRepo)) {
      return new TargetRepoResolution(
          declaredRepo,
          false,
          "本机开发配置仓库与项目登记仓库不一致，已阻断远端核查以防跨目标混用",
          "检测到 SAYHI_DEV_PROFILE 与项目登记仓库不一致，已停止远端核查。");
    }

    String registered = firstNonBlank(declaredRepo, profileRepo);
    if (!blank(registered) && !blank(originRepo) && !registered.equalsIgnoreCase(originRepo)) {
      return new TargetRepoResolution(
          registered,
          false,
          "本地仓库 origin 指向与登记目标仓库不一致，禁止越界远端核查",
          "本地 Git origin 与登记仓库不一致，未执行远端查询。");
    }

    String effective = firstNonBlank(registered, originRepo);
    if (blank(effective)) {
      return new TargetRepoResolution(
          "",
          false,
          "当前项目未登记单一 GitHub 目标仓库（origin 缺失或非 GitHub 仓库），无法进行远端只读核查",
          "");
    }
    if (!REPOSITORY_RE.matcher(effective).matches()) {
      return new TargetRepoResolution(
          "",
          false,
          "解析出的远端仓库标识不符合 owner/repo 白名单规范",
          "");
    }
    return new TargetRepoResolution(effective, true, "", "");
  }

  private String readDevProfileRepositoryIfSameProject(String projectId) {
    if (blank(devProfilePath)
        || projectProperties == null
        || !projectId.equals(projectProperties.projectId())) {
      return "";
    }
    try {
      Path p = Paths.get(devProfilePath);
      if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.size(p) > MAX_RECEIPT_BYTES) {
        return "";
      }
      JsonNode node = mapper.readTree(Files.readAllBytes(p));
      String repo = text(node, "repository").trim();
      return REPOSITORY_RE.matcher(repo).matches() ? repo : "";
    } catch (Exception ignored) {
      return "";
    }
  }

  private String resolveOriginGithubRepo(String gitBin, Path repoRoot) {
    GitResult fetchUrls = runGit(gitBin, repoRoot, "remote", "get-url", "--all", "origin");
    GitResult pushUrls = runGit(gitBin, repoRoot, "remote", "get-url", "--push", "--all", "origin");
    if (!fetchUrls.ok() || fetchUrls.stdout().isBlank()) {
      return "";
    }
    Set<String> repos = new LinkedHashSet<>();
    for (String line : splitLines(fetchUrls.stdout())) {
      String parsed = parseGithubOwnerRepo(line.trim());
      if (blank(parsed)) {
        return "";
      }
      repos.add(parsed);
    }
    if (pushUrls.ok() && !pushUrls.stdout().isBlank()) {
      for (String line : splitLines(pushUrls.stdout())) {
        String parsed = parseGithubOwnerRepo(line.trim());
        if (blank(parsed)) {
          return "";
        }
        repos.add(parsed);
      }
    }
    return repos.size() == 1 ? repos.iterator().next() : "";
  }

  static String parseGithubOwnerRepo(String rawUrl) {
    if (blank(rawUrl)) return "";
    String s = rawUrl.trim();
    String tail = "";
    if (s.startsWith("git@github.com:")) {
      tail = s.substring("git@github.com:".length());
    } else if (s.startsWith("https://github.com/")) {
      tail = s.substring("https://github.com/".length());
    } else if (s.startsWith("ssh://git@github.com/")) {
      tail = s.substring("ssh://git@github.com/".length());
    } else {
      return "";
    }
    if (tail.endsWith(".git")) {
      tail = tail.substring(0, tail.length() - 4);
    }
    if (tail.endsWith("/")) {
      tail = tail.substring(0, tail.length() - 1);
    }
    return REPOSITORY_RE.matcher(tail).matches() ? tail : "";
  }

  // ---------- 2. 审批状态（与发布严格解耦） ----------

  private ApprovalInfo deriveApproval(
      ExternalHubService.PreflightInput input, PreflightReport preflight, Path repoRoot) {
    EvidenceItem decItem = findEvidence(preflight.evidences(), "humanDecision");
    EvidenceItem revItem = findEvidence(preflight.evidences(), "independentReview");
    String patchSha = preflight.patchSha256();
    String reviewSha = preflight.reviewSha256();

    String decidedAt = "";
    String decisionId = preflight.decisionId();
    if (!blank(decisionId) && input.decisions() != null) {
      for (ExternalHubModels.DecisionView d : input.decisions()) {
        if (decisionId.equals(d.decisionId())) {
          decidedAt = d.createdAt();
          break;
        }
      }
    }

    if (decItem == null) {
      return new ApprovalInfo(
          ExternalReleaseRecordModels.APPROVAL_NONE,
          approvalStatusLabel(ExternalReleaseRecordModels.APPROVAL_NONE),
          "",
          "",
          patchSha,
          reviewSha,
          "未查到外部工单审批记录。",
          APPROVAL_INDEPENDENCE_NOTICE);
    }

    String status;
    switch (decItem.status()) {
      case ExternalDeliveryPreflightModels.EVIDENCE_PASS ->
          status = ExternalReleaseRecordModels.APPROVAL_APPROVED;
      case ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH ->
          status = ExternalReleaseRecordModels.APPROVAL_STALE;
      case ExternalDeliveryPreflightModels.EVIDENCE_FAILED ->
          status = ExternalReleaseRecordModels.APPROVAL_REJECTED;
      case ExternalDeliveryPreflightModels.EVIDENCE_INVALID ->
          status = ExternalReleaseRecordModels.APPROVAL_INVALID;
      default -> {
        boolean gateReady = input.gate() != null && input.gate().ready();
        boolean reviewReady =
            revItem != null
                && ExternalDeliveryPreflightModels.EVIDENCE_PASS.equals(revItem.status());
        status =
            (gateReady || reviewReady || !blank(patchSha))
                ? ExternalReleaseRecordModels.APPROVAL_PENDING
                : ExternalReleaseRecordModels.APPROVAL_NONE;
      }
    }

    return new ApprovalInfo(
        status,
        approvalStatusLabel(status),
        decisionId,
        decidedAt,
        patchSha,
        reviewSha,
        sanitize(decItem.detail(), repoRoot),
        APPROVAL_INDEPENDENCE_NOTICE);
  }

  // ---------- 3. 本地合入状态（复用 SH-08 实时主线内容比对） ----------

  private record LocalMergeResolution(LocalMergeInfo info) {}

  private LocalMergeResolution deriveLocalMerge(
      ExternalHubService.PreflightInput input,
      PreflightReport preflight,
      Path repoRoot,
      String gitBin,
      String targetBranch) {
    String currentMainSha = preflight.currentMainSha();
    String baselineSha = preflight.baselineSha();
    List<RelatedCommit> related =
        preflight.relatedCommits() == null ? List.of() : preflight.relatedCommits();

    // 仅在 SH-08 隔离比对真实证实主线已包含补丁全部变更时，判定为已本地合入
    if (ExternalDeliveryPreflightModels.CONTENT_INCLUDED.equals(preflight.contentVerdict())) {
      RelatedCommit primary = pickPrimaryCommit(related);
      String localCommit = primary != null ? primary.sha() : currentMainSha;
      String localCommitShort = primary != null ? primary.shortSha() : shortSha(localCommit);
      String localCommitSubject = primary != null ? primary.subject() : "";
      String localCommitAt = primary != null ? primary.committedAt() : "";
      String detail =
          related.isEmpty()
              ? "SH-08 隔离内容比对证实当前本地目标分支 "
                  + targetBranch
                  + " 已包含本补丁内容（主线 "
                  + shortSha(currentMainSha)
                  + "）。"
              : "SH-08 隔离内容比对证实本地目标分支 "
                  + targetBranch
                  + " 已合入本补丁全部变更，对应本地提交："
                  + formatShortCommits(related)
                  + "（仅代表本地主线证据，不代表远端已收到）。";
      return new LocalMergeResolution(
          new LocalMergeInfo(
              ExternalReleaseRecordModels.LOCAL_MERGED,
              localMergeStatusLabel(ExternalReleaseRecordModels.LOCAL_MERGED),
              targetBranch,
              currentMainSha,
              baselineSha,
              localCommit,
              localCommitShort,
              localCommitSubject,
              localCommitAt,
              related,
              preflight.verdict(),
              preflight.verdictLabel(),
              detail));
    }

    // 检查是否存在显式记录的本地合入提交（必须经本地 Git 核实确实在 refs/heads/<targetBranch> 历史中）
    String explicitCommit =
        firstNonBlank(
            text(input.manifest(), "mergeCommit"),
            text(input.manifest().path("release"), "localCommit"),
            text(input.manifest().path("releaseLink"), "localCommit"));
    if (SHA40_RE.matcher(explicitCommit).matches()
        && repoRoot != null
        && !gitBin.isEmpty()
        && !blank(currentMainSha)
        && isCommitAncestor(gitBin, repoRoot, explicitCommit, currentMainSha)) {
      String detail =
          "本地目标分支 "
              + targetBranch
              + " 包含记录提交 "
              + shortSha(explicitCommit)
              + "，但 SH-08 内容比对当前结论为「"
              + preflight.contentVerdictLabel()
              + "」，请核对是否为旧版本提交或仍有差异未合入。";
      return new LocalMergeResolution(
          new LocalMergeInfo(
              ExternalReleaseRecordModels.LOCAL_NOT_MERGED,
              localMergeStatusLabel(ExternalReleaseRecordModels.LOCAL_NOT_MERGED),
              targetBranch,
              currentMainSha,
              baselineSha,
              explicitCommit,
              shortSha(explicitCommit),
              "",
              "",
              related,
              preflight.verdict(),
              preflight.verdictLabel(),
              detail));
    }

    if (ExternalDeliveryPreflightModels.CONTENT_UNCHECKED.equals(preflight.contentVerdict())) {
      String detail =
          "因补丁缺失、仓库不可读或基线无法核验，尚无法确认本地目标分支是否已合入（预检结论："
              + preflight.verdictLabel()
              + "）。";
      return new LocalMergeResolution(
          new LocalMergeInfo(
              ExternalReleaseRecordModels.LOCAL_UNKNOWN,
              localMergeStatusLabel(ExternalReleaseRecordModels.LOCAL_UNKNOWN),
              targetBranch,
              currentMainSha,
              baselineSha,
              "",
              "",
              "",
              "",
              related,
              preflight.verdict(),
              preflight.verdictLabel(),
              detail));
    }

    String detail =
        "SH-08 实时主线核对显示本地目标分支 "
            + (blank(targetBranch) ? "main" : targetBranch)
            + " 尚未包含本补丁全部变更（隔离比对："
            + preflight.contentVerdictLabel()
            + "）。";
    return new LocalMergeResolution(
        new LocalMergeInfo(
            ExternalReleaseRecordModels.LOCAL_NOT_MERGED,
            localMergeStatusLabel(ExternalReleaseRecordModels.LOCAL_NOT_MERGED),
            targetBranch,
            currentMainSha,
            baselineSha,
            "",
            "",
            "",
            "",
            related,
            preflight.verdict(),
            preflight.verdictLabel(),
            detail));
  }

  private static RelatedCommit pickPrimaryCommit(List<RelatedCommit> related) {
    if (related == null || related.isEmpty()) return null;
    // git log 输出默认最新提交在前，取首个作为主本地提交
    return related.get(0);
  }

  // ---------- 4. 四元组显式关联内部开发流程发布回执 ----------

  private record InternalReceiptChain(
      String requestId,
      String internalRunId,
      String boundExternalRunId,
      String projectKey,
      String baseSha,
      String targetBranch,
      String repository,
      String headBranch,
      String commit,
      String buildId,
      String publishId,
      Integer prNumber,
      String prUrl,
      boolean hasBuild,
      boolean hasPushIntent,
      boolean hasPushed,
      boolean hasPr,
      String syncStatus,
      String syncCheckedAt,
      String syncMergeCommit,
      String syncMergedAt,
      String boundPatchSha256,
      String receiptRef,
      boolean chainValid,
      String chainProblem) {
    boolean hasPrOrBranchRoute() {
      return hasPr || hasPushed || hasPushIntent;
    }
  }

  private record ExplicitDirectPr(
      String targetRepo,
      String targetBranch,
      String headBranch,
      String headCommit,
      int prNumber,
      String prUrl,
      String source,
      String boundPatchSha256) {}

  private record InternalLinkResolution(
      AssociationInfo association,
      InternalReceiptChain receipt,
      ExplicitDirectPr explicitDirectPr) {}

  private InternalLinkResolution resolveInternalReceiptAssociation(
      String projectId,
      String runId,
      String currentPatchSha,
      String baselineSha,
      String registeredRepo,
      String targetBranch,
      ExternalHubService.PreflightInput input,
      LocalMergeInfo localMerge,
      Path repoRoot) {
    String targetSource =
        (blank(registeredRepo) ? "未登记仓库" : registeredRepo)
            + " @ "
            + (blank(targetBranch) ? "未声明分支" : targetBranch);

    // A) 读取外部工单自身显式声明的发布关联（manifest 字段或 runDir 下受控 JSON 文件）
    JsonNode explicitLinkDoc = readExplicitExternalLink(input);
    if (explicitLinkDoc != null) {
      return evaluateExplicitLinkDoc(
          explicitLinkDoc,
          projectId,
          runId,
          currentPatchSha,
          baselineSha,
          registeredRepo,
          targetBranch,
          targetSource,
          input,
          localMerge,
          repoRoot);
    }

    // B) 仅在同一项目下只读扫描本机内部开发流程目录，寻找显式绑定了本项目 + 本工单号的发布回执
    Path devRoot = resolveInternalDevRoot(projectId);
    if (devRoot != null) {
      List<InternalReceiptChain> explicitMatches =
          scanInternalReceiptsExplicitlyBinding(devRoot, projectId, runId);
      if (explicitMatches.size() > 1) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                "",
                "",
                "",
                true,
                true,
                false,
                false,
                "发现多份内部开发发布回执同时指向本工单，无法唯一确认归属，已拒绝自动认领。"),
            null,
            null);
      }
      if (explicitMatches.size() == 1) {
        return validateInternalChainAgainstTicket(
            explicitMatches.get(0),
            projectId,
            runId,
            currentPatchSha,
            baselineSha,
            registeredRepo,
            targetBranch,
            targetSource,
            input,
            localMerge,
            repoRoot);
      }
    }

    // C) 无显式关联依据：绝不按分支名或标题自动认领
    return new InternalLinkResolution(
        new AssociationInfo(
            ExternalReleaseRecordModels.ASSOC_UNLINKED,
            assocStatusLabel(ExternalReleaseRecordModels.ASSOC_UNLINKED),
            projectId,
            runId,
            currentPatchSha,
            targetSource,
            "",
            "",
            "",
            false,
            false,
            false,
            false,
            "未发现与本项目、工单、精确版本及登记目标显式绑定的内部开发发布回执（系统禁止按分支名或标题自动认领）。"),
        null,
        null);
  }

  private JsonNode readExplicitExternalLink(ExternalHubService.PreflightInput input) {
    for (String field : List.of("releaseLink", "publishReceipt", "developmentLink", "release")) {
      JsonNode embedded = input.manifest().path(field);
      if (embedded.isObject() && !embedded.isEmpty()) {
        return embedded;
      }
    }
    Path runDir = input.runDir();
    if (runDir == null) return null;
    for (String name : List.of("release-link.json", "publish-link.json", "release-receipt.json")) {
      JsonNode doc = readSafeJsonFile(runDir, name);
      if (doc != null && doc.isObject() && !doc.isEmpty()) {
        return doc;
      }
    }
    return null;
  }

  private InternalLinkResolution evaluateExplicitLinkDoc(
      JsonNode doc,
      String projectId,
      String runId,
      String currentPatchSha,
      String baselineSha,
      String registeredRepo,
      String targetBranch,
      String targetSource,
      ExternalHubService.PreflightInput input,
      LocalMergeInfo localMerge,
      Path repoRoot) {
    String linkProject = firstNonBlank(text(doc, "projectId"), text(doc, "externalProjectId"));
    String linkRun = firstNonBlank(text(doc, "runId"), text(doc, "externalRunId"), text(doc, "ticketId"));
    String linkPatch = firstNonBlank(text(doc, "patchSha256"), text(doc, "exactVersion"), text(doc, "version"));
    String linkRepo = firstNonBlank(text(doc, "targetRepo"), text(doc, "repository"));
    String linkBranch = firstNonBlank(text(doc, "targetBranch"), text(doc, "baseBranch"), text(doc, "base"));
    String internalReqId = firstNonBlank(text(doc, "developmentRequestId"), text(doc, "internalRequestId"), text(doc, "requestId"));
    String internalRunId = firstNonBlank(text(doc, "internalRunId"), text(doc, "developmentRunId"));

    boolean projectOk = !blank(linkProject) && projectId.equals(linkProject);
    boolean ticketOk = !blank(linkRun) && runId.equals(linkRun);
    if (!projectOk || !ticketOk) {
      return new InternalLinkResolution(
          new AssociationInfo(
              ExternalReleaseRecordModels.ASSOC_REJECTED,
              assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              sanitize(internalReqId, repoRoot),
              sanitize(internalRunId, repoRoot),
              "",
              projectOk,
              ticketOk,
              false,
              false,
              !projectOk
                  ? "显式发布关联记录的项目标识与当前工单不一致，严禁跨项目混用。"
                  : "显式发布关联记录的工单编号与当前工单不一致，严禁跨工单混用。"),
          null,
          null);
    }

    // 若关联到内部开发流程作业，加载并严格核验内部回执链
    if (!blank(internalReqId)) {
      if (!REQUEST_ID_RE.matcher(internalReqId).matches()) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                "",
                "",
                "",
                true,
                true,
                false,
                false,
                "显式关联的内部开发作业编号格式非法，已拒绝关联。"),
            null,
            null);
      }
      Path devRoot = resolveInternalDevRoot(projectId);
      if (devRoot == null) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                internalReqId,
                sanitize(internalRunId, repoRoot),
                "development:" + internalReqId,
                true,
                true,
                false,
                false,
                "当前本机 Hub 未配置与本项目匹配的内部开发回执目录，无法核验内部发布回执。"),
            null,
            null);
      }
      if (!blank(linkRepo)
          && (blank(registeredRepo) || !registeredRepo.equalsIgnoreCase(linkRepo))) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                internalReqId,
                sanitize(internalRunId, repoRoot),
                "development:" + internalReqId,
                true,
                true,
                false,
                false,
                "显式关联声明的目标仓库超出本项目已登记范围，已拒绝关联。"),
            null,
            null);
      }
      if (!blank(linkBranch)
          && (blank(targetBranch) || !targetBranch.equals(linkBranch))) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                internalReqId,
                sanitize(internalRunId, repoRoot),
                "development:" + internalReqId,
                true,
                true,
                false,
                false,
                "显式关联声明的目标分支与当前工单目标分支不一致，已拒绝关联。"),
            null,
            null);
      }
      InternalReceiptChain chain = readInternalReceiptChain(devRoot, internalReqId, linkPatch);
      if (chain == null) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                internalReqId,
                sanitize(internalRunId, repoRoot),
                "development:" + internalReqId,
                true,
                true,
                false,
                false,
                "未在本机内部开发目录找到作业 " + internalReqId + " 的有效回执文件。"),
            null,
            null);
      }
      if (!blank(internalRunId) && !blank(chain.internalRunId()) && !internalRunId.equals(chain.internalRunId())) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                internalReqId,
                chain.internalRunId(),
                chain.receiptRef(),
                true,
                false,
                false,
                false,
                "内部发布回执的运行编号与显式关联声明不一致，已拒绝关联。"),
            null,
            null);
      }
      return validateInternalChainAgainstTicket(
          chain,
          projectId,
          runId,
          currentPatchSha,
          baselineSha,
          registeredRepo,
          targetBranch,
          targetSource,
          input,
          localMerge,
          repoRoot);
    }

    // 否则为外部显式登记的 PR 目标校验记录（仍须通过精确版本与登记目标白名单核验）
    boolean targetRepoOk =
        !blank(registeredRepo) && !blank(linkRepo) && registeredRepo.equalsIgnoreCase(linkRepo);
    boolean targetBranchOk = !blank(targetBranch) && !blank(linkBranch) && targetBranch.equals(linkBranch);
    boolean targetOk = targetRepoOk && targetBranchOk;

    VersionCheck verCheck = checkExactVersionMatch(linkPatch, currentPatchSha, input);
    if (!targetOk) {
      return new InternalLinkResolution(
          new AssociationInfo(
              ExternalReleaseRecordModels.ASSOC_REJECTED,
              assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              "",
              "",
              "external:release-link",
              true,
              true,
              verCheck.currentMatch(),
              false,
              "显式发布记录的目标仓库或目标分支超出本项目已登记范围，已拒绝关联。"),
          null,
          null);
    }
    if (!verCheck.currentMatch()) {
      String st =
          verCheck.historicalRevisionMatch()
              ? ExternalReleaseRecordModels.ASSOC_STALE
              : ExternalReleaseRecordModels.ASSOC_REJECTED;
      return new InternalLinkResolution(
          new AssociationInfo(
              st,
              assocStatusLabel(st),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              "",
              "",
              "external:release-link",
              true,
              true,
              false,
              true,
              verCheck.reason()),
          null,
          null);
    }

    int prNo = doc.path("prNumber").asInt(doc.path("number").asInt(0));
    String headBranch = text(doc, "headBranch").trim();
    String headCommit = firstNonBlank(text(doc, "headCommit"), text(doc, "commit"), text(doc, "localCommit")).toLowerCase(Locale.ROOT);
    if (prNo > 0 && isSafeBranchName(headBranch) && SHA40_RE.matcher(headCommit).matches()) {
      String canonicalUrl = "https://github.com/" + registeredRepo + "/pull/" + prNo;
      String declaredUrl = text(doc, "prUrl").trim();
      if (!blank(declaredUrl) && !canonicalUrl.equals(declaredUrl)) {
        return new InternalLinkResolution(
            new AssociationInfo(
                ExternalReleaseRecordModels.ASSOC_REJECTED,
                assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
                projectId,
                runId,
                currentPatchSha,
                targetSource,
                "",
                "",
                "external:release-link",
                true,
                true,
                true,
                false,
                "显式关联的 PR 链接与登记目标仓库或编号不一致，已拒绝采信。"),
            null,
            null);
      }
      return new InternalLinkResolution(
          new AssociationInfo(
              ExternalReleaseRecordModels.ASSOC_LINKED,
              assocStatusLabel(ExternalReleaseRecordModels.ASSOC_LINKED),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              "",
              "",
              "external:release-link",
              true,
              true,
              true,
              true,
              "已通过项目、工单、精确版本与登记目标四元组校验，显式关联 PR #" + prNo + "。"),
          null,
          new ExplicitDirectPr(
              registeredRepo,
              targetBranch,
              headBranch,
              headCommit,
              prNo,
              canonicalUrl,
              "外部工单显式发布关联",
              linkPatch));
    }

    return new InternalLinkResolution(
        new AssociationInfo(
            ExternalReleaseRecordModels.ASSOC_UNLINKED,
            assocStatusLabel(ExternalReleaseRecordModels.ASSOC_UNLINKED),
            projectId,
            runId,
            currentPatchSha,
            targetSource,
            "",
            "",
            "external:release-link",
            true,
            true,
            true,
            true,
            "显式关联记录未指定内部开发作业编号或完整 PR 绑定要素，按直推主线核查。"),
        null,
        null);
  }

  private InternalLinkResolution validateInternalChainAgainstTicket(
      InternalReceiptChain chain,
      String projectId,
      String runId,
      String currentPatchSha,
      String baselineSha,
      String registeredRepo,
      String targetBranch,
      String targetSource,
      ExternalHubService.PreflightInput input,
      LocalMergeInfo localMerge,
      Path repoRoot) {
    // 1) 项目匹配：严禁跨项目混用
    String chainProject = extractProjectFromKey(chain.projectKey());
    boolean projectOk = !blank(chainProject) && projectId.equals(chainProject);
    if (!projectOk) {
      return new InternalLinkResolution(
          new AssociationInfo(
              ExternalReleaseRecordModels.ASSOC_REJECTED,
              assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              chain.requestId(),
              chain.internalRunId(),
              chain.receiptRef(),
              false,
              true,
              false,
              false,
              "内部发布回执所属项目（"
                  + (blank(chainProject) ? "未知" : sanitize(chainProject, repoRoot))
                  + "）与当前外部工单项目（"
                  + projectId
                  + "）不一致，已拒绝关联。"),
          null,
          null);
    }

    // 1.5) 若内部回执显式绑定了外部工单号，必须与当前工单号一致（严禁跨工单混用）
    if (!blank(chain.boundExternalRunId()) && !runId.equals(chain.boundExternalRunId())) {
      return new InternalLinkResolution(
          new AssociationInfo(
              ExternalReleaseRecordModels.ASSOC_REJECTED,
              assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              chain.requestId(),
              chain.internalRunId(),
              chain.receiptRef(),
              true,
              false,
              false,
              false,
              "内部发布回执绑定的外部工单编号与当前工单不一致，严禁跨工单混用。"),
          null,
          null);
    }

    // 2) 目标校验来源与回执链完整性校验
    boolean branchOk = !blank(targetBranch) && targetBranch.equals(chain.targetBranch());
    boolean repoOk =
        (!chain.hasPrOrBranchRoute() && blank(chain.repository()))
            || (!blank(chain.repository())
                && !blank(registeredRepo)
                && registeredRepo.equalsIgnoreCase(chain.repository()));
    boolean targetSourceOk = branchOk && repoOk && chain.chainValid();
    if (!targetSourceOk) {
      String reason;
      if (!chain.chainValid()) {
        reason = "内部开发发布回执链校验未通过：" + sanitize(chain.chainProblem(), repoRoot);
      } else if (!repoOk) {
        reason =
            "内部发布回执的目标仓库（"
                + sanitize(chain.repository(), repoRoot)
                + "）不在本项目登记目标范围内，已拒绝关联。";
      } else {
        reason =
            "内部发布回执的目标分支（"
                + sanitize(chain.targetBranch(), repoRoot)
                + "）与当前外部工单目标分支（"
                + targetBranch
                + "）不一致。";
      }
      return new InternalLinkResolution(
          new AssociationInfo(
              ExternalReleaseRecordModels.ASSOC_REJECTED,
              assocStatusLabel(ExternalReleaseRecordModels.ASSOC_REJECTED),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              chain.requestId(),
              chain.internalRunId(),
              chain.receiptRef(),
              true,
              true,
              false,
              false,
              reason),
          null,
          null);
    }

    // 3) 精确版本校验（必须严格匹配当前最终补丁 SHA-256，禁止按基线或提交兜底绕过）
    VersionCheck verCheck =
        checkExactVersionMatch(
            chain.boundPatchSha256(),
            currentPatchSha,
            input);
    if (!verCheck.currentMatch()) {
      String status =
          verCheck.historicalRevisionMatch()
              ? ExternalReleaseRecordModels.ASSOC_STALE
              : ExternalReleaseRecordModels.ASSOC_REJECTED;
      return new InternalLinkResolution(
          new AssociationInfo(
              status,
              assocStatusLabel(status),
              projectId,
              runId,
              currentPatchSha,
              targetSource,
              chain.requestId(),
              chain.internalRunId(),
              chain.receiptRef(),
              true,
              true,
              false,
              true,
              verCheck.reason()),
          verCheck.historicalRevisionMatch() ? chain : null,
          null);
    }

    return new InternalLinkResolution(
        new AssociationInfo(
            ExternalReleaseRecordModels.ASSOC_LINKED,
            assocStatusLabel(ExternalReleaseRecordModels.ASSOC_LINKED),
            projectId,
            runId,
            currentPatchSha,
            targetSource,
            chain.requestId(),
            chain.internalRunId(),
            chain.receiptRef(),
            true,
            true,
            true,
            true,
            "已通过项目、工单、精确版本与目标校验来源四元组核验，显式关联内部开发回执 " + chain.receiptRef() + "。"),
        chain,
        null);
  }

  private record VersionCheck(boolean currentMatch, boolean historicalRevisionMatch, String reason) {}

  private VersionCheck checkExactVersionMatch(
      String receiptPatchSha,
      String currentPatchSha,
      ExternalHubService.PreflightInput input) {
    if (blank(receiptPatchSha)) {
      return new VersionCheck(
          false,
          false,
          "发布回执缺少精确补丁版本摘要（patchSha256），无法完成四元组精确版本核验，已拒绝关联。");
    }
    String normalizedReceipt = receiptPatchSha.trim().toLowerCase(Locale.ROOT);
    if (!SHA64_RE.matcher(normalizedReceipt).matches()) {
      return new VersionCheck(false, false, "发布回执声明的精确版本摘要格式非法，已拒绝关联。");
    }
    String normalizedCurrent = currentPatchSha == null ? "" : currentPatchSha.trim().toLowerCase(Locale.ROOT);
    if (!SHA64_RE.matcher(normalizedCurrent).matches()) {
      return new VersionCheck(
          false,
          false,
          "当前工单缺少有效的最终补丁摘要，无法核验发布回执是否对应当前精确版本，已拒绝关联。");
    }
    if (normalizedReceipt.equals(normalizedCurrent)) {
      return new VersionCheck(true, false, "");
    }
    if (isHistoricalRevisionPatch(input, normalizedReceipt)) {
      return new VersionCheck(
          false,
          true,
          "关联的发布回执绑定的是本工单历史补丁版本（"
              + shortSha(normalizedReceipt)
              + "），当前最终补丁已更新为 "
              + shortSha(normalizedCurrent)
              + "，该发布记录已过期。");
    }
    return new VersionCheck(
        false,
        false,
        "发布回执绑定的精确补丁摘要（"
            + shortSha(normalizedReceipt)
            + "）与当前工单补丁（"
            + shortSha(normalizedCurrent)
            + "）不一致，已拒绝关联。");
  }

  private static boolean isHistoricalRevisionPatch(
      ExternalHubService.PreflightInput input, String patchSha) {
    if (input == null || input.revisions() == null || blank(patchSha)) return false;
    for (ExternalHubModels.RevisionRecord rev : input.revisions()) {
      if (rev != null && patchSha.equalsIgnoreCase(rev.patchSha256())) {
        return true;
      }
    }
    return false;
  }

  private Path resolveInternalDevRoot(String projectId) {
    if (projectProperties == null || projectProperties.dataDir() == null) {
      return null;
    }
    if (blank(projectProperties.projectId()) || !projectProperties.projectId().equals(projectId)) {
      return null;
    }
    try {
      Path dataDir = projectProperties.dataDir().toRealPath();
      Path devDir = dataDir.resolve("development");
      if (!Files.isDirectory(devDir, LinkOption.NOFOLLOW_LINKS)) {
        return null;
      }
      Path realDev = devDir.toRealPath();
      return realDev.startsWith(dataDir) ? realDev : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private List<InternalReceiptChain> scanInternalReceiptsExplicitlyBinding(
      Path devRoot, String projectId, String runId) {
    List<InternalReceiptChain> matches = new ArrayList<>();
    int scanned = 0;
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(devRoot)) {
      for (Path entry : ds) {
        if (scanned >= MAX_INTERNAL_JOBS_SCAN) break;
        scanned += 1;
        String reqId = entry.getFileName().toString();
        if (!REQUEST_ID_RE.matcher(reqId).matches()
            || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        JsonNode job = readSafeJsonFile(entry, "job.json");
        if (job == null || !job.isObject()) {
          continue;
        }
        JsonNode extLink = readSafeJsonFile(entry, "external-link.json");

        String boundExtRun =
            firstNonBlank(
                text(extLink, "externalRunId"),
                text(extLink, "runId"),
                text(extLink, "ticketId"),
                text(job, "externalRunId"),
                text(job, "externalTicketId"),
                text(job.path("binding"), "externalRunId"));
        if (!runId.equals(boundExtRun)) {
          continue;
        }
        String boundExtProject =
            firstNonBlank(
                text(extLink, "externalProjectId"),
                text(extLink, "projectId"),
                text(job, "externalProjectId"),
                extractProjectFromKey(text(job.path("connection"), "projectKey")));
        if (blank(boundExtProject) || !projectId.equals(boundExtProject)) {
          continue;
        }
        String boundPatch =
            firstNonBlank(
                text(extLink, "patchSha256"),
                text(extLink, "exactVersion"),
                text(job, "externalPatchSha256"),
                text(job.path("binding"), "patchSha256"));
        InternalReceiptChain chain = readInternalReceiptChain(devRoot, reqId, boundPatch);
        if (chain != null) {
          matches.add(chain);
        }
      }
    } catch (IOException ignored) {
      return List.of();
    }
    return matches;
  }

  private InternalReceiptChain readInternalReceiptChain(
      Path devRoot, String requestId, String externalDeclaredPatch) {
    if (!REQUEST_ID_RE.matcher(requestId).matches()) {
      return null;
    }
    Path jobDir;
    try {
      Path raw = devRoot.resolve(requestId);
      if (!Files.isDirectory(raw, LinkOption.NOFOLLOW_LINKS)) return null;
      jobDir = raw.toRealPath();
      if (!jobDir.startsWith(devRoot)) return null;
    } catch (Exception ignored) {
      return null;
    }

    JsonNode job = readSafeJsonFile(jobDir, "job.json");
    if (job == null || !job.isObject()) {
      return null;
    }
    String jobReq = text(job.path("plan"), "requestId");
    String baseSha = text(job, "base").trim().toLowerCase(Locale.ROOT);
    String targetBranch = text(job, "target").trim();
    String projectKey = text(job.path("connection"), "projectKey").trim();
    JsonNode accepted = readSafeJsonFile(jobDir, "accepted.json");
    String internalRunId = text(accepted, "runId").trim();
    JsonNode build = readSafeJsonFile(jobDir, "build.json");
    JsonNode pushIntent = readSafeJsonFile(jobDir, "push-intent.json");
    JsonNode pushed = readSafeJsonFile(jobDir, "pushed.json");
    JsonNode pr = readSafeJsonFile(jobDir, "pr.json");
    JsonNode prSync = readSafeJsonFile(jobDir, "pr-sync.json");
    JsonNode extLink = readSafeJsonFile(jobDir, "external-link.json");

    String boundExternalRunId =
        firstNonBlank(
            text(extLink, "externalRunId"),
            text(extLink, "runId"),
            text(extLink, "ticketId"),
            text(job, "externalRunId"),
            text(job, "externalTicketId"),
            text(job.path("binding"), "externalRunId"));

    boolean chainValid = true;
    String chainProblem = "";
    String jobSha = compactJsonSha256(job);
    if (!requestId.equals(jobReq)) {
      chainValid = false;
      chainProblem = "job.json 中的 requestId 与目录编号不一致";
    }
    if (chainValid && accepted != null && !blank(text(accepted, "jobSha"))) {
      if (!text(accepted, "jobSha").equals(jobSha)) {
        chainValid = false;
        chainProblem = "accepted.json 与 job.json 摘要不符";
      }
    }

    String buildId = "";
    String commit = "";
    String reviewPatchSha = "";
    if (chainValid && build != null) {
      buildId = compactJsonSha256(build);
      commit = text(build, "commit").trim().toLowerCase(Locale.ROOT);
      if (!SHA40_RE.matcher(commit).matches()
          || blank(targetBranch)
          || !SHA40_RE.matcher(baseSha).matches()
          || (!blank(internalRunId) && !internalRunId.equals(text(build, "id")))
          || !targetBranch.equals(text(build, "target"))
          || !baseSha.equals(text(build, "base").toLowerCase(Locale.ROOT))) {
        chainValid = false;
        chainProblem = "build.json 与作业基线、目标分支或任务编号不一致";
      } else {
        String buildReviewId = text(build, "reviewId").trim().toLowerCase(Locale.ROOT);
        if (SHA64_RE.matcher(buildReviewId).matches()) {
          JsonNode reviewRec = readSafeJsonFile(jobDir, "review-" + buildReviewId + ".json");
          if (reviewRec != null) {
            boolean reviewRecOk =
                buildReviewId.equals(text(reviewRec, "reviewId").trim().toLowerCase(Locale.ROOT))
                    && (blank(text(reviewRec, "jobSha"))
                        || jobSha.equals(text(reviewRec, "jobSha").trim().toLowerCase(Locale.ROOT)))
                    && (blank(internalRunId)
                        || blank(text(reviewRec, "runId"))
                        || internalRunId.equals(text(reviewRec, "runId").trim()));
            if (!reviewRecOk) {
              chainValid = false;
              chainProblem = "review 回执记录与 job.json 或 build.json 绑定不一致";
            } else {
              reviewPatchSha = firstNonBlank(text(reviewRec, "patchSha"), text(reviewRec, "patchSha256"));
            }
          }
        }
      }
    }

    Set<String> internalPatchCandidates = new LinkedHashSet<>();
    for (String cand :
        List.of(
            text(extLink, "patchSha256"),
            text(extLink, "exactVersion"),
            text(build, "patchSha256"),
            reviewPatchSha,
            text(job, "externalPatchSha256"),
            text(job.path("binding"), "patchSha256"))) {
      if (!blank(cand)) {
        internalPatchCandidates.add(cand.trim().toLowerCase(Locale.ROOT));
      }
    }
    String boundPatch = "";
    if (internalPatchCandidates.size() > 1) {
      if (chainValid) {
        chainValid = false;
        chainProblem = "内部发布回执各文件记录的补丁摘要不一致";
      }
    } else if (internalPatchCandidates.size() == 1) {
      boundPatch = internalPatchCandidates.iterator().next();
      if (chainValid
          && !blank(externalDeclaredPatch)
          && !boundPatch.equalsIgnoreCase(externalDeclaredPatch.trim())) {
        chainValid = false;
        chainProblem = "外部关联声明的补丁摘要与内部发布回执记录的补丁摘要不一致";
      }
    } else {
      boundPatch = blank(externalDeclaredPatch) ? "" : externalDeclaredPatch.trim();
    }

    String publishId = "";
    String repository = "";
    String headBranch = "";
    if (chainValid && pushed != null) {
      if (build == null || pushIntent == null) {
        chainValid = false;
        chainProblem = "pushed.json 缺少对应的 build.json 或 push-intent.json";
      } else {
        publishId = compactJsonSha256(pushed);
        String intentHash = compactJsonSha256(pushIntent);
        repository = text(pushed, "repository").trim();
        headBranch = text(pushed, "head").trim();
        String expectedHead = "sayhi/dev-" + commit.substring(0, 16);
        if (!publishId.equals(intentHash)
            || !buildId.equals(text(pushed, "buildId"))
            || !commit.equals(text(pushed, "commit").toLowerCase(Locale.ROOT))
            || !targetBranch.equals(text(pushed, "base"))
            || !expectedHead.equals(headBranch)
            || !REPOSITORY_RE.matcher(repository).matches()) {
          chainValid = false;
          chainProblem = "pushed.json 与 push-intent.json 或 build.json 绑定不一致";
        }
      }
    } else if (chainValid && pushIntent != null) {
      if (build == null) {
        chainValid = false;
        chainProblem = "push-intent.json 缺少对应的 build.json";
      } else {
        repository = text(pushIntent, "repository").trim();
        headBranch = text(pushIntent, "head").trim();
        String expectedHead = "sayhi/dev-" + commit.substring(0, 16);
        if (!buildId.equals(text(pushIntent, "buildId"))
            || !commit.equals(text(pushIntent, "commit").toLowerCase(Locale.ROOT))
            || !targetBranch.equals(text(pushIntent, "base"))
            || !expectedHead.equals(headBranch)
            || !REPOSITORY_RE.matcher(repository).matches()) {
          chainValid = false;
          chainProblem = "push-intent.json 与 build.json 绑定不一致或字段不完整";
        }
      }
    }

    Integer prNumber = null;
    String prUrl = "";
    if (chainValid && pr != null) {
      if (pushed == null) {
        chainValid = false;
        chainProblem = "pr.json 缺少对应的 pushed.json 回执";
      } else {
        String rawUrl = text(pr, "url").trim();
        Matcher m = PR_URL_RE.matcher(rawUrl);
        if (!m.matches()
            || !publishId.equals(text(pr, "publishId"))
            || !repository.equals(text(pr, "repository"))
            || !repository.equals(m.group(1))
            || !targetBranch.equals(text(pr, "base"))
            || !headBranch.equals(text(pr, "head"))
            || !commit.equals(text(pr, "commit").toLowerCase(Locale.ROOT))) {
          chainValid = false;
          chainProblem = "pr.json 与 pushed.json 的仓库、分支、提交或规范链接不一致";
        } else {
          prNumber = Integer.parseInt(m.group(2));
          prUrl = "https://github.com/" + repository + "/pull/" + prNumber;
        }
      }
    }

    String syncStatus = "";
    String syncCheckedAt = "";
    String syncMergeCommit = "";
    String syncMergedAt = "";
    if (chainValid && prSync != null && prNumber != null) {
      boolean syncMatches =
          prSync.path("version").asInt(0) == 1
              && prSync.path("number").asInt(-1) == prNumber
              && publishId.equals(text(prSync, "publishId"))
              && buildId.equals(text(prSync, "buildId"))
              && repository.equals(text(prSync, "repository"))
              && targetBranch.equals(text(prSync, "base"))
              && headBranch.equals(text(prSync, "head"))
              && commit.equals(text(prSync, "commit").toLowerCase(Locale.ROOT))
              && Set.of("OPEN", "MERGED", "CLOSED_UNMERGED").contains(text(prSync, "status"));
      if (syncMatches) {
        syncStatus = text(prSync, "status");
        syncCheckedAt = text(prSync, "checkedAt");
        syncMergeCommit = text(prSync, "mergeCommit").toLowerCase(Locale.ROOT);
        syncMergedAt = text(prSync, "mergedAt");
      }
    }

    return new InternalReceiptChain(
        requestId,
        internalRunId,
        boundExternalRunId,
        projectKey,
        baseSha,
        targetBranch,
        repository,
        headBranch,
        commit,
        buildId,
        publishId,
        prNumber,
        prUrl,
        build != null,
        pushIntent != null,
        pushed != null,
        pr != null,
        syncStatus,
        syncCheckedAt,
        syncMergeCommit,
        syncMergedAt,
        boundPatch,
        "development:" + requestId,
        chainValid,
        chainProblem);
  }

  // ---------- 5. 双轨证据：本地证据 ----------

  private LocalEvidence buildLocalEvidence(
      String checkedAt,
      PreflightReport preflight,
      ApprovalInfo approval,
      LocalMergeInfo localMerge,
      AssociationInfo association,
      InternalReceiptChain receipt,
      String localTrackingSha,
      String localTrackingNote,
      Path repoRoot) {
    List<String> facts = new ArrayList<>();
    facts.add("外部审批状态：" + approval.statusLabel() + "（" + sanitize(approval.detail(), repoRoot) + "）");
    facts.add("SH-08 只读交付预检：" + preflight.verdictLabel() + " / 隔离内容比对：" + preflight.contentVerdictLabel());
    if (!blank(localMerge.currentMainSha())) {
      facts.add(
          "本地目标分支 "
              + localMerge.targetBranch()
              + " 实时 HEAD："
              + shortSha(localMerge.currentMainSha()));
    }
    if (!localMerge.relatedCommits().isEmpty()) {
      for (RelatedCommit rc : localMerge.relatedCommits()) {
        facts.add(
            "本地已合入提交 "
                + rc.shortSha()
                + "（"
                + sanitize(rc.subject(), repoRoot)
                + " · 触及 "
                + rc.touchedPatchFiles()
                + " 个文件）");
      }
    }
    if (receipt != null) {
      facts.add(
          "已显式关联内部发布回执 "
              + receipt.receiptRef()
              + "（构建："
              + (receipt.hasBuild() ? shortSha(receipt.commit()) : "无")
              + " · 推送："
              + (receipt.hasPushed() ? receipt.headBranch() : (receipt.hasPushIntent() ? "有发起意图未确认" : "未推送"))
              + " · PR："
              + (receipt.prNumber() != null ? "#" + receipt.prNumber() : "未关联")
              + "）");
      if (!blank(receipt.syncStatus())) {
        facts.add(
            "本机历史 PR 同步快照："
                + receipt.syncStatus()
                + "（核对时间 "
                + formatCnTime(receipt.syncCheckedAt())
                + "，仅作本机历史记录）");
      }
    } else {
      facts.add("内部发布回执关联：" + association.statusLabel() + "（" + association.reason() + "）");
    }
    facts.add(localTrackingNote);

    String source =
        receipt != null
            ? "SH-08 只读交付预检 + 本地 Git 仓库 + 内部发布回执（" + receipt.receiptRef() + "）"
            : "SH-08 只读交付预检 + 本地 Git 仓库（只读）";

    String summary;
    if (ExternalReleaseRecordModels.LOCAL_MERGED.equals(localMerge.status())) {
      summary =
          "本地目标分支 "
              + localMerge.targetBranch()
              + " 已包含本补丁变更"
              + (blank(localMerge.localCommitShort()) ? "" : "（本地提交 " + localMerge.localCommitShort() + "）")
              + "；仅代表本地事实，不代表远端已收到。";
    } else if (receipt != null && receipt.hasPushed()) {
      summary =
          "本机内部开发回执记录已构建提交 "
              + shortSha(receipt.commit())
              + " 并推送候选分支 "
              + receipt.headBranch()
              + (receipt.prNumber() != null ? "（关联 PR #" + receipt.prNumber() + "）" : "")
              + "；远端最新状态须以远端只读核查为准。";
    } else if (receipt != null && receipt.hasBuild()) {
      summary = "本机内部开发回执仅记录本地构建提交 " + shortSha(receipt.commit()) + "，尚未推送。";
    } else if (ExternalReleaseRecordModels.LOCAL_UNKNOWN.equals(localMerge.status())) {
      summary = localMerge.detail();
    } else {
      summary = "本地目标分支尚未合入本补丁变更（审批与本地合入独立展示）。";
    }

    return new LocalEvidence(
        source,
        summary,
        checkedAt,
        association.receiptRef(),
        localTrackingSha,
        localTrackingNote,
        List.copyOf(facts));
  }

  // ---------- 6. 远端只读核查（严格门禁：授权 + 登记目标白名单 + HTTP GET） ----------

  private record HttpJsonResult(int statusCode, JsonNode body, String error) {
    boolean ok() {
      return statusCode >= 200 && statusCode < 300 && body != null;
    }
  }

  private record RemoteCheckOutcome(
      RemoteEvidence remoteEvidence,
      PullRequestInfo pullRequest,
      String routeObservedProgress,
      boolean identityMismatch,
      String mismatchDetail) {}

  private RemoteCheckOutcome verifyRemoteReadOnly(
      String checkedAt,
      String route,
      TargetRepoResolution repoRes,
      String targetRepo,
      String targetBranch,
      LocalMergeInfo localMerge,
      AssociationInfo association,
      InternalReceiptChain receipt,
      ExplicitDirectPr directPr,
      PreflightReport preflight,
      Path repoRoot) {
    PullRequestInfo emptyPr =
        new PullRequestInfo(false, null, "", "无 PR", false, "", targetRepo, targetBranch, "", "", "", "", "", "直推主线或尚无显式关联 PR");

    // 门禁 0：显式关联回执已过期时，不将旧版本 PR 当作当前版本核查
    if (ExternalReleaseRecordModels.ASSOC_STALE.equals(association.status())) {
      String reason = association.reason();
      PullRequestInfo stalePr = localPrHint(receipt, directPr, targetRepo, targetBranch);
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_UNVERIFIED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
              "远端只读核查（旧版本回执已过期）",
              targetRepo,
              targetBranch,
              "",
              reason,
              checkedAt,
              reason,
              buildFallbackCommitChecks(
                  localMerge,
                  ExternalReleaseRecordModels.REMOTE_STALE,
                  "旧版本已过期",
                  "当前工单版本已变更，历史发布回执不再适用。"),
              List.of(reason)),
          stalePr,
          ExternalReleaseRecordModels.REMOTE_STALE,
          false,
          "");
    }

    // 门禁 1：登记目标仓库授权校验
    if (!repoRes.targetAuthorized() || blank(targetRepo)) {
      String checkStatus =
          ExternalReleaseRecordModels.ASSOC_REJECTED.equals(association.status())
                  || (!blank(repoRes.repository()) && !repoRes.targetAuthorized())
              ? ExternalReleaseRecordModels.CHECK_UNAUTHORIZED
              : ExternalReleaseRecordModels.CHECK_UNAVAILABLE;
      String reason =
          blank(repoRes.unauthorizedReason())
              ? "未在登记目标范围内解析到可核查的 GitHub 仓库，未执行远端查询。"
              : repoRes.unauthorizedReason();
      String commitStatus =
          ExternalReleaseRecordModels.CHECK_UNAUTHORIZED.equals(checkStatus)
              ? ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED
              : ExternalReleaseRecordModels.REMOTE_UNVERIFIED;
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              checkStatus,
              checkStatusLabel(checkStatus),
              "远端只读核查（未执行）",
              targetRepo,
              targetBranch,
              "",
              reason,
              checkedAt,
              reason,
              buildFallbackCommitChecks(
                  localMerge,
                  commitStatus,
                  ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED.equals(commitStatus) ? "无权限核查" : "未核实",
                  reason),
              List.of(reason)),
          emptyPr,
          "",
          false,
          "");
    }

    // 门禁 2：远端核查总开关与目标分支安全校验
    if (!remoteCheckEnabled) {
      String reason = "本机 Hub 配置已关闭远端只读核查（sayhi.hub.release.remote-check-enabled=false），仅展示本地证据。";
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_UNVERIFIED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
              "GitHub 只读核查（已停用）",
              targetRepo,
              targetBranch,
              "",
              reason,
              checkedAt,
              reason,
              buildFallbackCommitChecks(
                  localMerge,
                  ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
                  "未核实（远端核查已停用）",
                  reason),
              List.of(reason)),
          localPrHint(receipt, directPr, targetRepo, targetBranch),
          "",
          false,
          "");
    }

    if (blank(targetBranch) || !isSafeBranchName(targetBranch)) {
      String reason = "目标分支名称缺失或非法，无法发起远端只读核查。";
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_UNAVAILABLE,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNAVAILABLE),
              "GitHub 只读核查（跳过）",
              targetRepo,
              targetBranch,
              "",
              reason,
              checkedAt,
              reason,
              List.of(),
              List.of(reason)),
          localPrHint(receipt, directPr, targetRepo, targetBranch),
          "",
          false,
          "");
    }

    // PR 路线核查
    if (ExternalReleaseRecordModels.ROUTE_PULL_REQUEST.equals(route)) {
      return verifyPullRequestRoute(
          checkedAt, targetRepo, targetBranch, receipt, directPr, repoRoot);
    }

    // 直接推送主线核查
    return verifyDirectPushRoute(checkedAt, targetRepo, targetBranch, localMerge, repoRoot);
  }

  private RemoteCheckOutcome verifyDirectPushRoute(
      String checkedAt,
      String targetRepo,
      String targetBranch,
      LocalMergeInfo localMerge,
      Path repoRoot) {
    String source = "GitHub REST API 只读核查（GET · " + targetRepo + "）";
    PullRequestInfo noPr =
        new PullRequestInfo(
            false,
            null,
            "",
            "直推主线（无 PR）",
            false,
            "",
            targetRepo,
            targetBranch,
            "",
            "",
            "",
            "",
            source,
            "当前为直接推送主线模式，不涉及 PR。");

    HttpJsonResult branchRes =
        githubGet("/repos/" + targetRepo + "/branches/" + urlEncodePathSegment(targetBranch));
    if (!branchRes.ok()) {
      return handleRemoteErrorOutcome(
          checkedAt,
          source,
          targetRepo,
          targetBranch,
          branchRes,
          noPr,
          "目标分支 " + targetBranch,
          localMerge,
          repoRoot);
    }

    String remoteHeadSha = text(branchRes.body().path("commit"), "sha").trim().toLowerCase(Locale.ROOT);
    List<String> facts = new ArrayList<>();
    facts.add("远端目标分支 " + targetRepo + ":" + targetBranch + " 实时 HEAD：" + shortSha(remoteHeadSha));

    // 收集需要核实的本地合入提交（含历史提交 c198faf / 3815109 / 3bf0b8c）
    List<RelatedCommit> toCheck = collectCommitsToVerify(localMerge);
    if (toCheck.isEmpty()) {
      if (localMerge != null
          && ExternalReleaseRecordModels.LOCAL_UNKNOWN.equals(localMerge.status())) {
        String unknownReason =
            "远端目标分支可达（HEAD "
                + shortSha(remoteHeadSha)
                + "），但本地合入状态未知（补丁缺失、仓库不可读或基线无法核验），无法核实本工单是否已发布到远端目标分支。";
        facts.add(unknownReason);
        return new RemoteCheckOutcome(
            new RemoteEvidence(
                ExternalReleaseRecordModels.CHECK_UNVERIFIED,
                checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
                source,
                targetRepo,
                targetBranch,
                remoteHeadSha,
                unknownReason,
                checkedAt,
                localMerge.detail(),
                List.of(),
                List.copyOf(facts)),
            noPr,
            ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
            false,
            "");
      }
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_VERIFIED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
              source,
              targetRepo,
              targetBranch,
              remoteHeadSha,
              "远端目标分支可达（HEAD " + shortSha(remoteHeadSha) + "），本工单尚未产生已本地合入提交。",
              checkedAt,
              "",
              List.of(),
              List.copyOf(facts)),
          noPr,
          ExternalReleaseRecordModels.REMOTE_UNRELEASED,
          false,
          "");
    }

    List<CommitRemoteCheck> commitChecks = new ArrayList<>();
    int presentCount = 0;
    int absentCount = 0;
    int unverifiedCount = 0;
    boolean unauthorizedDuringCompare = false;
    String compareFailureReason = "";

    int limit = Math.min(toCheck.size(), MAX_COMMIT_REMOTE_CHECKS);
    for (int i = 0; i < limit; i++) {
      RelatedCommit rc = toCheck.get(i);
      String sha = rc.sha().toLowerCase(Locale.ROOT);
      String commitUrl =
          SHA40_RE.matcher(sha).matches()
              ? "https://github.com/" + targetRepo + "/commit/" + sha
              : "";
      if (sha.equals(remoteHeadSha)) {
        presentCount += 1;
        commitChecks.add(
            new CommitRemoteCheck(
                sha,
                rc.shortSha(),
                rc.subject(),
                rc.committedAt(),
                true,
                ExternalReleaseRecordModels.REMOTE_MERGED,
                "已到达远端目标分支（HEAD）",
                commitUrl,
                "远端目标分支 " + targetBranch + " 当前 HEAD 即为提交 " + rc.shortSha() + "。"));
        facts.add("提交 " + rc.shortSha() + "：远端实时核查确认即为目标分支 HEAD。");
        continue;
      }
      HttpJsonResult cmp =
          githubGet(
              "/repos/"
                  + targetRepo
                  + "/compare/"
                  + urlEncodePathSegment(sha)
                  + "..."
                  + urlEncodePathSegment(targetBranch));
      if (cmp.ok()) {
        String cmpStatus = text(cmp.body(), "status").trim().toLowerCase(Locale.ROOT);
        if ("identical".equals(cmpStatus) || "ahead".equals(cmpStatus)) {
          presentCount += 1;
          commitChecks.add(
              new CommitRemoteCheck(
                  sha,
                  rc.shortSha(),
                  rc.subject(),
                  rc.committedAt(),
                  true,
                  ExternalReleaseRecordModels.REMOTE_MERGED,
                  "已存在于远端目标分支",
                  commitUrl,
                  "远端只读对比确认提交 "
                      + rc.shortSha()
                      + " 已包含在远端 "
                      + targetBranch
                      + " 历史中（compare="
                      + cmpStatus
                      + "）。"));
          facts.add("提交 " + rc.shortSha() + "：远端只读核查确认已进入目标分支历史（" + cmpStatus + "）。");
        } else {
          absentCount += 1;
          commitChecks.add(
              new CommitRemoteCheck(
                  sha,
                  rc.shortSha(),
                  rc.subject(),
                  rc.committedAt(),
                  false,
                  ExternalReleaseRecordModels.REMOTE_UNRELEASED,
                  "不在远端目标分支",
                  commitUrl,
                  "远端存在该对象但不在目标分支 " + targetBranch + " 历史中（compare=" + cmpStatus + "）。"));
          facts.add("提交 " + rc.shortSha() + "：未包含在远端目标分支 " + targetBranch + " 中（" + cmpStatus + "）。");
        }
      } else if (cmp.statusCode() == 404) {
        // 已确认目标分支存在（HTTP 200），compare 返回 404 表明远端仓库中无此提交
        absentCount += 1;
        commitChecks.add(
            new CommitRemoteCheck(
                sha,
                rc.shortSha(),
                rc.subject(),
                rc.committedAt(),
                false,
                ExternalReleaseRecordModels.REMOTE_UNRELEASED,
                "远端未找到该提交",
                "",
                "远端目标分支可访问，但 GitHub 远端未查到提交 " + rc.shortSha() + "（尚未推送）。"));
        facts.add("提交 " + rc.shortSha() + "：GitHub 远端未查到该提交（尚未推送）。");
      } else if (cmp.statusCode() == 401 || cmp.statusCode() == 403) {
        unauthorizedDuringCompare = true;
        compareFailureReason = "远端提交历史比对返回 HTTP " + cmp.statusCode() + "，缺少只读权限。";
        commitChecks.add(
            new CommitRemoteCheck(
                sha,
                rc.shortSha(),
                rc.subject(),
                rc.committedAt(),
                false,
                ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED,
                "无权限核查",
                "",
                compareFailureReason));
      } else {
        unverifiedCount += 1;
        compareFailureReason =
            blank(cmp.error())
                ? "远端提交比对返回 HTTP " + cmp.statusCode() + "，暂无法核实。"
                : sanitize(cmp.error(), repoRoot);
        commitChecks.add(
            new CommitRemoteCheck(
                sha,
                rc.shortSha(),
                rc.subject(),
                rc.committedAt(),
                false,
                ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
                "未核实",
                "",
                compareFailureReason));
      }
    }

    if (unauthorizedDuringCompare) {
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_UNAUTHORIZED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNAUTHORIZED),
              source,
              targetRepo,
              targetBranch,
              remoteHeadSha,
              "缺少完整只读权限，无法核实本地提交是否已到达远端目标分支（不显示成功）。",
              checkedAt,
              compareFailureReason,
              List.copyOf(commitChecks),
              List.copyOf(facts)),
          noPr,
          ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED,
          false,
          "");
    }

    if (unverifiedCount > 0) {
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_UNVERIFIED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
              source,
              targetRepo,
              targetBranch,
              remoteHeadSha,
              "部分或全部本地提交远端核查未完成，不凭本地状态推断远端已收到。",
              checkedAt,
              compareFailureReason,
              List.copyOf(commitChecks),
              List.copyOf(facts)),
          noPr,
          ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
          false,
          "");
    }

    boolean allOnRemote = presentCount == limit && absentCount == 0;
    String progress =
        allOnRemote
            ? ExternalReleaseRecordModels.REMOTE_MERGED
            : ExternalReleaseRecordModels.REMOTE_UNRELEASED;
    String summary =
        allOnRemote
            ? "远端只读核查已确认全部 "
                + presentCount
                + " 笔本地合入提交均已到达 "
                + targetRepo
                + ":"
                + targetBranch
                + "。"
            : "远端只读核查确认目标分支 "
                + targetRepo
                + ":"
                + targetBranch
                + " 尚未包含全部本地提交（已确认 "
                + presentCount
                + " / 未包含 "
                + absentCount
                + "）。";
    return new RemoteCheckOutcome(
        new RemoteEvidence(
            ExternalReleaseRecordModels.CHECK_VERIFIED,
            checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
            source,
            targetRepo,
            targetBranch,
            remoteHeadSha,
            summary,
            checkedAt,
            "",
            List.copyOf(commitChecks),
            List.copyOf(facts)),
        noPr,
        progress,
        false,
        "");
  }

  private RemoteCheckOutcome verifyPullRequestRoute(
      String checkedAt,
      String targetRepo,
      String targetBranch,
      InternalReceiptChain receipt,
      ExplicitDirectPr directPr,
      Path repoRoot) {
    String source = "GitHub REST API 只读核查（GET · " + targetRepo + "）";
    Integer prNum = receipt != null ? receipt.prNumber() : (directPr != null ? directPr.prNumber() : null);
    String headBranch = receipt != null ? receipt.headBranch() : (directPr != null ? directPr.headBranch() : "");
    String expectedCommit = receipt != null ? receipt.commit() : (directPr != null ? directPr.headCommit() : "");
    String expectedUrl =
        prNum != null ? "https://github.com/" + targetRepo + "/pull/" + prNum : "";

    // 分支已推但尚未关联 PR
    if (prNum == null) {
      PullRequestInfo noPrYet =
          new PullRequestInfo(
              false,
              null,
              "",
              "尚未关联 PR",
              false,
              "",
              targetRepo,
              targetBranch,
              headBranch,
              expectedCommit,
              "",
              "",
              source,
              "内部回执已记录候选分支，但尚未创建或关联 PR。");
      if (blank(headBranch) || !isSafeBranchName(headBranch)) {
        return new RemoteCheckOutcome(
            new RemoteEvidence(
                ExternalReleaseRecordModels.CHECK_VERIFIED,
                checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
                source,
                targetRepo,
                targetBranch,
                "",
                "内部回执仅有本地构建，尚未推送候选分支。",
                checkedAt,
                "",
                List.of(),
                List.of("尚未推送候选分支")),
            noPrYet,
            ExternalReleaseRecordModels.REMOTE_UNRELEASED,
            false,
            "");
      }
      if (blank(expectedCommit) || !SHA40_RE.matcher(expectedCommit).matches()) {
        String reason = "内部回执缺少有效的 40 位构建提交摘要，无法核实远端候选分支是否对应当前构建，不判为已推送。";
        return new RemoteCheckOutcome(
            new RemoteEvidence(
                ExternalReleaseRecordModels.CHECK_UNVERIFIED,
                checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
                source,
                targetRepo,
                targetBranch,
                "",
                reason,
                checkedAt,
                reason,
                List.of(),
                List.of(reason)),
            noPrYet,
            ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
            false,
            "");
      }
      HttpJsonResult headRes =
          githubGet("/repos/" + targetRepo + "/branches/" + urlEncodePathSegment(headBranch));
      if (!headRes.ok()) {
        if (headRes.statusCode() == 404) {
          HttpJsonResult repoProbe = githubGet("/repos/" + targetRepo);
          if (repoProbe.ok()) {
            String diff =
                (receipt != null && !receipt.hasPushed())
                    ? "本机仅存在未确认的推送意图（push-intent.json）指向候选分支 "
                        + headBranch
                        + "，远端仓库未查到该分支。"
                    : "本机推送回执记录了候选分支 " + headBranch + "，但远端仓库未查到该分支。";
            return new RemoteCheckOutcome(
                new RemoteEvidence(
                    ExternalReleaseRecordModels.CHECK_VERIFIED,
                    checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
                    source,
                    targetRepo,
                    targetBranch,
                    "",
                    diff,
                    checkedAt,
                    "",
                    List.of(),
                    List.of(diff)),
                noPrYet,
                ExternalReleaseRecordModels.REMOTE_MISMATCH,
                true,
                diff);
          }
        }
        return handleRemoteErrorOutcome(
            checkedAt, source, targetRepo, targetBranch, headRes, noPrYet, "候选分支 " + headBranch, null, repoRoot);
      }
      String remoteHeadCommit =
          text(headRes.body().path("commit"), "sha").trim().toLowerCase(Locale.ROOT);
      if (!expectedCommit.equals(remoteHeadCommit)) {
        String diff =
            "远端候选分支 "
                + headBranch
                + " 当前指向 "
                + shortSha(remoteHeadCommit)
                + "，与本机回执提交 "
                + shortSha(expectedCommit)
                + " 不一致。";
        return new RemoteCheckOutcome(
            new RemoteEvidence(
                ExternalReleaseRecordModels.CHECK_VERIFIED,
                checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
                source,
                targetRepo,
                targetBranch,
                "",
                diff,
                checkedAt,
                "",
                List.of(),
                List.of(diff)),
            noPrYet,
            ExternalReleaseRecordModels.REMOTE_MISMATCH,
            true,
            diff);
      }
      boolean intentOnly = receipt != null && !receipt.hasPushed();
      String pushedSummary =
          intentOnly
              ? "远端只读核查已确认候选分支 "
                  + headBranch
                  + " 指向提交 "
                  + shortSha(remoteHeadCommit)
                  + "（本机目前仅记录 push-intent.json，尚未生成最终 pushed.json，且尚未关联 PR）。"
              : "远端只读核查已确认候选分支 "
                  + headBranch
                  + " 指向提交 "
                  + shortSha(remoteHeadCommit)
                  + "，尚未关联 PR。";
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_VERIFIED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
              source,
              targetRepo,
              targetBranch,
              "",
              pushedSummary,
              checkedAt,
              "",
              List.of(),
              List.of("远端候选分支 " + headBranch + " @ " + shortSha(remoteHeadCommit))),
          noPrYet,
          ExternalReleaseRecordModels.REMOTE_PUSHED,
          false,
          "");
    }

    // 已绑定 PR 编号：只发一次 GET /repos/{owner}/{repo}/pulls/{number}
    PullRequestInfo fallbackPr = localPrHint(receipt, directPr, targetRepo, targetBranch);
    HttpJsonResult prRes = githubGet("/repos/" + targetRepo + "/pulls/" + prNum);
    if (!prRes.ok()) {
      if (prRes.statusCode() == 404) {
        HttpJsonResult repoProbe = githubGet("/repos/" + targetRepo);
        if (repoProbe.ok()) {
          String diff = "远端登记仓库可访问，但未找到绑定 PR #" + prNum + "。";
          return new RemoteCheckOutcome(
              new RemoteEvidence(
                  ExternalReleaseRecordModels.CHECK_VERIFIED,
                  checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
                  source,
                  targetRepo,
                  targetBranch,
                  "",
                  diff,
                  checkedAt,
                  "",
                  List.of(),
                  List.of(diff)),
              fallbackPr,
              ExternalReleaseRecordModels.REMOTE_MISMATCH,
              true,
              diff);
        }
      }
      return handleRemoteErrorOutcome(
          checkedAt, source, targetRepo, targetBranch, prRes, fallbackPr, "PR #" + prNum, null, repoRoot);
    }

    JsonNode body = prRes.body();
    int actualNum = body.path("number").asInt(-1);
    String baseRepo = text(body.path("base").path("repo"), "full_name").trim();
    String headRepo = text(body.path("head").path("repo"), "full_name").trim();
    String actualBase = text(body.path("base"), "ref").trim();
    String actualHead = text(body.path("head"), "ref").trim();
    String actualHeadSha = text(body.path("head"), "sha").trim().toLowerCase(Locale.ROOT);
    String rawState = text(body, "state").trim().toLowerCase(Locale.ROOT);
    boolean merged = body.path("merged").asBoolean(false);
    boolean draft = body.path("draft").asBoolean(false);
    String mergeCommit = text(body, "merge_commit_sha").trim().toLowerCase(Locale.ROOT);
    String mergedAt = text(body, "merged_at").trim();

    boolean identityOk =
        actualNum == prNum
            && targetRepo.equalsIgnoreCase(baseRepo)
            && targetRepo.equalsIgnoreCase(headRepo)
            && targetBranch.equals(actualBase)
            && !blank(headBranch)
            && headBranch.equals(actualHead)
            && !blank(expectedCommit)
            && SHA40_RE.matcher(expectedCommit).matches()
            && expectedCommit.equals(actualHeadSha);

    if (!identityOk) {
      String diff =
          "GitHub PR #"
              + prNum
              + " 的仓库/分支/提交（"
              + sanitize(baseRepo + ":" + actualBase + " <- " + actualHead + "@" + shortSha(actualHeadSha), repoRoot)
              + "）与本机回执绑定不一致，未采信为已发布。";
      PullRequestInfo mismatchPr =
          new PullRequestInfo(
              true,
              prNum,
              ExternalReleaseRecordModels.PR_UNKNOWN,
              "绑定不匹配",
              draft,
              expectedUrl,
              targetRepo,
              actualBase,
              actualHead,
              actualHeadSha,
              "",
              "",
              source,
              diff);
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_VERIFIED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
              source,
              targetRepo,
              targetBranch,
              "",
              diff,
              checkedAt,
              "",
              List.of(),
              List.of(diff)),
          mismatchPr,
          ExternalReleaseRecordModels.REMOTE_MISMATCH,
          true,
          diff);
    }

    String prState;
    String progress;
    if (merged && "closed".equals(rawState)) {
      prState = ExternalReleaseRecordModels.PR_MERGED;
      progress = ExternalReleaseRecordModels.REMOTE_MERGED;
    } else if ("open".equals(rawState)) {
      prState = draft ? ExternalReleaseRecordModels.PR_DRAFT : ExternalReleaseRecordModels.PR_OPEN;
      progress = ExternalReleaseRecordModels.REMOTE_PR_OPEN;
    } else if ("closed".equals(rawState)) {
      prState = ExternalReleaseRecordModels.PR_CLOSED_UNMERGED;
      progress = ExternalReleaseRecordModels.REMOTE_CLOSED_UNMERGED;
    } else {
      prState = ExternalReleaseRecordModels.PR_UNKNOWN;
      progress = ExternalReleaseRecordModels.REMOTE_UNVERIFIED;
    }

    String validMergeCommit =
        (ExternalReleaseRecordModels.PR_MERGED.equals(prState) && SHA40_RE.matcher(mergeCommit).matches())
            ? mergeCommit
            : "";
    String prDetail =
        "PR #"
            + prNum
            + " · "
            + prStateLabel(prState)
            + " · "
            + actualHead
            + " → "
            + actualBase
            + (blank(validMergeCommit) ? "" : " · 合入提交 " + shortSha(validMergeCommit));
    PullRequestInfo verifiedPr =
        new PullRequestInfo(
            true,
            prNum,
            prState,
            prStateLabel(prState),
            draft,
            expectedUrl,
            targetRepo,
            actualBase,
            actualHead,
            actualHeadSha,
            validMergeCommit,
            ExternalReleaseRecordModels.PR_MERGED.equals(prState) ? mergedAt : "",
            source,
            prDetail);

    List<String> facts = new ArrayList<>();
    facts.add("远端 PR #" + prNum + " 实时状态：" + prStateLabel(prState));
    facts.add("PR 身份校验通过：" + targetRepo + " · " + actualHead + " (" + shortSha(actualHeadSha) + ") → " + actualBase);
    if (!blank(validMergeCommit)) {
      facts.add("远端合入提交：" + shortSha(validMergeCommit) + (blank(mergedAt) ? "" : "（" + formatCnTime(mergedAt) + "）"));
    }

    return new RemoteCheckOutcome(
        new RemoteEvidence(
            ExternalReleaseRecordModels.CHECK_VERIFIED,
            checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
            source,
            targetRepo,
            targetBranch,
            "",
            prDetail,
            checkedAt,
            "",
            List.of(),
            List.copyOf(facts)),
        verifiedPr,
        progress,
        false,
        "");
  }

  private RemoteCheckOutcome handleRemoteErrorOutcome(
      String checkedAt,
      String source,
      String targetRepo,
      String targetBranch,
      HttpJsonResult res,
      PullRequestInfo fallbackPr,
      String subjectLabel,
      LocalMergeInfo localMerge,
      Path repoRoot) {
    int code = res.statusCode();
    if (code == 401 || code == 403) {
      String reason =
          "缺少对登记目标 "
              + targetRepo
              + "（"
              + subjectLabel
              + "）的只读授权或令牌权限不足（GitHub 返回 HTTP "
              + code
              + "），无法核查远端状态，不显示成功。";
      return new RemoteCheckOutcome(
          new RemoteEvidence(
              ExternalReleaseRecordModels.CHECK_UNAUTHORIZED,
              checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNAUTHORIZED),
              source,
              targetRepo,
              targetBranch,
              "",
              reason,
              checkedAt,
              reason,
              buildFallbackCommitChecks(
                  localMerge, ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED, "无权限核查", reason),
              List.of(reason)),
          fallbackPr,
          ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED,
          false,
          "");
    }
    if (code == 404) {
      HttpJsonResult repoProbe = githubGet("/repos/" + targetRepo);
      if (repoProbe.ok()) {
        if (localMerge != null
            && ExternalReleaseRecordModels.LOCAL_UNKNOWN.equals(localMerge.status())) {
          String reason =
              "远端登记仓库 "
                  + targetRepo
                  + " 可只读访问但未找到"
                  + subjectLabel
                  + "，且本地合入状态未知（补丁缺失、仓库不可读或基线无法核验），无法核实是否未发布。";
          return new RemoteCheckOutcome(
              new RemoteEvidence(
                  ExternalReleaseRecordModels.CHECK_UNVERIFIED,
                  checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
                  source,
                  targetRepo,
                  targetBranch,
                  "",
                  reason,
                  checkedAt,
                  localMerge.detail(),
                  List.of(),
                  List.of(reason)),
              fallbackPr,
              ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
              false,
              "");
        }
        String reason = "远端登记仓库 " + targetRepo + " 可只读访问，但未找到" + subjectLabel + "（尚未在远端创建）。";
        return new RemoteCheckOutcome(
            new RemoteEvidence(
                ExternalReleaseRecordModels.CHECK_VERIFIED,
                checkStatusLabel(ExternalReleaseRecordModels.CHECK_VERIFIED),
                source,
                targetRepo,
                targetBranch,
                "",
                reason,
                checkedAt,
                "",
                buildFallbackCommitChecks(
                    localMerge, ExternalReleaseRecordModels.REMOTE_UNRELEASED, "远端无目标分支", reason),
                List.of(reason)),
            fallbackPr,
            ExternalReleaseRecordModels.REMOTE_UNRELEASED,
            false,
            "");
      }
      int probeCode = repoProbe.statusCode();
      if (probeCode == 401 || probeCode == 403 || probeCode == 404) {
        String reason =
            blank(githubToken)
                ? "未配置 SAYHI_GITHUB_TOKEN 且目标 "
                    + targetRepo
                    + "（"
                    + subjectLabel
                    + "）无法匿名读取（GitHub 返回 HTTP "
                    + probeCode
                    + "，私有仓库缺权限时不显示成功）。"
                : "当前授权令牌无权访问登记仓库 "
                    + targetRepo
                    + " 或目标不可见（GitHub 返回 HTTP "
                    + probeCode
                    + "），不显示成功。";
        return new RemoteCheckOutcome(
            new RemoteEvidence(
                ExternalReleaseRecordModels.CHECK_UNAUTHORIZED,
                checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNAUTHORIZED),
                source,
                targetRepo,
                targetBranch,
                "",
                reason,
                checkedAt,
                reason,
                buildFallbackCommitChecks(
                    localMerge, ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED, "无权限核查", reason),
                List.of(reason)),
            fallbackPr,
            ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED,
            false,
            "");
      }
    }

    String detail =
        code > 0
            ? "远端只读核查返回 HTTP " + code + "，当前无法核实远端实际进度，仅保留本地证据。"
            : "远端只读核查连接失败或离线（" + sanitize(res.error(), repoRoot) + "），仅保留本地证据，未推断 GitHub 已收到。";
    return new RemoteCheckOutcome(
        new RemoteEvidence(
            ExternalReleaseRecordModels.CHECK_UNVERIFIED,
            checkStatusLabel(ExternalReleaseRecordModels.CHECK_UNVERIFIED),
            source,
            targetRepo,
            targetBranch,
            "",
            detail,
            checkedAt,
            detail,
            buildFallbackCommitChecks(
                localMerge, ExternalReleaseRecordModels.REMOTE_UNVERIFIED, "未核实", detail),
            List.of(detail)),
        fallbackPr,
        ExternalReleaseRecordModels.REMOTE_UNVERIFIED,
        false,
        "");
  }

  private List<CommitRemoteCheck> buildFallbackCommitChecks(
      LocalMergeInfo localMerge, String status, String statusLabel, String reason) {
    List<RelatedCommit> commits = collectCommitsToVerify(localMerge);
    if (commits.isEmpty()) return List.of();
    List<CommitRemoteCheck> out = new ArrayList<>();
    int limit = Math.min(commits.size(), MAX_COMMIT_REMOTE_CHECKS);
    for (int i = 0; i < limit; i++) {
      RelatedCommit rc = commits.get(i);
      out.add(
          new CommitRemoteCheck(
              rc.sha().toLowerCase(Locale.ROOT),
              rc.shortSha(),
              rc.subject(),
              rc.committedAt(),
              false,
              status,
              statusLabel,
              "",
              "本地已合入提交 " + rc.shortSha() + "，远端状态：" + statusLabel + "（" + reason + "）。"));
    }
    return List.copyOf(out);
  }

  private PullRequestInfo localPrHint(
      InternalReceiptChain receipt, ExplicitDirectPr directPr, String targetRepo, String targetBranch) {
    if (receipt != null && receipt.prNumber() != null) {
      String st =
          blank(receipt.syncStatus())
              ? ExternalReleaseRecordModels.PR_UNKNOWN
              : receipt.syncStatus();
      return new PullRequestInfo(
          true,
          receipt.prNumber(),
          st,
          blank(receipt.syncStatus()) ? "待远端核实" : prStateLabel(st) + "（本机旧快照）",
          false,
          receipt.prUrl(),
          targetRepo,
          receipt.targetBranch(),
          receipt.headBranch(),
          receipt.commit(),
          receipt.syncMergeCommit(),
          receipt.syncMergedAt(),
          "本机内部发布回执（未实时核实远端）",
          "仅显示本机回执中记录的 PR 绑定，远端最新状态尚未核实。");
    }
    if (directPr != null) {
      return new PullRequestInfo(
          true,
          directPr.prNumber(),
          ExternalReleaseRecordModels.PR_UNKNOWN,
          "待远端核实",
          false,
          directPr.prUrl(),
          targetRepo,
          directPr.targetBranch(),
          directPr.headBranch(),
          directPr.headCommit(),
          "",
          "",
          directPr.source() + "（未实时核实远端）",
          "仅显示显式绑定的 PR 信息，远端最新状态尚未核实。");
    }
    return new PullRequestInfo(
        false, null, "", "无 PR", false, "", targetRepo, targetBranch, "", "", "", "", "", "无显式关联 PR。");
  }

  private List<RelatedCommit> collectCommitsToVerify(LocalMergeInfo localMerge) {
    if (localMerge == null
        || !ExternalReleaseRecordModels.LOCAL_MERGED.equals(localMerge.status())) {
      return List.of();
    }
    if (!localMerge.relatedCommits().isEmpty()) {
      return localMerge.relatedCommits();
    }
    if (SHA40_RE.matcher(localMerge.localCommit()).matches()) {
      return List.of(
          new RelatedCommit(
              localMerge.localCommit(),
              localMerge.localCommitShort(),
              localMerge.localCommitSubject(),
              localMerge.localCommitAt(),
              0,
              List.of()));
    }
    return List.of();
  }

  // ---------- 7. 远端总进度与证据差异判定 ----------

  private record ProgressResolution(String progress, boolean success) {}

  private ProgressResolution computeRemoteProgress(
      String route,
      PreflightReport preflight,
      ApprovalInfo approval,
      LocalMergeInfo localMerge,
      AssociationInfo association,
      InternalReceiptChain receipt,
      ExplicitDirectPr directPr,
      RemoteCheckOutcome remoteOutcome,
      TargetRepoResolution repoRes) {
    // 1) 关联回执对应旧版本 → 过期（不冒充当前版本已完成）
    if (ExternalReleaseRecordModels.ASSOC_STALE.equals(association.status())) {
      return new ProgressResolution(ExternalReleaseRecordModels.REMOTE_STALE, false);
    }

    // 2) 目标越界或无权限 → 严格返回无权限，绝不显示成功
    if (ExternalReleaseRecordModels.CHECK_UNAUTHORIZED.equals(remoteOutcome.remoteEvidence().status())
        || (!repoRes.targetAuthorized() && !blank(repoRes.repository()))) {
      return new ProgressResolution(ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED, false);
    }

    // 3) 明确的身份或本地/远端冲突
    if (remoteOutcome.identityMismatch()) {
      return new ProgressResolution(ExternalReleaseRecordModels.REMOTE_MISMATCH, false);
    }

    // 4) 远端未核实或不可用：若本地已合入、本地合入未知或存在推送/PR关联，明确标为未核实；仅本地确认未合入且无发布关联时标为未发布
    String checkStatus = remoteOutcome.remoteEvidence().status();
    if (!ExternalReleaseRecordModels.CHECK_VERIFIED.equals(checkStatus)) {
      boolean hasLocalDeliveryProgress =
          ExternalReleaseRecordModels.LOCAL_MERGED.equals(localMerge.status())
              || directPr != null
              || (receipt != null && (receipt.hasPushed() || receipt.hasPr() || receipt.hasPushIntent()));
      boolean localUnknown = ExternalReleaseRecordModels.LOCAL_UNKNOWN.equals(localMerge.status());
      String progress =
          (hasLocalDeliveryProgress || localUnknown)
              ? ExternalReleaseRecordModels.REMOTE_UNVERIFIED
              : ExternalReleaseRecordModels.REMOTE_UNRELEASED;
      return new ProgressResolution(progress, false);
    }

    // 5) 远端核查已确认结果
    String observed = remoteOutcome.routeObservedProgress();
    if (blank(observed)) {
      return new ProgressResolution(ExternalReleaseRecordModels.REMOTE_UNVERIFIED, false);
    }
    // 补丁摘要被改写或审批版本已失效但无对应版本远端合并时，避免误报成功
    EvidenceItem patchItem = findEvidence(preflight.evidences(), "finalPatch");
    boolean patchTampered =
        patchItem != null
            && ExternalDeliveryPreflightModels.EVIDENCE_MISMATCH.equals(patchItem.status());
    if (patchTampered && ExternalReleaseRecordModels.REMOTE_MERGED.equals(observed)) {
      return new ProgressResolution(ExternalReleaseRecordModels.REMOTE_STALE, false);
    }
    boolean success = ExternalReleaseRecordModels.REMOTE_MERGED.equals(observed);
    return new ProgressResolution(observed, success);
  }

  private List<String> buildEvidenceDifferences(
      String route,
      ApprovalInfo approval,
      LocalMergeInfo localMerge,
      AssociationInfo association,
      InternalReceiptChain receipt,
      String localTrackingSha,
      RemoteCheckOutcome remoteOutcome,
      ProgressResolution progressRes,
      List<String> warnings) {
    List<String> diffs = new ArrayList<>();
    RemoteEvidence remote = remoteOutcome.remoteEvidence();

    if (ExternalReleaseRecordModels.APPROVAL_APPROVED.equals(approval.status())
        && !ExternalReleaseRecordModels.REMOTE_MERGED.equals(progressRes.progress())) {
      diffs.add(
          "外部工单已由本人审批通过，但远端当前状态为「"
              + remoteProgressLabel(progressRes.progress())
              + "」（审批通过不代表发布完成）。");
    }

    if (ExternalReleaseRecordModels.LOCAL_MERGED.equals(localMerge.status())
        && !ExternalReleaseRecordModels.REMOTE_MERGED.equals(progressRes.progress())) {
      diffs.add(
          "本地目标分支 "
              + localMerge.targetBranch()
              + " 已合入提交 "
              + localMerge.localCommitShort()
              + "，但远端状态为「"
              + remoteProgressLabel(progressRes.progress())
              + "」（"
              + (blank(remote.failureReason()) ? remote.summary() : remote.failureReason())
              + "）；绝不凭本地合入推断 GitHub 已收到。");
    }

    if (!ExternalReleaseRecordModels.APPROVAL_APPROVED.equals(approval.status())
        && (ExternalReleaseRecordModels.LOCAL_MERGED.equals(localMerge.status())
            || ExternalReleaseRecordModels.REMOTE_MERGED.equals(progressRes.progress()))) {
      warnings.add(
          "当前提交已出现在本地或远端主线，但外部工单当前版本的审批状态为「"
              + approval.statusLabel()
              + "」，请核对是否存在旧版审批或带外合入。");
    }

    if (ExternalReleaseRecordModels.ASSOC_STALE.equals(association.status())) {
      diffs.add("显式关联的发布回执对应旧补丁版本，与当前工单精确版本不一致，已标为过期。");
    } else if (ExternalReleaseRecordModels.ASSOC_REJECTED.equals(association.status())) {
      diffs.add("存在未通过四元组核验的关联记录：" + association.reason());
    }

    if (remoteOutcome.identityMismatch() && !blank(remoteOutcome.mismatchDetail())) {
      diffs.add(remoteOutcome.mismatchDetail());
    }

    if (receipt != null
        && receipt.hasPushIntent()
        && !receipt.hasPushed()
        && ExternalReleaseRecordModels.REMOTE_PUSHED.equals(progressRes.progress())) {
      diffs.add("远端候选分支已核实指向本次构建提交，但本机目前仅记录了推送意图（push-intent.json），尚未写入最终推送回执（pushed.json）。");
    }

    if (receipt != null
        && !blank(receipt.syncStatus())
        && remoteOutcome.pullRequest().present()
        && ExternalReleaseRecordModels.CHECK_VERIFIED.equals(remote.status())) {
      String liveState = remoteOutcome.pullRequest().state();
      String normalizedLive =
          ExternalReleaseRecordModels.PR_DRAFT.equals(liveState)
              ? ExternalReleaseRecordModels.PR_OPEN
              : liveState;
      if (!receipt.syncStatus().equals(normalizedLive)) {
        diffs.add(
            "本机历史 PR 同步快照为 "
                + receipt.syncStatus()
                + "（"
                + formatCnTime(receipt.syncCheckedAt())
                + "），远端实时核查结果为 "
                + remoteOutcome.pullRequest().stateLabel()
                + "。");
      }
    }

    if (!blank(localTrackingSha)
        && !blank(remote.remoteTargetHeadSha())
        && !localTrackingSha.equalsIgnoreCase(remote.remoteTargetHeadSha())) {
      diffs.add(
          "本地远端跟踪缓存 refs/remotes/origin/"
              + localMerge.targetBranch()
              + " 位于 "
              + shortSha(localTrackingSha)
              + "，与远端实时目标分支 HEAD "
              + shortSha(remote.remoteTargetHeadSha())
              + " 不一致（本地跟踪分支已滞后或分叉）。");
    }

    if (ExternalReleaseRecordModels.ROUTE_DIRECT_PUSH.equals(route)) {
      for (CommitRemoteCheck cc : remote.commitChecks()) {
        if (!cc.verifiedOnRemoteTarget()) {
          diffs.add(
              "本地合入提交 " + cc.shortSha() + " 远端核实结论：" + cc.statusLabel() + "（" + cc.detail() + "）。");
        }
      }
    }

    return diffs;
  }

  // ---------- 8. 只读 HTTP GET（GitHub REST API） ----------

  private HttpJsonResult githubGet(String apiPath) {
    if (blank(githubApiBase)) {
      return new HttpJsonResult(0, null, "远端只读 API 地址未配置或不在允许范围");
    }
    try {
      URI uri = URI.create(githubApiBase + apiPath);
      HttpRequest.Builder req =
          HttpRequest.newBuilder(uri)
              .GET()
              .timeout(HTTP_REQUEST_TIMEOUT)
              .header("Accept", "application/vnd.github+json")
              .header("User-Agent", "SayHi-AI-ReadOnly-ReleaseCheck");
      if (!blank(githubToken)) {
        req.header("Authorization", "Bearer " + githubToken);
      }
      HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      int status = resp.statusCode();
      JsonNode parsed = null;
      if (status >= 200 && status < 300 && resp.body() != null && !resp.body().isBlank()) {
        parsed = mapper.readTree(resp.body());
      }
      return new HttpJsonResult(status, parsed, "");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new HttpJsonResult(0, null, "远端只读核查被中断");
    } catch (Exception e) {
      return new HttpJsonResult(0, null, e.getClass().getSimpleName());
    }
  }

  private static String normalizeApiBase(String raw) {
    String s = raw == null ? "" : raw.trim();
    if (s.isEmpty()) return "https://api.github.com";
    while (s.endsWith("/")) {
      s = s.substring(0, s.length() - 1);
    }
    try {
      URI u = URI.create(s);
      String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
      String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
      boolean allowedGithub = "https".equals(scheme) && "api.github.com".equals(host);
      boolean allowedLocalTest =
          "http".equals(scheme) && ("127.0.0.1".equals(host) || "localhost".equals(host));
      if (!allowedGithub && !allowedLocalTest) {
        return "";
      }
      if (u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null) {
        return "";
      }
      return s;
    } catch (Exception ignored) {
      return "";
    }
  }

  // ---------- 9. 规范中文报告（单一事实源，工作台原样展示与导出） ----------

  private static String renderChineseReport(ReleaseRecord r) {
    StringBuilder sb = new StringBuilder(2048);
    sb.append("# 只读发布记录与交付状态报告\n\n");
    sb.append("- **所属项目**：").append(r.projectName()).append("（").append(r.projectId()).append("）\n");
    sb.append("- **外部工单**：").append(r.shortRunId()).append("（完整：").append(r.runId()).append("）\n");
    if (!blank(r.runTitle())) {
      sb.append("- **工单标题**：").append(r.runTitle()).append("\n");
    }
    sb.append("- **发布路线**：").append(r.routeLabel()).append("（").append(r.route()).append("）\n");
    sb.append("- **目标仓库与分支**：")
        .append(blank(r.targetRepo()) ? "未登记" : r.targetRepo())
        .append(" @ ")
        .append(blank(r.targetBranch()) ? "未解析" : r.targetBranch())
        .append("\n");
    sb.append("- **本地提交**：")
        .append(blank(r.localCommit()) ? "无" : r.localCommitShort() + "（" + r.localCommit() + "）")
        .append("\n");
    sb.append("- **最后核对时间（北京时间）**：").append(formatCnTime(r.lastVerifiedAt())).append("\n");
    sb.append("- **只读声明**：").append(r.readOnlyStatement()).append("\n\n");

    sb.append("## 一、四维状态一览\n\n");
    sb.append("| 维度 | 状态 | 说明 |\n");
    sb.append("| --- | --- | --- |\n");
    sb.append("| 是否已审批 | ")
        .append(mdCell(r.approval().statusLabel()))
        .append(" | ")
        .append(mdCell(r.approval().detail() + "（" + r.approval().independenceNotice() + "）"))
        .append(" |\n");
    sb.append("| 是否已本地合入 | ")
        .append(mdCell(r.localMerge().statusLabel()))
        .append(" | ")
        .append(mdCell(r.localMerge().detail()))
        .append(" |\n");
    sb.append("| 远端目标分支进度 | ")
        .append(mdCell(r.remoteProgressLabel()))
        .append(" | ")
        .append(mdCell(r.evidence().remote().summary()))
        .append(" |\n");
    sb.append("| PR 进展 | ")
        .append(mdCell(r.pullRequest().present() ? "#" + r.pullRequest().number() + " · " + r.pullRequest().stateLabel() : r.pullRequest().stateLabel()))
        .append(" | ")
        .append(mdCell(r.pullRequest().present() && !blank(r.pullRequest().url()) ? r.pullRequest().url() : r.pullRequest().detail()))
        .append(" |\n\n");

    sb.append("## 二、内部开发发布回执显式关联（四元组校验）\n\n");
    AssociationInfo a = r.association();
    sb.append("- **关联结论**：").append(a.statusLabel()).append("（").append(a.status()).append("）\n");
    sb.append("- **四元组核验**：项目=").append(a.projectMatched() ? "匹配" : "未匹配")
        .append(" · 工单=").append(a.ticketMatched() ? "匹配" : "未匹配")
        .append(" · 精确版本=").append(a.versionMatched() ? "匹配" : "未匹配")
        .append(" · 目标校验来源=").append(a.targetSourceMatched() ? "匹配" : "未匹配")
        .append("\n");
    if (!blank(a.receiptRef())) {
      sb.append("- **回执引用（脱敏）**：").append(a.receiptRef()).append("\n");
    }
    sb.append("- **核验说明**：").append(a.reason()).append("\n\n");

    sb.append("## 三、本地证据与远端证据（双轨保留）\n\n");
    LocalEvidence loc = r.evidence().local();
    sb.append("### 3.1 本地证据\n");
    sb.append("- **证据来源**：").append(loc.source()).append("\n");
    sb.append("- **观测时间（北京时间）**：").append(formatCnTime(loc.observedAt())).append("\n");
    sb.append("- **本地摘要**：").append(loc.summary()).append("\n");
    for (String f : loc.facts()) {
      sb.append("- ").append(f).append("\n");
    }
    sb.append("\n");

    RemoteEvidence rem = r.evidence().remote();
    sb.append("### 3.2 远端只读核查证据\n");
    sb.append("- **核查状态**：").append(rem.statusLabel()).append("（").append(rem.status()).append("）\n");
    sb.append("- **证据来源**：").append(rem.source()).append("\n");
    sb.append("- **最后核对时间（北京时间）**：").append(formatCnTime(rem.lastVerifiedAt())).append("\n");
    if (!blank(rem.remoteTargetHeadSha())) {
      sb.append("- **远端目标分支 HEAD**：").append(shortSha(rem.remoteTargetHeadSha())).append("\n");
    }
    sb.append("- **远端摘要**：").append(rem.summary()).append("\n");
    if (!blank(rem.failureReason())) {
      sb.append("- **无法核查原因**：").append(rem.failureReason()).append("\n");
    }
    if (!rem.commitChecks().isEmpty()) {
      sb.append("\n| 本地提交 | 远端核实结论 | 可核实链接 | 说明 |\n");
      sb.append("| --- | --- | --- | --- |\n");
      for (CommitRemoteCheck cc : rem.commitChecks()) {
        sb.append("| `")
            .append(mdCell(cc.shortSha()))
            .append("` | ")
            .append(mdCell(cc.statusLabel()))
            .append(" | ")
            .append(blank(cc.commitUrl()) ? "—" : mdCell(cc.commitUrl()))
            .append(" | ")
            .append(mdCell(cc.detail()))
            .append(" |\n");
      }
    }
    sb.append("\n");

    sb.append("## 四、本地与远端证据差异\n\n");
    if (r.evidence().differences().isEmpty()) {
      sb.append("- 本地证据与远端只读核查未发现分歧。\n");
    } else {
      for (int i = 0; i < r.evidence().differences().size(); i++) {
        sb.append(i + 1).append(". ").append(r.evidence().differences().get(i)).append("\n");
      }
    }
    if (!r.warnings().isEmpty()) {
      sb.append("\n## 五、注意事项\n\n");
      for (String w : r.warnings()) {
        sb.append("- ").append(w).append("\n");
      }
    }
    return sb.toString();
  }

  // ---------- 10. 本地只读 Git 与脱敏辅助 ----------

  private String resolveLocalTrackingRef(String gitBin, Path repoRoot, String targetBranch) {
    GitResult res =
        runGit(
            gitBin,
            repoRoot,
            "rev-parse",
            "--verify",
            "--quiet",
            "refs/remotes/origin/" + targetBranch);
    if (!res.ok()) return "";
    String sha = res.stdout().trim().toLowerCase(Locale.ROOT);
    return SHA40_RE.matcher(sha).matches() ? sha : "";
  }

  private boolean isCommitAncestor(String gitBin, Path repoRoot, String commit, String head) {
    GitResult res = runGit(gitBin, repoRoot, "merge-base", "--is-ancestor", commit, head);
    return res.ok();
  }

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
    if (rootStr.isEmpty()) return null;
    try {
      Path p = Paths.get(rootStr);
      if (!p.isAbsolute()) return null;
      Path real = p.toRealPath();
      return Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS) ? real : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private JsonNode readSafeJsonFile(Path dir, String name) {
    if (dir == null || blank(name)) return null;
    try {
      Path p = dir.resolve(name);
      if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)
          || Files.isSymbolicLink(p)
          || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
        return null;
      }
      Path real = p.toRealPath();
      if (!real.startsWith(dir.toRealPath()) || Files.size(real) > MAX_RECEIPT_BYTES) {
        return null;
      }
      JsonNode node = mapper.readTree(Files.readAllBytes(real));
      return node != null && node.isObject() ? node : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private String compactJsonSha256(JsonNode node) {
    try {
      return sha256(mapper.writeValueAsString(node).getBytes(StandardCharsets.UTF_8));
    } catch (Exception ignored) {
      return "";
    }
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

    Process process = null;
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd);
      pb.directory(repoRoot.toFile());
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
                  byte[] buf = new byte[4096];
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
              "release-git-reader");
      reader.setDaemon(true);
      reader.start();
      boolean finished = proc.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (!finished) {
        proc.destroyForcibly();
        reader.join(1000);
        return new GitResult(-1, "", true);
      }
      reader.join(1500);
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

  private String sanitize(String raw, Path repoRoot) {
    if (raw == null || raw.isEmpty()) return "";
    String s = SecretRedactor.redact(raw);
    if (!blank(githubToken)) {
      s = s.replace(githubToken, "[已脱敏令牌]");
    }
    if (repoRoot != null) {
      s = s.replace(repoRoot.toString(), "<repo>");
    }
    if (hubService.root() != null) {
      s = s.replace(hubService.root().toString(), "<external-data>");
    }
    if (projectProperties != null && projectProperties.dataDir() != null) {
      s = s.replace(projectProperties.dataDir().toAbsolutePath().toString(), "<hub-data>");
    }
    s = AUTH_URL_RE.matcher(s).replaceAll("https://[已脱敏]@");
    s = SENSITIVE_QUERY_RE.matcher(s).replaceAll("$1[已脱敏]");
    s = ABS_PATH_RE.matcher(s).replaceAll("[已隐藏本机路径]");
    return s;
  }

  private static EvidenceItem findEvidence(List<EvidenceItem> list, String key) {
    if (list == null) return null;
    for (EvidenceItem item : list) {
      if (key.equals(item.key())) return item;
    }
    return null;
  }

  private static String extractProjectFromKey(String projectKey) {
    if (blank(projectKey)) return "";
    int idx = projectKey.indexOf('~');
    return idx > 0 ? projectKey.substring(0, idx).trim() : projectKey.trim();
  }

  private static String urlEncodePathSegment(String value) {
    String[] parts = value.split("/", -1);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) sb.append('/');
      sb.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8).replace("+", "%20"));
    }
    return sb.toString();
  }

  private static boolean isSafeBranchName(String branch) {
    return !blank(branch)
        && SAFE_BRANCH_RE.matcher(branch).matches()
        && !branch.contains("..")
        && !branch.endsWith(".lock")
        && !branch.endsWith("/")
        && !branch.contains("//")
        && !branch.contains("@{");
  }

  private static String formatShortCommits(List<RelatedCommit> commits) {
    List<String> out = new ArrayList<>();
    for (RelatedCommit c : commits) {
      out.add(c.shortSha());
    }
    return String.join("、", out);
  }

  private static String routeLabel(String route) {
    return switch (safe(route)) {
      case ExternalReleaseRecordModels.ROUTE_DIRECT_PUSH -> "直接推送主线";
      case ExternalReleaseRecordModels.ROUTE_PULL_REQUEST -> "通过 PR";
      default -> "路线未定";
    };
  }

  private static String assocStatusLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.ASSOC_LINKED -> "已显式关联";
      case ExternalReleaseRecordModels.ASSOC_REJECTED -> "关联校验未通过";
      case ExternalReleaseRecordModels.ASSOC_STALE -> "关联回执已过期";
      default -> "未关联";
    };
  }

  private static String approvalStatusLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.APPROVAL_APPROVED -> "已审批通过";
      case ExternalReleaseRecordModels.APPROVAL_PENDING -> "待本人审批";
      case ExternalReleaseRecordModels.APPROVAL_REJECTED -> "已驳回";
      case ExternalReleaseRecordModels.APPROVAL_STALE -> "审批已过期";
      case ExternalReleaseRecordModels.APPROVAL_INVALID -> "审批无效";
      default -> "无审批记录";
    };
  }

  private static String localMergeStatusLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.LOCAL_MERGED -> "已本地合入";
      case ExternalReleaseRecordModels.LOCAL_NOT_MERGED -> "未本地合入";
      default -> "本地合入未知";
    };
  }

  private static String remoteProgressLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.REMOTE_UNRELEASED -> "未发布";
      case ExternalReleaseRecordModels.REMOTE_UNVERIFIED -> "未核实";
      case ExternalReleaseRecordModels.REMOTE_UNAUTHORIZED -> "无权限";
      case ExternalReleaseRecordModels.REMOTE_STALE -> "已过期";
      case ExternalReleaseRecordModels.REMOTE_PUSHED -> "已推送候选分支";
      case ExternalReleaseRecordModels.REMOTE_PR_OPEN -> "PR 进行中";
      case ExternalReleaseRecordModels.REMOTE_MERGED -> "已合并";
      case ExternalReleaseRecordModels.REMOTE_CLOSED_UNMERGED -> "PR 已关闭未合并";
      case ExternalReleaseRecordModels.REMOTE_MISMATCH -> "本地与远端不一致";
      default -> "未核实";
    };
  }

  private static String checkStatusLabel(String status) {
    return switch (safe(status)) {
      case ExternalReleaseRecordModels.CHECK_VERIFIED -> "已实时核查";
      case ExternalReleaseRecordModels.CHECK_UNAUTHORIZED -> "无权限";
      case ExternalReleaseRecordModels.CHECK_UNAVAILABLE -> "无法核查";
      default -> "未核实";
    };
  }

  private static String prStateLabel(String state) {
    return switch (safe(state)) {
      case ExternalReleaseRecordModels.PR_DRAFT -> "草稿（Draft）";
      case ExternalReleaseRecordModels.PR_OPEN -> "进行中（Open）";
      case ExternalReleaseRecordModels.PR_MERGED -> "已合并（Merged）";
      case ExternalReleaseRecordModels.PR_CLOSED_UNMERGED -> "已关闭未合并（Closed）";
      default -> "状态未核实";
    };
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

  private static List<String> splitLines(String text) {
    if (text == null || text.isEmpty()) return List.of();
    String norm = text.replace("\r\n", "\n").replace("\r", "\n");
    String[] arr = norm.split("\n", -1);
    List<String> out = new ArrayList<>();
    for (String line : arr) {
      if (!line.isEmpty()) out.add(line);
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

  private static String shortSha(String s) {
    if (blank(s)) return "";
    String t = s.trim();
    return t.length() <= 12 ? t : t.substring(0, 12);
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
}
