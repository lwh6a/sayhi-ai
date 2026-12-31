package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.tools.SecretRedactor;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 按已登记项目加载受控的服务端只读核验来源配置（权威只读主线 + 独立远端发布目标）。
 *
 * <p>严格边界：
 * <ul>
 *   <li>仅从部署层受控配置（sayhi.hub.release.sources-file / &lt;externalDir&gt;/release-sources.json /
 *       已登记项目元数据）读取，绝不接受 HTTP 请求参数或工单正文注入路径、仓库、分支、地址或凭据；</li>
 *   <li>拒绝符号链接、超大文件、明文凭据字段与含认证信息的 URL；</li>
 *   <li>内部物理路径仅保留在服务端内存中，绝不写入展示名称、原因文案、接口响应或中文报告。</li>
 * </ul>
 */
final class ExternalReleaseSourceConfig {

  static final String SOURCE_TYPE_LOCAL_REPO = "readonly_local_repo";
  static final String SOURCE_TYPE_GIT_MIRROR = "readonly_git_mirror";

  static final String EVIDENCE_MODE_GITHUB_API = "github_api";
  static final String EVIDENCE_MODE_TRACKING_REF = "readonly_tracking_ref";
  static final String EVIDENCE_MODE_SNAPSHOT_FILE = "readonly_snapshot_file";

  static final String REASON_OK = "OK";
  static final String REASON_NOT_CONFIGURED = "NOT_CONFIGURED";
  static final String REASON_SOURCE_CONFLICT = "SOURCE_CONFLICT";
  static final String REASON_PERMISSION_DENIED = "PERMISSION_DENIED";
  static final String REASON_UNAVAILABLE = "UNAVAILABLE";
  static final String REASON_INVALID_CONFIG = "INVALID_CONFIG";

  private static final long MAX_CONFIG_BYTES = 256 * 1024L;
  private static final long MAX_SNAPSHOT_BYTES = 64 * 1024L;

  private static final Pattern REPOSITORY_RE =
      Pattern.compile("^[a-zA-Z0-9][\\w-]*/[a-zA-Z0-9][\\w.-]*$");
  private static final Pattern SAFE_REF_RE =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]{0,191}$");
  private static final Pattern SAFE_LABEL_RE =
      Pattern.compile("^[\\p{L}\\p{N}][\\p{L}\\p{N}._/: -]{0,79}$");
  private static final Pattern SHA40_RE = Pattern.compile("^[a-f0-9]{40}$");
  private static final Pattern AUTH_URL_RE = Pattern.compile("(?i)https?://[^/\\s:@]+:[^/\\s@]+@");
  private static final Set<String> FORBIDDEN_SECRET_KEYS =
      Set.of(
          "token",
          "accesstoken",
          "access_token",
          "refreshtoken",
          "refresh_token",
          "githubtoken",
          "github_token",
          "password",
          "passwd",
          "secret",
          "apikey",
          "api_key",
          "credential",
          "credentials",
          "authorization",
          "bearer",
          "privatekey",
          "private_key");

  private final ObjectMapper mapper;
  private final String configuredSourcesFile;
  private final Path externalRoot;

  ExternalReleaseSourceConfig(ObjectMapper mapper, String configuredSourcesFile, Path externalRoot) {
    this.mapper = mapper;
    this.configuredSourcesFile = configuredSourcesFile == null ? "" : configuredSourcesFile.trim();
    this.externalRoot = externalRoot;
  }

  record AuthoritativeMainlineProfile(
      boolean configured,
      boolean valid,
      String reasonCode,
      String displayName,
      String sourceType,
      Path repoPath,
      String targetRef,
      String shortBranch,
      long maxStaleSeconds,
      String declaredObservedAt,
      Path metadataFile,
      String detail) {}

  record RemoteReleaseTargetProfile(
      boolean configured,
      boolean valid,
      boolean targetAuthorized,
      String reasonCode,
      String displayName,
      String repository,
      String targetBranch,
      String evidenceMode,
      Path mirrorPath,
      String trackingRef,
      Path snapshotFile,
      long maxStaleSeconds,
      String declaredObservedAt,
      String detail,
      String warning) {}

  record ResolvedProjectSources(
      AuthoritativeMainlineProfile authoritativeMainline,
      RemoteReleaseTargetProfile remoteReleaseTarget,
      List<Path> internalPathsToRedact) {}

  record RemoteSnapshotData(
      boolean valid,
      String reasonCode,
      String repository,
      String targetBranch,
      String headSha,
      String observedAt,
      String detail) {}

  record FreshnessCheck(boolean known, boolean stale, String observedAt, long ageSeconds, String note) {}

  ResolvedProjectSources resolveForProject(
      String projectId,
      JsonNode projectJson,
      String devProfileRepo,
      String localOriginRepo,
      String localWorkbenchBranch) {
    FileLoadResult fileLoad = loadSourcesFileForProject(projectId);
    JsonNode fileEntry = fileLoad.projectNode();

    JsonNode projectAuthNode =
        projectJson != null && projectJson.path("authoritativeMainline").isObject()
            ? projectJson.path("authoritativeMainline")
            : null;
    JsonNode projectRemoteNode =
        projectJson != null && projectJson.path("remoteReleaseTarget").isObject()
            ? projectJson.path("remoteReleaseTarget")
            : null;

    JsonNode fileAuthNode =
        fileEntry != null && fileEntry.path("authoritativeMainline").isObject()
            ? fileEntry.path("authoritativeMainline")
            : null;
    JsonNode fileRemoteNode =
        fileEntry != null && fileEntry.path("remoteReleaseTarget").isObject()
            ? fileEntry.path("remoteReleaseTarget")
            : null;

    AuthoritativeMainlineProfile authProfile =
        resolveAuthoritativeProfile(fileLoad, fileAuthNode, projectAuthNode);
    RemoteReleaseTargetProfile remoteProfile =
        resolveRemoteProfile(
            fileLoad,
            fileRemoteNode,
            projectRemoteNode,
            projectJson,
            devProfileRepo,
            localOriginRepo,
            authProfile,
            localWorkbenchBranch);

    java.util.ArrayList<Path> redactPaths = new java.util.ArrayList<>();
    if (fileLoad.filePath() != null) redactPaths.add(fileLoad.filePath());
    if (authProfile.repoPath() != null) redactPaths.add(authProfile.repoPath());
    if (authProfile.metadataFile() != null) redactPaths.add(authProfile.metadataFile());
    if (remoteProfile.mirrorPath() != null) redactPaths.add(remoteProfile.mirrorPath());
    if (remoteProfile.snapshotFile() != null) redactPaths.add(remoteProfile.snapshotFile());

    return new ResolvedProjectSources(authProfile, remoteProfile, List.copyOf(redactPaths));
  }

  // ---------- 1. 权威只读主线解析 ----------

  private AuthoritativeMainlineProfile resolveAuthoritativeProfile(
      FileLoadResult fileLoad, JsonNode fileAuth, JsonNode projectAuth) {
    if (fileLoad.errorCode() != null && !fileLoad.errorCode().isEmpty() && projectAuth == null) {
      return invalidAuth(
          true,
          fileLoad.errorCode(),
          "authoritative-mainline",
          fileLoad.errorDetail());
    }
    if (fileAuth == null && projectAuth == null) {
      return new AuthoritativeMainlineProfile(
          false,
          false,
          REASON_NOT_CONFIGURED,
          "未配置独立权威主线",
          "",
          null,
          "",
          "",
          0L,
          "",
          null,
          "当前项目未配置独立的权威只读主线核验来源。");
    }

    if (containsForbiddenSecrets(fileAuth) || containsForbiddenSecrets(projectAuth)) {
      return invalidAuth(
          true,
          REASON_INVALID_CONFIG,
          "authoritative-mainline",
          "权威主线配置中包含禁止的凭据或敏感字段，已拒绝加载。");
    }

    if (fileAuth != null && projectAuth != null) {
      String locA = rawLocation(fileAuth);
      String locB = rawLocation(projectAuth);
      String refA = normalizeRef(rawTargetRef(fileAuth));
      String refB = normalizeRef(rawTargetRef(projectAuth));
      if ((!blank(locA) && !blank(locB) && !sameCanonicalPath(locA, locB))
          || (!blank(refA) && !blank(refB) && !refA.equals(refB))) {
        return invalidAuth(
            true,
            REASON_SOURCE_CONFLICT,
            sanitizeDisplayName(firstNonBlank(text(fileAuth, "displayName"), text(projectAuth, "displayName")), "authoritative-mainline"),
            "部署核验配置文件与已登记项目元数据中的权威主线来源指向冲突，已停止使用并报告来源冲突。");
      }
    }

    JsonNode primary = fileAuth != null ? fileAuth : projectAuth;
    String displayName =
        sanitizeDisplayName(text(primary, "displayName"), "authoritative-mainline");
    String sourceType = normalizeSourceType(text(primary, "sourceType"));
    String rawLoc = rawLocation(primary);
    String rawRef = rawTargetRef(primary);
    long maxStale = parseMaxStaleSeconds(primary.path("maxStaleSeconds"));
    String observedAt = text(primary, "observedAt").trim();
    String rawMetaFile = text(primary, "metadataFile").trim();

    if (blank(rawLoc)) {
      return invalidAuth(true, REASON_INVALID_CONFIG, displayName, "权威主线配置缺少只读仓库定位项。");
    }
    String normalizedRef = normalizeRef(rawRef);
    if (blank(normalizedRef)) {
      return invalidAuth(
          true, REASON_INVALID_CONFIG, displayName, "权威主线配置缺少合法的目标引用（targetRef）。");
    }
    if (!blank(observedAt) && parseInstantOrNull(observedAt) == null) {
      return invalidAuth(
          true, REASON_INVALID_CONFIG, displayName, "权威主线配置的观测时间（observedAt）格式非法。");
    }

    PathCheck dirCheck = resolveReadableDirectory(rawLoc, "权威只读主线仓库");
    if (!dirCheck.ok()) {
      return invalidAuth(true, dirCheck.reasonCode(), displayName, dirCheck.detail());
    }

    Path metaPath = null;
    if (!blank(rawMetaFile)) {
      PathCheck metaCheck = resolveReadableRegularFile(rawMetaFile, MAX_SNAPSHOT_BYTES, "权威主线元数据文件");
      if (metaCheck.ok()) {
        metaPath = metaCheck.path();
      }
    }

    return new AuthoritativeMainlineProfile(
        true,
        true,
        REASON_OK,
        displayName,
        sourceType,
        dirCheck.path(),
        normalizedRef,
        shortBranchOfRef(normalizedRef),
        maxStale,
        observedAt,
        metaPath,
        "已通过服务端受控配置加载权威只读主线来源（" + displayName + " · " + shortBranchOfRef(normalizedRef) + "）。");
  }

  private static AuthoritativeMainlineProfile invalidAuth(
      boolean configured, String reasonCode, String displayName, String detail) {
    return new AuthoritativeMainlineProfile(
        configured, false, reasonCode, displayName, "", null, "", "", 0L, "", null, detail);
  }

  // ---------- 2. 独立远端发布目标解析 ----------

  private RemoteReleaseTargetProfile resolveRemoteProfile(
      FileLoadResult fileLoad,
      JsonNode fileRemote,
      JsonNode projectRemote,
      JsonNode projectJson,
      String devProfileRepo,
      String localOriginRepo,
      AuthoritativeMainlineProfile authProfile,
      String localWorkbenchBranch) {
    if (fileLoad.errorCode() != null
        && !fileLoad.errorCode().isEmpty()
        && projectRemote == null
        && blank(legacyProjectRepo(projectJson))) {
      return invalidRemote(
          true, false, fileLoad.errorCode(), "release-remote", "", "", "", fileLoad.errorDetail(), "");
    }
    if (containsForbiddenSecrets(fileRemote) || containsForbiddenSecrets(projectRemote)) {
      return invalidRemote(
          true,
          false,
          REASON_INVALID_CONFIG,
          "release-remote",
          "",
          "",
          "",
          "远端发布目标配置中包含禁止的凭据或敏感字段，已拒绝加载。",
          "");
    }

    String fileRepo = fileRemote != null ? rawRemoteRepo(fileRemote) : "";
    String fileBranch = fileRemote != null ? rawRemoteBranch(fileRemote) : "";
    String projBlockRepo = projectRemote != null ? rawRemoteRepo(projectRemote) : "";
    String projBlockBranch = projectRemote != null ? rawRemoteBranch(projectRemote) : "";
    String legacyRepo = legacyProjectRepo(projectJson);
    String legacyBranch =
        firstNonBlank(
            text(projectJson, "remoteBranch"),
            text(projectJson, "releaseBranch"),
            text(projectJson, "remoteTargetBranch"));

    // 校验所有显式配置来源是否存在仓库冲突
    String explicitRepo = "";
    for (String candidate : List.of(fileRepo, projBlockRepo, legacyRepo, safe(devProfileRepo))) {
      if (blank(candidate)) continue;
      if (!REPOSITORY_RE.matcher(candidate).matches()) {
        return invalidRemote(
            true,
            false,
            REASON_INVALID_CONFIG,
            "release-remote",
            "",
            "",
            "",
            "项目登记的远端仓库标识格式非法，已拒绝发起远端核查。",
            "项目登记的远端仓库格式不合法，已跳过远端核查。");
      }
      if (blank(explicitRepo)) {
        explicitRepo = candidate;
      } else if (!explicitRepo.equalsIgnoreCase(candidate)) {
        return invalidRemote(
            true,
            false,
            REASON_SOURCE_CONFLICT,
            "release-remote",
            explicitRepo,
            "",
            "",
            "多处受控配置声明的远端目标仓库不一致，已阻断远端核查以防来源冲突。",
            "检测到受控配置中的远端目标仓库存在冲突，已停止远端核查。");
      }
    }

    // 若本地工作区存在 GitHub origin 且与显式登记目标冲突，同样报告来源冲突
    if (!blank(explicitRepo) && !blank(localOriginRepo) && !explicitRepo.equalsIgnoreCase(localOriginRepo)) {
      return invalidRemote(
          true,
          false,
          REASON_SOURCE_CONFLICT,
          "release-remote",
          explicitRepo,
          "",
          "",
          "本地仓库 origin 指向与项目登记远端目标仓库不一致，已阻断远端核查以防来源冲突。",
          "本地 Git origin 与项目登记仓库不一致，未执行远端查询。");
    }

    // 校验显式声明的远端目标分支是否存在冲突
    String explicitBranch = "";
    for (String candidate : List.of(fileBranch, projBlockBranch, legacyBranch)) {
      if (blank(candidate)) continue;
      String cleanBranch = stripRefsHeads(candidate);
      if (!isSafeBranch(cleanBranch)) {
        return invalidRemote(
            true,
            false,
            REASON_INVALID_CONFIG,
            "release-remote",
            explicitRepo,
            "",
            "",
            "远端发布目标分支名称非法，已拒绝发起远端核查。",
            "");
      }
      if (blank(explicitBranch)) {
        explicitBranch = cleanBranch;
      } else if (!explicitBranch.equals(cleanBranch)) {
        return invalidRemote(
            true,
            false,
            REASON_SOURCE_CONFLICT,
            "release-remote",
            explicitRepo,
            explicitBranch,
            "",
            "部署核验配置文件与项目元数据声明的远端目标分支不一致，已停止远端核查。",
            "检测到远端目标分支配置冲突，未执行远端查询。");
      }
    }

    JsonNode primaryRemote = fileRemote != null ? fileRemote : projectRemote;
    String displayName =
        sanitizeDisplayName(
            primaryRemote != null ? text(primaryRemote, "displayName") : "", "release-remote");
    String evidenceMode =
        normalizeEvidenceMode(primaryRemote != null ? text(primaryRemote, "evidenceMode") : "");
    long maxStale =
        primaryRemote != null ? parseMaxStaleSeconds(primaryRemote.path("maxStaleSeconds")) : 0L;
    String declaredObservedAt =
        primaryRemote != null ? text(primaryRemote, "observedAt").trim() : "";

    String effectiveRepo = firstNonBlank(explicitRepo, localOriginRepo);
    String effectiveBranch =
        firstNonBlank(
            explicitBranch,
            (authProfile != null && authProfile.valid()) ? authProfile.shortBranch() : "",
            localWorkbenchBranch);

    // 未配置任何远端发布目标（典型：隔离无远端工作副本且未在服务端配置 remoteReleaseTarget）
    boolean hasRemoteBlock = primaryRemote != null;
    if (!hasRemoteBlock && blank(effectiveRepo)) {
      return new RemoteReleaseTargetProfile(
          false,
          false,
          false,
          REASON_NOT_CONFIGURED,
          displayName,
          "",
          effectiveBranch,
          EVIDENCE_MODE_GITHUB_API,
          null,
          "",
          null,
          0L,
          "",
          "当前项目未配置独立的远端发布目标仓库与分支（且隔离工作副本无远端），无法核实远端推送状态。",
          "");
    }

    if (!blank(declaredObservedAt) && parseInstantOrNull(declaredObservedAt) == null) {
      return invalidRemote(
          true,
          false,
          REASON_INVALID_CONFIG,
          displayName,
          effectiveRepo,
          effectiveBranch,
          evidenceMode,
          "远端发布目标配置的观测时间（observedAt）格式非法。",
          "");
    }

    // 针对三种只读证据模式做专门校验
    if (EVIDENCE_MODE_SNAPSHOT_FILE.equals(evidenceMode)) {
      String rawSnap =
          primaryRemote != null
              ? firstNonBlank(text(primaryRemote, "snapshotFile"), text(primaryRemote, "evidenceSourceRef"))
              : "";
      if (blank(rawSnap)) {
        return invalidRemote(
            true,
            false,
            REASON_INVALID_CONFIG,
            displayName,
            effectiveRepo,
            effectiveBranch,
            evidenceMode,
            "远端只读快照模式缺少受控快照文件配置。",
            "");
      }
      PathCheck snapCheck = resolveReadableRegularFile(rawSnap, MAX_SNAPSHOT_BYTES, "远端只读快照文件");
      if (!snapCheck.ok()) {
        return invalidRemote(
            true,
            false,
            snapCheck.reasonCode(),
            displayName,
            effectiveRepo,
            effectiveBranch,
            evidenceMode,
            snapCheck.detail(),
            "");
      }
      return new RemoteReleaseTargetProfile(
          true,
          true,
          true,
          REASON_OK,
          displayName,
          effectiveRepo,
          effectiveBranch,
          evidenceMode,
          authProfile != null && authProfile.valid() ? authProfile.repoPath() : null,
          "",
          snapCheck.path(),
          maxStale,
          declaredObservedAt,
          "已配置受控只读远端快照证据源（" + displayName + "）。",
          "");
    }

    if (EVIDENCE_MODE_TRACKING_REF.equals(evidenceMode)) {
      String rawTrackRef =
          primaryRemote != null
              ? firstNonBlank(text(primaryRemote, "trackingRef"), text(primaryRemote, "evidenceSourceRef"))
              : "";
      String normalizedTrackRef = normalizeTrackingRef(rawTrackRef);
      if (blank(normalizedTrackRef)) {
        return invalidRemote(
            true,
            false,
            REASON_INVALID_CONFIG,
            displayName,
            effectiveRepo,
            effectiveBranch,
            evidenceMode,
            "远端只读追踪引用模式缺少合法的 trackingRef 配置。",
            "");
      }
      String rawMirror =
          primaryRemote != null
              ? firstNonBlank(text(primaryRemote, "mirrorPath"), text(primaryRemote, "locationRef"))
              : "";
      Path mirrorPath = null;
      if (!blank(rawMirror)) {
        PathCheck dirCheck = resolveReadableDirectory(rawMirror, "远端只读镜像仓库");
        if (!dirCheck.ok()) {
          return invalidRemote(
              true,
              false,
              dirCheck.reasonCode(),
              displayName,
              effectiveRepo,
              effectiveBranch,
              evidenceMode,
              dirCheck.detail(),
              "");
        }
        mirrorPath = dirCheck.path();
      } else if (authProfile != null && authProfile.valid()) {
        mirrorPath = authProfile.repoPath();
      } else {
        return invalidRemote(
            true,
            false,
            REASON_NOT_CONFIGURED,
            displayName,
            effectiveRepo,
            effectiveBranch,
            evidenceMode,
            "远端只读追踪引用模式需要可用的只读镜像仓库或权威只读主线来源。",
            "");
      }
      return new RemoteReleaseTargetProfile(
          true,
          true,
          true,
          REASON_OK,
          displayName,
          effectiveRepo,
          effectiveBranch,
          evidenceMode,
          mirrorPath,
          normalizedTrackRef,
          null,
          maxStale,
          declaredObservedAt,
          "已配置受控只读远端追踪引用证据源（" + displayName + "）。",
          "");
    }

    // 默认 github_api 模式：需要合规的 owner/repo 与安全目标分支
    if (blank(effectiveRepo) || !REPOSITORY_RE.matcher(effectiveRepo).matches()) {
      return invalidRemote(
          hasRemoteBlock,
          false,
          hasRemoteBlock ? REASON_INVALID_CONFIG : REASON_NOT_CONFIGURED,
          displayName,
          "",
          effectiveBranch,
          EVIDENCE_MODE_GITHUB_API,
          "当前项目未登记合法的单一远端目标仓库（owner/repo），无法执行远端只读核查。",
          "");
    }
    if (blank(effectiveBranch) || !isSafeBranch(effectiveBranch)) {
      return invalidRemote(
          true,
          false,
          REASON_INVALID_CONFIG,
          displayName,
          effectiveRepo,
          "",
          EVIDENCE_MODE_GITHUB_API,
          "远端目标分支缺失或格式非法，无法执行远端只读核查。",
          "");
    }
    return new RemoteReleaseTargetProfile(
        true,
        true,
        true,
        REASON_OK,
        displayName,
        effectiveRepo,
        effectiveBranch,
        EVIDENCE_MODE_GITHUB_API,
        null,
        "",
        null,
        maxStale,
        declaredObservedAt,
        "已登记远端发布目标 " + effectiveRepo + " @ " + effectiveBranch + "。",
        "");
  }

  private static RemoteReleaseTargetProfile invalidRemote(
      boolean configured,
      boolean targetAuthorized,
      String reasonCode,
      String displayName,
      String repository,
      String targetBranch,
      String evidenceMode,
      String detail,
      String warning) {
    return new RemoteReleaseTargetProfile(
        configured,
        false,
        targetAuthorized,
        reasonCode,
        displayName,
        repository,
        targetBranch,
        evidenceMode,
        null,
        "",
        null,
        0L,
        "",
        detail,
        warning);
  }

  // ---------- 3. 只读快照文件与新鲜度核验 ----------

  RemoteSnapshotData readSnapshotFile(RemoteReleaseTargetProfile profile) {
    if (profile == null || profile.snapshotFile() == null) {
      return new RemoteSnapshotData(false, REASON_NOT_CONFIGURED, "", "", "", "", "未配置远端快照文件。");
    }
    Path file = profile.snapshotFile();
    try {
      if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        return new RemoteSnapshotData(false, REASON_INVALID_CONFIG, "", "", "", "", "远端快照不是受控普通文件。");
      }
      if (!Files.isReadable(file)) {
        return new RemoteSnapshotData(false, REASON_PERMISSION_DENIED, "", "", "", "", "缺少读取远端只读快照文件的权限。");
      }
      if (Files.size(file) > MAX_SNAPSHOT_BYTES) {
        return new RemoteSnapshotData(false, REASON_INVALID_CONFIG, "", "", "", "", "远端快照文件超出大小上限。");
      }
      JsonNode doc = mapper.readTree(Files.readAllBytes(file));
      if (doc == null || !doc.isObject() || containsForbiddenSecrets(doc)) {
        return new RemoteSnapshotData(false, REASON_INVALID_CONFIG, "", "", "", "", "远端快照文件格式非法或包含敏感字段。");
      }
      String snapRepo = firstNonBlank(text(doc, "repository"), text(doc, "targetRepo"), text(doc, "repo"));
      String snapBranch =
          stripRefsHeads(firstNonBlank(text(doc, "targetBranch"), text(doc, "branch"), text(doc, "ref")));
      String headSha =
          firstNonBlank(text(doc, "headSha"), text(doc, "commitSha"), text(doc, "sha"))
              .toLowerCase(Locale.ROOT);
      String observedAt =
          firstNonBlank(text(doc, "observedAt"), text(doc, "syncedAt"), text(doc, "capturedAt"));
      if (blank(observedAt)) {
        FileTime ft = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS);
        if (ft != null) observedAt = ft.toInstant().toString();
      }
      if (!SHA40_RE.matcher(headSha).matches()) {
        return new RemoteSnapshotData(false, REASON_INVALID_CONFIG, snapRepo, snapBranch, "", observedAt, "远端快照缺少有效的 40 位提交哈希。");
      }
      if (!blank(profile.repository())
          && !blank(snapRepo)
          && !profile.repository().equalsIgnoreCase(snapRepo)) {
        return new RemoteSnapshotData(
            false,
            REASON_SOURCE_CONFLICT,
            snapRepo,
            snapBranch,
            headSha,
            observedAt,
            "远端快照中的目标仓库与项目登记远端仓库不一致（来源冲突）。");
      }
      if (!blank(profile.targetBranch())
          && !blank(snapBranch)
          && !profile.targetBranch().equals(snapBranch)) {
        return new RemoteSnapshotData(
            false,
            REASON_SOURCE_CONFLICT,
            snapRepo,
            snapBranch,
            headSha,
            observedAt,
            "远端快照中的目标分支与项目登记远端分支不一致（来源冲突）。");
      }
      return new RemoteSnapshotData(
          true,
          REASON_OK,
          firstNonBlank(snapRepo, profile.repository()),
          firstNonBlank(snapBranch, profile.targetBranch()),
          headSha,
          observedAt,
          "已从受控只读远端快照读取目标分支 HEAD。");
    } catch (AccessDeniedException e) {
      return new RemoteSnapshotData(false, REASON_PERMISSION_DENIED, "", "", "", "", "缺少读取远端只读快照文件的权限。");
    } catch (Exception e) {
      return new RemoteSnapshotData(false, REASON_UNAVAILABLE, "", "", "", "", "远端只读快照文件读取或解析失败。");
    }
  }

  String resolveObservedTimestamp(
      String declaredObservedAt, Path metadataFile, Path gitRepoPath, String refName) {
    if (!blank(declaredObservedAt) && parseInstantOrNull(declaredObservedAt) != null) {
      return declaredObservedAt;
    }
    if (metadataFile != null) {
      try {
        if (!Files.isSymbolicLink(metadataFile)
            && Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS)
            && Files.size(metadataFile) <= MAX_SNAPSHOT_BYTES) {
          JsonNode doc = mapper.readTree(Files.readAllBytes(metadataFile));
          if (doc != null && doc.isObject() && !containsForbiddenSecrets(doc)) {
            String ts =
                firstNonBlank(text(doc, "observedAt"), text(doc, "syncedAt"), text(doc, "updatedAt"));
            if (parseInstantOrNull(ts) != null) {
              return ts;
            }
          }
        }
      } catch (Exception ignored) {
      }
    }
    if (gitRepoPath != null) {
      Path gitDir = resolveGitDirStatic(gitRepoPath);
      if (gitDir != null) {
        Instant best = null;
        if (!blank(refName) && !refName.contains("..")) {
          best = newerOf(best, fileMtimeOrNull(gitDir.resolve(refName)));
        }
        best = newerOf(best, fileMtimeOrNull(gitDir.resolve("FETCH_HEAD")));
        best = newerOf(best, fileMtimeOrNull(gitDir.resolve("packed-refs")));
        best = newerOf(best, fileMtimeOrNull(gitDir.resolve("HEAD")));
        if (best != null) {
          return best.toString();
        }
      }
    }
    return "";
  }

  static FreshnessCheck checkFreshness(String observedAtIso, long maxStaleSeconds, Instant now) {
    Instant obs = parseInstantOrNull(observedAtIso);
    if (obs == null) {
      if (maxStaleSeconds > 0L) {
        return new FreshnessCheck(false, true, "", -1L, "缺少可核验的观测时间戳，无法证明证据仍在有效期内。");
      }
      return new FreshnessCheck(false, false, "", -1L, "未配置新鲜度阈值。");
    }
    long age = Math.max(0L, Duration.between(obs, now).getSeconds());
    if (maxStaleSeconds > 0L && age > maxStaleSeconds) {
      return new FreshnessCheck(
          true,
          true,
          obs.toString(),
          age,
          "证据观测时间已超过新鲜度阈值（已滞后 " + age + " 秒，上限 " + maxStaleSeconds + " 秒）。");
    }
    return new FreshnessCheck(
        true,
        false,
        obs.toString(),
        age,
        maxStaleSeconds > 0L ? "证据在新鲜度有效期内（滞后 " + age + " 秒）。" : "已记录证据观测时间。");
  }

  // ---------- 4. 配置文件加载与安全校验 ----------

  private record FileLoadResult(
      Path filePath, JsonNode projectNode, String errorCode, String errorDetail) {}

  private FileLoadResult loadSourcesFileForProject(String projectId) {
    Path file = null;
    boolean explicit = !blank(configuredSourcesFile);
    if (explicit) {
      try {
        Path p = Paths.get(configuredSourcesFile);
        if (!p.isAbsolute()) {
          return new FileLoadResult(null, null, REASON_INVALID_CONFIG, "部署核验来源配置文件必须使用绝对路径。");
        }
        file = p;
      } catch (Exception e) {
        return new FileLoadResult(null, null, REASON_INVALID_CONFIG, "部署核验来源配置文件路径格式无效。");
      }
    } else if (externalRoot != null) {
      Path candidate = externalRoot.resolve("release-sources.json");
      if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
        file = candidate;
      }
    }

    if (file == null) {
      return new FileLoadResult(null, null, "", "");
    }
    try {
      if (Files.isSymbolicLink(file)) {
        return new FileLoadResult(file, null, REASON_INVALID_CONFIG, "拒绝加载符号链接形式的核验来源配置文件。");
      }
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        if (explicit) {
          return new FileLoadResult(file, null, REASON_UNAVAILABLE, "指定的部署核验来源配置文件不存在。");
        }
        return new FileLoadResult(null, null, "", "");
      }
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        return new FileLoadResult(file, null, REASON_INVALID_CONFIG, "核验来源配置目标不是普通文件。");
      }
      if (!Files.isReadable(file)) {
        return new FileLoadResult(file, null, REASON_PERMISSION_DENIED, "缺少读取部署核验来源配置文件的权限。");
      }
      Path real = file.toRealPath();
      if (!explicit && externalRoot != null && !real.startsWith(externalRoot)) {
        return new FileLoadResult(real, null, REASON_INVALID_CONFIG, "默认核验来源配置文件越界。");
      }
      if (Files.size(real) > MAX_CONFIG_BYTES) {
        return new FileLoadResult(real, null, REASON_INVALID_CONFIG, "核验来源配置文件超过允许大小上限。");
      }
      JsonNode root = mapper.readTree(Files.readAllBytes(real));
      if (root == null || !root.isObject()) {
        return new FileLoadResult(real, null, REASON_INVALID_CONFIG, "核验来源配置文件不是合法 JSON 对象。");
      }
      JsonNode projects = root.path("projects").isObject() ? root.path("projects") : root;
      JsonNode entry = projects.path(projectId);
      if (entry != null && entry.isObject()) {
        return new FileLoadResult(real, entry, "", "");
      }
      return new FileLoadResult(real, null, "", "");
    } catch (AccessDeniedException e) {
      return new FileLoadResult(file, null, REASON_PERMISSION_DENIED, "缺少读取部署核验来源配置文件的权限。");
    } catch (Exception e) {
      return new FileLoadResult(file, null, REASON_INVALID_CONFIG, "部署核验来源配置文件无法解析。");
    }
  }

  private record PathCheck(boolean ok, Path path, String reasonCode, String detail) {}

  private static PathCheck resolveReadableDirectory(String rawPath, String roleLabel) {
    try {
      Path p = Paths.get(rawPath.trim());
      if (!p.isAbsolute()) {
        return new PathCheck(false, null, REASON_INVALID_CONFIG, roleLabel + "配置必须为绝对路径。");
      }
      if (!Files.exists(p)) {
        // 检查父目录是否因权限不可见
        Path parent = p.getParent();
        if (parent != null && Files.exists(parent) && !Files.isReadable(parent)) {
          return new PathCheck(false, null, REASON_PERMISSION_DENIED, "缺少访问" + roleLabel + "的权限。");
        }
        return new PathCheck(false, null, REASON_UNAVAILABLE, roleLabel + "不可访问或不存在。");
      }
      Path real = p.toRealPath();
      if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
        return new PathCheck(false, real, REASON_INVALID_CONFIG, roleLabel + "不是有效目录。");
      }
      if (!Files.isReadable(real)) {
        return new PathCheck(false, real, REASON_PERMISSION_DENIED, "缺少读取" + roleLabel + "的权限。");
      }
      return new PathCheck(true, real, REASON_OK, "");
    } catch (AccessDeniedException e) {
      return new PathCheck(false, null, REASON_PERMISSION_DENIED, "缺少访问" + roleLabel + "的权限。");
    } catch (Exception e) {
      return new PathCheck(false, null, REASON_UNAVAILABLE, roleLabel + "不可访问。");
    }
  }

  private static PathCheck resolveReadableRegularFile(String rawPath, long maxBytes, String roleLabel) {
    try {
      Path p = Paths.get(rawPath.trim());
      if (!p.isAbsolute()) {
        return new PathCheck(false, null, REASON_INVALID_CONFIG, roleLabel + "配置必须为绝对路径。");
      }
      if (Files.isSymbolicLink(p)) {
        return new PathCheck(false, null, REASON_INVALID_CONFIG, roleLabel + "不能是符号链接。");
      }
      if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
        Path parent = p.getParent();
        if (parent != null && Files.exists(parent) && !Files.isReadable(parent)) {
          return new PathCheck(false, null, REASON_PERMISSION_DENIED, "缺少访问" + roleLabel + "的权限。");
        }
        return new PathCheck(false, null, REASON_UNAVAILABLE, roleLabel + "不存在或不可访问。");
      }
      if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
        return new PathCheck(false, null, REASON_INVALID_CONFIG, roleLabel + "不是普通文件。");
      }
      if (!Files.isReadable(p)) {
        return new PathCheck(false, p, REASON_PERMISSION_DENIED, "缺少读取" + roleLabel + "的权限。");
      }
      Path real = p.toRealPath();
      if (Files.size(real) > maxBytes) {
        return new PathCheck(false, real, REASON_INVALID_CONFIG, roleLabel + "超过大小上限。");
      }
      return new PathCheck(true, real, REASON_OK, "");
    } catch (AccessDeniedException e) {
      return new PathCheck(false, null, REASON_PERMISSION_DENIED, "缺少读取" + roleLabel + "的权限。");
    } catch (Exception e) {
      return new PathCheck(false, null, REASON_UNAVAILABLE, roleLabel + "不可访问。");
    }
  }

  private static Path resolveGitDirStatic(Path repoPath) {
    try {
      if (Files.isRegularFile(repoPath.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)
          && Files.isDirectory(repoPath.resolve("objects"), LinkOption.NOFOLLOW_LINKS)) {
        return repoPath;
      }
      Path dotGit = repoPath.resolve(".git");
      if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) {
        return dotGit;
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  private static Instant fileMtimeOrNull(Path p) {
    try {
      if (p != null && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
        return Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toInstant();
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  private static Instant newerOf(Instant a, Instant b) {
    if (a == null) return b;
    if (b == null) return a;
    return b.isAfter(a) ? b : a;
  }

  private static boolean containsForbiddenSecrets(JsonNode node) {
    if (node == null || node.isNull()) return false;
    if (node.isObject()) {
      Iterator<Map.Entry<String, JsonNode>> it = node.fields();
      while (it.hasNext()) {
        Map.Entry<String, JsonNode> e = it.next();
        String keyNorm = e.getKey() == null ? "" : e.getKey().trim().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_SECRET_KEYS.contains(keyNorm)) {
          return true;
        }
        if (containsForbiddenSecrets(e.getValue())) {
          return true;
        }
      }
    } else if (node.isArray()) {
      for (JsonNode child : node) {
        if (containsForbiddenSecrets(child)) return true;
      }
    } else if (node.isTextual()) {
      String val = node.asText("");
      if (AUTH_URL_RE.matcher(val).find()) return true;
      if (!SecretRedactor.redact(val).equals(val)) return true;
    }
    return false;
  }

  private static boolean sameCanonicalPath(String a, String b) {
    try {
      return Paths.get(a.trim()).toRealPath().equals(Paths.get(b.trim()).toRealPath());
    } catch (Exception e) {
      return Paths.get(a.trim()).normalize().equals(Paths.get(b.trim()).normalize());
    }
  }

  private static String rawLocation(JsonNode node) {
    return firstNonBlank(text(node, "locationRef"), text(node, "repoPath"), text(node, "gitDir"));
  }

  private static String rawTargetRef(JsonNode node) {
    return firstNonBlank(text(node, "targetRef"), text(node, "targetBranch"), text(node, "branch"));
  }

  private static String rawRemoteRepo(JsonNode node) {
    return firstNonBlank(text(node, "repository"), text(node, "targetRepo"), text(node, "targetRepoLabel"));
  }

  private static String rawRemoteBranch(JsonNode node) {
    return firstNonBlank(text(node, "targetBranch"), text(node, "branch"));
  }

  private static String legacyProjectRepo(JsonNode projectJson) {
    return firstNonBlank(
        text(projectJson, "repository"),
        text(projectJson, "githubRepository"),
        text(projectJson, "githubRepo"),
        text(projectJson, "remoteRepo"));
  }

  private static String normalizeSourceType(String raw) {
    String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    if (SOURCE_TYPE_GIT_MIRROR.equals(s)) return SOURCE_TYPE_GIT_MIRROR;
    return SOURCE_TYPE_LOCAL_REPO;
  }

  private static String normalizeEvidenceMode(String raw) {
    String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    if (EVIDENCE_MODE_TRACKING_REF.equals(s)) return EVIDENCE_MODE_TRACKING_REF;
    if (EVIDENCE_MODE_SNAPSHOT_FILE.equals(s)) return EVIDENCE_MODE_SNAPSHOT_FILE;
    return EVIDENCE_MODE_GITHUB_API;
  }

  static String normalizeRef(String raw) {
    if (blank(raw)) return "";
    String s = raw.trim();
    if (!SAFE_REF_RE.matcher(s).matches()
        || s.contains("..")
        || s.endsWith(".lock")
        || s.endsWith("/")
        || s.contains("//")
        || s.contains("@{")) {
      return "";
    }
    if (s.startsWith("refs/heads/") || s.startsWith("refs/remotes/") || s.startsWith("refs/tags/")) {
      return s;
    }
    if (s.startsWith("refs/")) {
      return "";
    }
    return "refs/heads/" + s;
  }

  static String normalizeTrackingRef(String raw) {
    if (blank(raw)) return "";
    String s = raw.trim();
    if (!SAFE_REF_RE.matcher(s).matches()
        || s.contains("..")
        || s.endsWith(".lock")
        || s.endsWith("/")
        || s.contains("//")
        || s.contains("@{")) {
      return "";
    }
    if (s.startsWith("refs/remotes/") || s.startsWith("refs/heads/")) {
      return s;
    }
    return "";
  }

  static String shortBranchOfRef(String ref) {
    if (blank(ref)) return "";
    if (ref.startsWith("refs/heads/")) return ref.substring("refs/heads/".length());
    if (ref.startsWith("refs/remotes/")) {
      String rest = ref.substring("refs/remotes/".length());
      int slash = rest.indexOf('/');
      return slash > 0 && slash + 1 < rest.length() ? rest.substring(slash + 1) : rest;
    }
    return ref;
  }

  private static String stripRefsHeads(String raw) {
    if (blank(raw)) return "";
    String s = raw.trim();
    return s.startsWith("refs/heads/") ? s.substring("refs/heads/".length()) : s;
  }

  private static boolean isSafeBranch(String branch) {
    return !blank(branch)
        && SAFE_REF_RE.matcher(branch).matches()
        && !branch.contains("..")
        && !branch.endsWith(".lock")
        && !branch.endsWith("/")
        && !branch.contains("//")
        && !branch.contains("@{");
  }

  private static String sanitizeDisplayName(String raw, String fallback) {
    if (blank(raw)) return fallback;
    String trimmed = raw.trim();
    if (trimmed.contains("\\")
        || trimmed.startsWith("/")
        || trimmed.contains("/Users/")
        || trimmed.contains("/home/")
        || !SAFE_LABEL_RE.matcher(trimmed).matches()) {
      return fallback;
    }
    return trimmed;
  }

  private static long parseMaxStaleSeconds(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) return 0L;
    long v = node.asLong(0L);
    return v > 0L ? v : 0L;
  }

  static Instant parseInstantOrNull(String iso) {
    if (blank(iso)) return null;
    try {
      return Instant.parse(iso.trim());
    } catch (Exception ignored) {
      return null;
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
}
