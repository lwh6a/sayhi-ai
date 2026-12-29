package dev.sayhi.agent.hub.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 只读 CLI 私有目录并写 decisions/。不持有模型调度能力，不提供任意文件读取、控制命令或代批接口，
 * 不写内部工单。审批只记录外部意见。
 */
@Service
public class ExternalHubService {

  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Pattern UUID_RE =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
  private static final Pattern EVENT_FILE = Pattern.compile("^[a-f0-9]{32}\\.json$");
  private static final Pattern ARTIFACT_FILE = Pattern.compile("^[a-f0-9]{64}\\.(diff|json|md)$");
  private static final Pattern DECISION_FILE = Pattern.compile("^[0-9a-f]{64}\\.json$");
  private static final int MAX_ARCHIVE_REASON_LENGTH = 300;
  private static final List<String> STAGES = List.of("design", "develop", "review");
  private static final Set<String> EVENT_TYPES =
      Set.of("meta", "message", "tool", "step", "terminal", "file", "handoff", "review");
  private static final ExternalHubModels.EventView SKIPPED_EVENT =
      new ExternalHubModels.EventView(
          "", "", "", "", "", "", "", "", "", null, "", false, "", "", "", "");

  private final ObjectMapper mapper;
  private final String mode;
  private final String dir;
  private final String projectId;
  private final boolean extraProjectsConfigured;
  private final Set<String> extraProjectIds;
  private final long maxFileBytes;
  private final int maxEvents;
  private final int maxDiffLines;
  private final Path root;
  private final ExternalInboxArchiveStore archiveStore;
  private final ExternalBudgetStore budgetStore;
  private final Map<String, Map<String, ExternalHubModels.EventView>> eventCache = new ConcurrentHashMap<>();
  private final Map<String, PatchStat> patchStatCache = new ConcurrentHashMap<>();
  private final ThreadLocal<Boolean> eventsTruncated = new ThreadLocal<>();

  private record PatchStat(
      String sha256, int files, int adds, int dels, boolean truncated, List<String> sampleFiles) {}

  public ExternalHubService(
      ObjectMapper mapper,
      String mode,
      String dir,
      String projectId,
      long maxFileBytes,
      int maxEvents,
      int maxDiffLines) {
    this(mapper, mode, dir, projectId, "", maxFileBytes, maxEvents, maxDiffLines);
  }

  @Autowired
  public ExternalHubService(
      ObjectMapper mapper,
      @Value("${sayhi.hub.mode:off}") String mode,
      @Value("${SAYHI_EXTERNAL_DIR:}") String dir,
      @Value("${sayhi.hub.project-id:}") String projectId,
      @Value("${sayhi.hub.external.extra-projects:${SAYHI_EXTERNAL_EXTRA_PROJECTS:}}")
          String extraProjects,
      @Value("${sayhi.hub.max-file-bytes:2097152}") long maxFileBytes,
      @Value("${sayhi.hub.max-events:5000}") int maxEvents,
      @Value("${sayhi.hub.max-diff-lines:200000}") int maxDiffLines) {
    this.mapper = mapper;
    this.mode = mode == null ? "off" : mode.trim();
    this.dir = dir == null ? "" : dir.trim();
    this.projectId = projectId == null ? "" : projectId.trim();
    this.extraProjectsConfigured = extraProjects != null && !extraProjects.isBlank();
    this.extraProjectIds = parseExtraProjects(extraProjects);
    this.maxFileBytes = maxFileBytes;
    this.maxEvents = maxEvents;
    this.maxDiffLines = maxDiffLines;
    Path resolved = null;
    if ("standalone".equalsIgnoreCase(this.mode) && !this.dir.isEmpty()) {
      try {
        resolved = Paths.get(this.dir).toRealPath();
      } catch (IOException e) {
        resolved = null;
      }
    }
    this.root = resolved;
    this.archiveStore = new ExternalInboxArchiveStore(this.root, this.mapper, this.maxFileBytes);
    this.budgetStore = new ExternalBudgetStore(this.root, this.mapper, this.maxFileBytes);
  }

  private static Set<String> parseExtraProjects(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> out = new LinkedHashSet<>();
    for (String part : raw.split(",")) {
      String id = part == null ? "" : part.trim();
      if (!id.isEmpty() && ID.matcher(id).matches()) {
        out.add(id);
      }
    }
    return Set.copyOf(out);
  }

  private boolean isProjectAllowed(String pid) {
    if (pid == null || !ID.matcher(pid).matches()) {
      return false;
    }
    if (projectId.isEmpty() && !extraProjectsConfigured) {
      return true;
    }
    return (!projectId.isEmpty() && projectId.equals(pid)) || extraProjectIds.contains(pid);
  }

  public boolean isEnabled() {
    return root != null;
  }

  Path root() {
    return root;
  }

  String primaryProjectId() {
    return projectId;
  }

  boolean isPrimaryProject(String pid) {
    return !projectId.isBlank() && projectId.equals(pid);
  }

  boolean isExtraProject(String pid) {
    return pid != null && extraProjectIds.contains(pid);
  }

  static boolean isExplicitReadOnlyProject(JsonNode projectJson) {
    if (projectJson == null) {
      return false;
    }
    return projectJson.path("historical").asBoolean(false)
        || projectJson.path("archived").asBoolean(false)
        || projectJson.path("readOnly").asBoolean(false);
  }

  boolean isReadOnlyProject(String pid, JsonNode projectJson, String autonomyAllowedProject) {
    if (isExplicitReadOnlyProject(projectJson)) {
      return true;
    }
    if (isExtraProject(pid) && !isPrimaryProject(pid)) {
      return true;
    }
    if (!projectId.isBlank() && !projectId.equals(pid)) {
      return true;
    }
    if (autonomyAllowedProject != null
        && !autonomyAllowedProject.isBlank()
        && !autonomyAllowedProject.equals(pid)) {
      return true;
    }
    return false;
  }

  JsonNode readRawAutonomyState(String pid, String rid) {
    if (root == null) {
      return null;
    }
    try {
      JsonNode n = readJson(safeResolve("autonomy", "state", pid, rid + ".json"));
      if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
        return null;
      }
      return n;
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  JsonNode readManifestReadOnly(String pid, String rid) {
    if (root == null) {
      return null;
    }
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      JsonNode m = readJson(safeChild(runDir, "manifest.json"));
      checkOwnership(m, pid, rid);
      return m;
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  ExternalHubModels.RunDetail withRecovery(
      ExternalHubModels.RunDetail base, ExternalHubModels.RecoveryView recovery) {
    return withRecoveryAndBudget(base, recovery, base == null ? null : base.budget());
  }

  ExternalHubModels.RunDetail withRecoveryAndBudget(
      ExternalHubModels.RunDetail base,
      ExternalHubModels.RecoveryView recovery,
      ExternalHubModels.BudgetSnapshot budget) {
    if (base == null) {
      return null;
    }
    return new ExternalHubModels.RunDetail(
        base.project(),
        base.run(),
        base.brief(),
        base.stages(),
        base.events(),
        base.artifacts(),
        base.diff(),
        base.review(),
        base.gate(),
        base.decisions(),
        base.cursor(),
        base.url(),
        base.eventsTotal(),
        base.usage(),
        base.autonomy(),
        base.waitingOn(),
        recovery,
        budget,
        base.readOnlyProject());
  }

  boolean isAllowedProject(String pid) {
    return isProjectAllowed(pid);
  }

  void requireQueueProjectAccess(String filterPid) {
    requireEnabled();
    String trimmed = filterPid == null ? "" : filterPid.trim();
    if (!trimmed.isEmpty()) {
      checkProjectAccess(trimmed);
    }
  }

  Optional<JsonNode> readProjectRecord(String pid) {
    if (root == null || pid == null || !ID.matcher(pid).matches()) {
      return Optional.empty();
    }
    try {
      Path projectsDir = safeResolve("projects");
      Path file = safeChild(projectsDir, pid + ".json");
      return Optional.of(readJson(file));
    } catch (RuntimeException ignored) {
      return Optional.empty();
    }
  }

  public String reason() {
    if (root != null) {
      return "已启用";
    }
    if (!"standalone".equalsIgnoreCase(mode)) {
      return "sayhi.hub.mode 不是 standalone";
    }
    if (dir.isEmpty()) {
      return "未设置 SAYHI_EXTERNAL_DIR";
    }
    return "SAYHI_EXTERNAL_DIR 不可用";
  }

  private void requireEnabled() {
    if (root == null) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "外部执行未启用");
    }
  }

  private void checkProjectAccess(String pid) {
    if (pid == null || !ID.matcher(pid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法项目标识");
    }
    if (!isProjectAllowed(pid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "该项目未在当前外部工作台授权范围内");
    }
  }

  /** 逐段校验标识、拒绝符号链接、解析真实路径并确认未越界。 */
  private Path safeResolve(String... parts) {
    Path p = root;
    for (String s : parts) {
      if (s == null || !ID.matcher(s).matches()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法标识");
      }
      p = p.resolve(s);
      try {
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
            && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
        }
      } catch (IOException e) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "路径不可访问");
      }
    }
    Path real;
    try {
      real = p.toRealPath();
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "路径不存在");
    }
    if (!real.startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    return real;
  }

  /** 校验已解析目录下的子项：拒绝符号链接，且真实路径不得越界。 */
  private Path safeChild(Path parent, String name) {
    Path p = parent.resolve(name);
    try {
      if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
          && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
      }
      Path real = p.toRealPath();
      if (!real.startsWith(root)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
      }
      return real;
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "路径不存在");
    }
  }

  /** 逐段创建目录并拒绝符号链接，仅用于写入决定目录。 */
  private Path safeResolveCreate(String... parts) {
    Path p = root;
    for (String s : parts) {
      if (s == null || !ID.matcher(s).matches()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法标识");
      }
      p = p.resolve(s);
      try {
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
            && Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isSymbolicLink()) {
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "拒绝符号链接");
        }
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
          Files.createDirectory(p);
        }
      } catch (IOException e) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "路径不可访问");
      }
    }
    Path real;
    try {
      real = p.toRealPath();
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "路径不可访问");
    }
    if (!real.startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界访问");
    }
    return real;
  }

  /** 清单必须属于所请求的项目与运行。 */
  private static void checkOwnership(JsonNode m, String pid, String rid) {
    String mp = text(m, "projectId");
    if (!mp.isEmpty() && !mp.equals(pid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "清单不属于该项目");
    }
    String mr = text(m, "runId");
    if (!mr.isEmpty() && !mr.equals(rid)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "清单不属于该运行");
    }
  }

  private byte[] readBytes(Path f) {
    try {
      if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "不是普通文件");
      }
      if (Files.size(f) > maxFileBytes) {
        throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "文件过大");
      }
      return Files.readAllBytes(f);
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "读取失败");
    }
  }

  private JsonNode readJson(Path f) {
    try {
      return mapper.readTree(new String(readBytes(f), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "JSON 无法解析");
    }
  }

  private static String text(JsonNode n, String field) {
    return n == null ? "" : n.path(field).asText("");
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "摘要算法不可用");
    }
  }

  private static ExternalHubModels.TokenView tokens(JsonNode n) {
    if (n == null || n.isMissingNode() || n.isNull()) {
      return new ExternalHubModels.TokenView(false, 0, 0, 0, 0, 0, false, "用量未知");
    }
    return new ExternalHubModels.TokenView(
        n.path("known").asBoolean(false),
        n.path("total").asLong(0),
        n.path("input").asLong(0),
        n.path("output").asLong(0),
        n.path("cacheRead").asLong(0),
        n.path("cacheCreation").asLong(0),
        n.path("cacheIncluded").asBoolean(false),
        n.path("note").asText(""));
  }

  // ---------- 列表 ----------

  public List<ExternalHubModels.ProjectView> listProjects() {
    requireEnabled();
    List<ExternalHubModels.ProjectView> out = new ArrayList<>();
    Path dirPath;
    try {
      dirPath = safeResolve("projects");
    } catch (ResponseStatusException e) {
      return out;
    }
    if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
      return out;
    }
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath, "*.json")) {
      for (Path f : ds) {
        String fileName = f.getFileName().toString();
        String id = fileName.substring(0, fileName.length() - ".json".length());
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        if (!isProjectAllowed(id)) {
          continue;
        }
        try {
          JsonNode n = readJson(safeChild(dirPath, fileName));
          out.add(new ExternalHubModels.ProjectView(id, text(n, "name"), text(n, "externalId")));
        } catch (RuntimeException ignored) {
          // 单个损坏文件不影响其它项目
        }
      }
    } catch (IOException e) {
      return out;
    }
    out.sort(Comparator.comparing(ExternalHubModels.ProjectView::projectId));
    return out;
  }

  public List<ExternalHubModels.RunSummary> listRuns(String pid) {
    requireEnabled();
    checkProjectAccess(pid);
    List<ExternalHubModels.RunSummary> out = new ArrayList<>();
    Path runsDir;
    try {
      runsDir = safeResolve("projects", pid, "runs");
    } catch (ResponseStatusException e) {
      return out;
    }
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
      for (Path f : ds) {
        String rid = f.getFileName().toString();
        if (!ID.matcher(rid).matches() || !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        try {
          JsonNode m = readJson(safeChild(f, "manifest.json"));
          checkOwnership(m, pid, rid);
          Bundle bundle = review(f, m, null, false, true);
          List<ExternalHubModels.DecisionView> decisionViews =
              decisions(
                  pid,
                  rid,
                  bundle.gate().patchSha256(),
                  bundle.gate().reviewSha256(),
                  bundle.gate().ready());
          String decidedState = decisionState(decisionViews);
          List<ExternalHubModels.StageView> stages =
              deriveStages(
                  m,
                  List.of(),
                  List.of(),
                  currentReviewPassed(bundle),
                  currentReviewChanges(bundle));
          String state = runState(m, bundle, decidedState, stages, null);
          out.add(summary(pid, rid, m, state, text(m, "currentStage")));
        } catch (RuntimeException ignored) {
          // 忽略损坏的 run
        }
      }
    } catch (IOException e) {
      return out;
    }
    out.sort(Comparator.comparing(ExternalHubModels.RunSummary::createdAt).reversed());
    return out;
  }

  /** 跨已授权项目的轻量统一收件箱：不加载全量事件或完整 diff 行。 */
  public ExternalHubModels.InboxView inbox(String filterProjectId) {
    requireEnabled();
    String filterPid = filterProjectId == null ? "" : filterProjectId.trim();
    if (!filterPid.isEmpty()) {
      checkProjectAccess(filterPid);
    }
    List<ExternalHubModels.ProjectView> projects = listProjects();
    List<ExternalHubModels.ProjectView> targets = new ArrayList<>();
    if (filterPid.isEmpty()) {
      targets.addAll(projects);
    } else {
      for (ExternalHubModels.ProjectView p : projects) {
        if (filterPid.equals(p.projectId())) {
          targets.add(p);
          break;
        }
      }
    }

    List<ExternalHubModels.InboxItem> items = new ArrayList<>();
    int pendingCount = 0;
    int runningCount = 0;
    int attentionCount = 0;
    int historyCount = 0;
    int archivedCount = 0;

    for (ExternalHubModels.ProjectView project : targets) {
      String pid = project.projectId();
      if (!isProjectAllowed(pid)) {
        continue;
      }
      Path runsDir;
      try {
        runsDir = safeResolve("projects", pid, "runs");
      } catch (ResponseStatusException e) {
        continue;
      }
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
        for (Path f : ds) {
          String rid = f.getFileName().toString();
          if (!ID.matcher(rid).matches() || !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) {
            continue;
          }
          try {
            ExternalHubModels.InboxItem item = buildInboxItem(project, rid, f);
            items.add(item);
            switch (item.bucket()) {
              case "pending_approval" -> pendingCount += 1;
              case "running" -> runningCount += 1;
              case "attention" -> attentionCount += 1;
              default -> historyCount += 1;
            }
            if (item.archived()) {
              archivedCount += 1;
            }
          } catch (RuntimeException ignored) {
            // 单个损坏 run 不影响收件箱其它项
          }
        }
      } catch (IOException ignored) {
        // 单个项目 runs 目录不可读不影响其它已授权项目
      }
    }

    items.sort(
        Comparator.comparingInt((ExternalHubModels.InboxItem it) -> bucketRank(it.bucket()))
            .thenComparing(ExternalHubService::inboxSortTime, Comparator.reverseOrder())
            .thenComparing(ExternalHubModels.InboxItem::createdAt, Comparator.reverseOrder())
            .thenComparing(ExternalHubModels.InboxItem::projectId)
            .thenComparing(ExternalHubModels.InboxItem::runId));

    ExternalHubModels.InboxCounts counts =
        new ExternalHubModels.InboxCounts(
            pendingCount, runningCount, attentionCount, historyCount, items.size(), archivedCount);
    return new ExternalHubModels.InboxView(
        Instant.now().toString(), projectId, projects, counts, items);
  }

  private record InboxEvaluation(
      ExternalHubModels.InboxItem baseItem,
      String rawBucket,
      String decidedState,
      boolean activeOrQueued,
      boolean eligibleForArchive,
      String stateVersion) {}

  private ExternalHubModels.InboxItem buildInboxItem(
      ExternalHubModels.ProjectView project, String rid, Path runDir) {
    InboxEvaluation eval = evaluateInboxItem(project, rid, runDir);
    ExternalInboxArchiveStore.ArchiveRecord activeArchive = null;
    if (eval.eligibleForArchive()) {
      Optional<ExternalInboxArchiveStore.ArchiveRecord> loaded =
          archiveStore.read(project.projectId(), rid);
      if (loaded.isPresent() && eval.stateVersion().equals(loaded.get().stateVersion())) {
        activeArchive = loaded.get();
      }
    }
    return applyArchiveToItem(eval, activeArchive);
  }

  private InboxEvaluation evaluateInboxItem(
      ExternalHubModels.ProjectView project, String rid, Path runDir) {
    String pid = project.projectId();
    JsonNode m = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(m, pid, rid);
    Bundle bundle = review(runDir, m, null, false, true);
    List<ExternalHubModels.DecisionView> decisionViews =
        decisions(
            pid,
            rid,
            bundle.gate().patchSha256(),
            bundle.gate().reviewSha256(),
            bundle.gate().ready());
    ExternalHubModels.DecisionView validDecision = latestValidDecision(decisionViews);
    String decidedState = decisionState(decisionViews);
    boolean reviewPassed = currentReviewPassed(bundle);
    boolean reviewChanges = currentReviewChanges(bundle);
    List<ExternalHubModels.StageView> stages =
        deriveStages(m, List.of(), List.of(), reviewPassed, reviewChanges);
    String currentStage = text(m, "currentStage");
    String manifestState = text(m, "state");
    String state = runState(m, bundle, decidedState, stages, null);

    AutonomyState autonomyState = autonomyState(pid, rid);
    String requestCreatedAt = readAutonomyRequestCreatedAt(pid, rid);
    ExternalHubModels.AutonomyView autonomy = autonomyState.view();
    if (!decidedState.isEmpty()) {
      if (autonomy.present()) {
        autonomy =
            viewOf(
                autonomy,
                decidedState,
                "",
                autonomy.currentStage(),
                "USER_DECIDED",
                autonomy.detail());
      }
    } else if (autonomy.present()) {
      autonomy = reconcileAutonomyView(autonomyState, m, bundle, stages, currentStage);
    }

    boolean stageRunning = false;
    boolean stageQueued = false;
    boolean stageAttention = false;
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if ("running".equals(st)) {
        stageRunning = true;
      } else if ("queued".equals(st)) {
        stageQueued = true;
      } else if (explicitFailureStatus(st)
          || "changes-requested".equals(st)
          || "changes_requested".equals(st)
          || "needs_changes".equals(st)) {
        stageAttention = true;
      }
    }
    JsonNode manifestStages = m.path("stages");
    for (String stageName : STAGES) {
      String mst = text(manifestStages.path(stageName), "status").trim().toLowerCase();
      if ("running".equals(mst)) {
        stageRunning = true;
      } else if ("queued".equals(mst)) {
        stageQueued = true;
      }
    }
    boolean activeAttempt = !text(m, "activeAttemptId").isBlank();
    boolean autonomyRunning =
        autonomy.present()
            && ("queued".equals(autonomy.status())
                || "launching".equals(autonomy.status())
                || "running".equals(autonomy.status()));
    boolean autonomyPaused = autonomy.present() && "paused".equals(autonomy.status());
    boolean pendingAutonomyRequest =
        !requestCreatedAt.isBlank()
            && !requestCreatedAt.equals(autonomyState.lastRequestCreatedAt());
    boolean explicitReadOnly = isExplicitReadOnlyProject(readProjectRecord(pid).orElse(null));

    boolean gatePassReady =
        bundle.gate().ready()
            && !bundle.gate().blocked()
            && (bundle.gate().problems() == null || bundle.gate().problems().isEmpty())
            && reviewPassed;
    boolean canApprove =
        gatePassReady
            && decidedState.isEmpty()
            && !explicitReadOnly
            && !activeAttempt
            && !stageRunning
            && !autonomyRunning
            && !autonomyPaused;

    String approvalState;
    if ("approved".equals(decidedState)) {
      approvalState = "approved";
    } else if ("rejected".equals(decidedState)) {
      approvalState = "rejected";
    } else if (canApprove) {
      approvalState = "pending";
    } else if (reviewChanges
        || "changes-requested".equalsIgnoreCase(state)
        || "changes_requested".equalsIgnoreCase(state)
        || (autonomy.present()
            && "paused".equals(autonomy.status())
            && "CHANGES_REQUESTED".equals(autonomy.reasonCode()))) {
      approvalState = "changes_requested";
    } else if (latest(m, "patch") != null) {
      approvalState = "review_invalid";
    } else {
      approvalState = "none";
    }

    String rawBucket;
    if (canApprove) {
      rawBucket = "pending_approval";
    } else if (!decidedState.isEmpty()) {
      rawBucket = "history";
    } else if ("running".equalsIgnoreCase(state) || activeAttempt || autonomyRunning || stageRunning) {
      rawBucket = "running";
    } else if ("failed".equalsIgnoreCase(state)
        || "changes-requested".equalsIgnoreCase(state)
        || "changes_requested".equalsIgnoreCase(state)
        || "patch-unready".equalsIgnoreCase(state)
        || "interrupted".equalsIgnoreCase(state)
        || "blocked".equalsIgnoreCase(state)
        || "changes_requested".equals(approvalState)
        || autonomyPaused
        || stageAttention) {
      rawBucket = "attention";
    } else {
      rawBucket = "history";
    }

    boolean activeOrQueued =
        activeAttempt
            || autonomyRunning
            || stageRunning
            || stageQueued
            || pendingAutonomyRequest
            || "running".equalsIgnoreCase(state)
            || "queued".equalsIgnoreCase(state)
            || "running".equalsIgnoreCase(manifestState)
            || "queued".equalsIgnoreCase(manifestState);
    boolean eligibleForArchive =
        "attention".equals(rawBucket)
            && !canApprove
            && decidedState.isEmpty()
            && validDecision == null
            && !activeOrQueued
            && !"awaiting-approval".equalsIgnoreCase(state)
            && !"awaiting_user".equalsIgnoreCase(state)
            && (!autonomy.present() || !"awaiting_user".equals(autonomy.status()));

    String stateVersion =
        computeInboxStateVersion(
            pid,
            rid,
            m,
            rawBucket,
            state,
            currentStage,
            canApprove,
            approvalState,
            decidedState,
            stages,
            bundle,
            decisionViews,
            autonomy,
            autonomyState,
            requestCreatedAt);

    String patchSha = bundle.gate().patchSha256();
    String shortPatch = patchSha.isBlank() ? "" : shortSha(patchSha);
    String reviewSha = bundle.gate().reviewSha256();
    String projectName =
        project.name() == null || project.name().isBlank() ? pid : project.name();
    String updatedAt = text(m, "updatedAt");
    String createdAt = text(m, "createdAt");
    String title = text(m, "title");
    String goalSummary = extractGoalSummary(text(m, "brief"), title);
    boolean terminalWaiting =
        !decidedState.isEmpty()
            || "completed".equalsIgnoreCase(state)
            || "discussion-complete".equalsIgnoreCase(state);
    String waitingOn =
        terminalWaiting
            ? ""
            : (autonomy.present() && !autonomy.waitingOn().isBlank()
                ? autonomy.waitingOn()
                : (canApprove ? "user" : ""));
    String activeClient = "";
    String activeModel = "";
    String lastCompletedStage = "";
    String lastCompletedClient = "";
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if ("running".equals(st) && activeClient.isEmpty()) {
        activeClient = sv.client() == null ? "" : sv.client();
        activeModel = sv.model() == null ? "" : sv.model();
      }
      if (isStageDoneStatus(st)) {
        lastCompletedStage = sv.stage() == null ? "" : sv.stage();
        lastCompletedClient = sv.client() == null ? "" : sv.client();
      }
    }
    String autonomyAction = autonomy.present() ? autonomy.action() : "";
    String autonomyDetail = autonomy.present() ? autonomy.detail() : "";
    String supersededByRunId =
        firstNonBlank(text(m, "supersededByRunId"), text(m, "supersededBy"), text(m, "successorRunId"));

    ExternalHubModels.InboxItem baseItem =
        new ExternalHubModels.InboxItem(
            pid,
            projectName,
            rid,
            shortSha(rid),
            title,
            state,
            currentStage,
            createdAt,
            updatedAt,
            text(m, "parentRunId"),
            rawBucket,
            canApprove,
            approvalState,
            buildApprovalSummary(validDecision),
            validDecision == null ? "" : validDecision.createdAt(),
            patchSha,
            shortPatch,
            buildPatchSummary(bundle),
            bundle.files(),
            bundle.adds(),
            bundle.dels(),
            buildChangeStat(bundle),
            reviewSha,
            bundle.review().present() ? bundle.review().verdict() : "",
            bundle.review().present() ? bundle.review().blocking() : 0,
            bundle.review().present() ? bundle.review().model() : "",
            autonomy.present() ? autonomy.status() : "",
            autonomy.present() ? autonomy.reasonCode() : "",
            "/external.html?project=" + pid + "&run=" + rid,
            false,
            eligibleForArchive,
            false,
            "",
            "",
            "",
            stateVersion,
            goalSummary,
            waitingOn,
            activeClient,
            activeModel,
            lastCompletedStage,
            lastCompletedClient,
            autonomyAction,
            autonomyDetail,
            supersededByRunId);
    return new InboxEvaluation(
        baseItem, rawBucket, decidedState, activeOrQueued, eligibleForArchive, stateVersion);
  }

  private static boolean isStageDoneStatus(String status) {
    return "done".equals(status)
        || "completed".equals(status)
        || "success".equals(status)
        || "succeeded".equals(status)
        || "finished".equals(status);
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

  private static String extractGoalSummary(String brief, String title) {
    if (brief == null || brief.isBlank()) {
      return "";
    }
    String[] lines = brief.split("\\r?\\n");
    StringBuilder kept = new StringBuilder();
    int keptLines = 0;
    for (String raw : lines) {
      String line = raw == null ? "" : raw.trim().replaceFirst("^#+\\s*", "");
      if (line.isEmpty()) {
        if (keptLines > 0) {
          break;
        }
        continue;
      }
      if (line.matches("^[-=*_]{3,}$")) {
        continue;
      }
      String stripped = line.replaceFirst("^(?:公开需求|公开简报|需求目标|目标)[：:]\\s*", "").trim();
      if (stripped.isEmpty()) {
        continue;
      }
      if (kept.length() > 0) {
        kept.append(' ');
      }
      kept.append(stripped);
      keptLines += 1;
      if (kept.length() >= 140 || keptLines >= 2) {
        break;
      }
    }
    String out = kept.toString().trim();
    if (out.isEmpty()) {
      return "";
    }
    if (title != null && out.equals(title.trim())) {
      return "";
    }
    return out.length() > 160 ? out.substring(0, 158) + " …" : out;
  }

  private static boolean isValidArchive(
      InboxEvaluation eval, ExternalInboxArchiveStore.ArchiveRecord activeArchive) {
    ExternalHubModels.InboxItem base = eval.baseItem();
    return activeArchive != null
        && eval.eligibleForArchive()
        && eval.stateVersion().equals(activeArchive.stateVersion())
        && base.projectId().equals(activeArchive.projectId())
        && base.runId().equals(activeArchive.runId())
        && "attention".equals(activeArchive.originalBucket());
  }

  private static String archivedStateVersion(
      String baseStateVersion, ExternalInboxArchiveStore.ArchiveRecord activeArchive) {
    StringBuilder sb = new StringBuilder(256);
    appendField(sb, "archived-v1");
    appendField(sb, baseStateVersion);
    appendField(sb, activeArchive.projectId());
    appendField(sb, activeArchive.runId());
    appendField(sb, activeArchive.originalBucket());
    appendField(sb, activeArchive.originalStatus());
    appendField(sb, activeArchive.reason());
    appendField(sb, activeArchive.archivedAt());
    return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static ExternalHubModels.InboxItem applyArchiveToItem(
      InboxEvaluation eval, ExternalInboxArchiveStore.ArchiveRecord activeArchive) {
    ExternalHubModels.InboxItem base = eval.baseItem();
    if (!isValidArchive(eval, activeArchive)) {
      return base;
    }
    return new ExternalHubModels.InboxItem(
        base.projectId(),
        base.projectName(),
        base.runId(),
        base.shortRunId(),
        base.title(),
        base.state(),
        base.currentStage(),
        base.createdAt(),
        base.updatedAt(),
        base.parentRunId(),
        "history",
        base.canApprove(),
        base.approvalState(),
        base.approvalSummary(),
        base.decidedAt(),
        base.patchSha256(),
        base.shortPatchSha(),
        base.patchSummary(),
        base.changedFileCount(),
        base.linesAdded(),
        base.linesDeleted(),
        base.changeStat(),
        base.reviewSha256(),
        base.reviewVerdict(),
        base.reviewBlocking(),
        base.reviewModel(),
        base.autonomyStatus(),
        base.reasonCode(),
        base.url(),
        true,
        false,
        true,
        activeArchive.reason(),
        activeArchive.archivedAt(),
        eval.rawBucket(),
        archivedStateVersion(eval.stateVersion(), activeArchive),
        base.goalSummary(),
        "",
        base.activeClient(),
        base.activeModel(),
        base.lastCompletedStage(),
        base.lastCompletedClient(),
        base.autonomyAction(),
        base.autonomyDetail(),
        base.supersededByRunId());
  }

  /**
   * 仅基于 buildInboxItem 已有轻量元数据计算确定性版本指纹（不扫描事件目录），
   * 任何新尝试、状态变更、补丁/回执更新、决定变化或调度变化都会使旧指纹失效。
   */
  private static String computeInboxStateVersion(
      String pid,
      String rid,
      JsonNode manifest,
      String rawBucket,
      String state,
      String currentStage,
      boolean canApprove,
      String approvalState,
      String decidedState,
      List<ExternalHubModels.StageView> stages,
      Bundle bundle,
      List<ExternalHubModels.DecisionView> decisionViews,
      ExternalHubModels.AutonomyView autonomy,
      AutonomyState autonomyState,
      String requestCreatedAt) {
    StringBuilder sb = new StringBuilder(512);
    appendField(sb, "v1");
    appendField(sb, pid);
    appendField(sb, rid);
    appendField(sb, rawBucket);
    appendField(sb, state);
    appendField(sb, text(manifest, "state"));
    appendField(sb, currentStage);
    appendField(sb, text(manifest, "activeAttemptId"));
    appendField(sb, text(manifest, "updatedAt"));
    appendField(sb, text(manifest, "createdAt"));
    appendField(sb, text(manifest, "parentRunId"));
    appendField(sb, Boolean.toString(canApprove));
    appendField(sb, approvalState);
    appendField(sb, decidedState);

    JsonNode manifestStages = manifest.path("stages");
    for (String stageName : STAGES) {
      JsonNode s = manifestStages.path(stageName);
      appendField(sb, stageName);
      appendField(sb, text(s, "status"));
      appendField(sb, text(s, "attemptId"));
      appendField(sb, text(s, "sessionId"));
      appendField(sb, text(s, "client"));
      appendField(sb, text(s, "model"));
      appendField(sb, text(s, "startedAt"));
      appendField(sb, text(s, "endedAt"));
      appendField(sb, s.path("exitCode").isMissingNode() || s.path("exitCode").isNull() ? "" : s.path("exitCode").asText(""));
      appendField(sb, text(s, "terminal"));
      appendField(sb, text(s, "reasonCode"));
    }
    for (ExternalHubModels.StageView sv : stages) {
      appendField(sb, sv.stage());
      appendField(sb, sv.status());
      appendField(sb, sv.attemptId());
    }

    appendField(sb, Integer.toString(manifest.path("artifacts").size()));
    for (String kind : List.of("design", "patch", "summary", "review", "receipt")) {
      ArtifactRef ref = latest(manifest, kind);
      appendField(sb, kind);
      appendField(sb, ref == null ? "" : ref.sha256());
      appendField(sb, ref == null ? "" : ref.file());
      appendField(sb, ref == null ? "" : ref.createdAt());
    }

    appendField(sb, Boolean.toString(bundle.gate().ready()));
    appendField(sb, Boolean.toString(bundle.gate().blocked()));
    appendField(sb, bundle.gate().patchSha256());
    appendField(sb, bundle.gate().reviewSha256());
    appendField(sb, Boolean.toString(bundle.review().present()));
    appendField(sb, bundle.review().verdict());
    appendField(sb, Integer.toString(bundle.review().blocking()));
    appendField(sb, bundle.review().receivedAt());

    appendField(sb, Integer.toString(decisionViews.size()));
    for (ExternalHubModels.DecisionView dv : decisionViews) {
      appendField(sb, dv.decisionId());
      appendField(sb, dv.decision());
      appendField(sb, dv.patchSha256());
      appendField(sb, dv.reviewSha256());
      appendField(sb, Boolean.toString(dv.valid()));
      appendField(sb, dv.createdAt());
    }

    appendField(sb, Boolean.toString(autonomy.present()));
    appendField(sb, autonomy.status());
    appendField(sb, autonomy.waitingOn());
    appendField(sb, autonomy.currentStage());
    appendField(sb, autonomy.action());
    appendField(sb, autonomy.reasonCode());
    appendField(sb, autonomy.updatedAt());
    appendField(sb, autonomyState.lastPatchSha256());
    appendField(sb, autonomyState.lastRequestCreatedAt());
    appendField(sb, autonomyState.pauseId());
    appendField(sb, requestCreatedAt);

    return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static void appendField(StringBuilder sb, String value) {
    String s = value == null ? "" : value;
    sb.append(s.length()).append(':').append(s).append('\n');
  }

  private ExternalHubModels.ProjectView findProjectView(String pid) {
    try {
      JsonNode n = readJson(safeResolve("projects", pid + ".json"));
      return new ExternalHubModels.ProjectView(pid, text(n, "name"), text(n, "externalId"));
    } catch (RuntimeException ignored) {
      return new ExternalHubModels.ProjectView(pid, pid, "");
    }
  }

  private String readAutonomyRequestCreatedAt(String pid, String rid) {
    if (root == null) {
      return "";
    }
    try {
      Path reqPath = safeResolve("autonomy", "requests", pid, rid + ".json");
      JsonNode n = readJson(reqPath);
      if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
        return "";
      }
      return text(n, "createdAt");
    } catch (RuntimeException ignored) {
      return "";
    }
  }

  private static String normalizeArchiveReason(String raw) {
    if (raw == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写归档原因");
    }
    StringBuilder cleaned = new StringBuilder(raw.length());
    boolean inBreak = false;
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == '\r' || c == '\n' || c == '\t') {
        if (!inBreak) {
          cleaned.append(' ');
          inBreak = true;
        }
      } else if (Character.isISOControl(c)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "归档原因包含非法控制字符");
      } else {
        cleaned.append(c);
        inBreak = false;
      }
    }
    String normalized = cleaned.toString().trim();
    if (normalized.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "归档原因不能为空");
    }
    if (normalized.length() > MAX_ARCHIVE_REASON_LENGTH) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "归档原因不能超过 " + MAX_ARCHIVE_REASON_LENGTH + " 字");
    }
    return normalized;
  }

  /** 单张已停机的异常工单归档：项目+工单双重绑定、乐观锁校验、独立原子落盘。 */
  public ExternalHubModels.InboxItem archiveInboxItem(
      String pid, String rid, ExternalHubModels.ArchiveRequest req) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    if (req == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少归档请求内容");
    }
    String reason = normalizeArchiveReason(req.reason());
    String expectedVersion = req.stateVersion() == null ? "" : req.stateVersion().trim();
    if (expectedVersion.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工单状态版本，请刷新页面后重试");
    }

    return archiveStore.withRunLock(
        pid,
        rid,
        () -> {
          Path runDir;
          try {
            runDir = safeResolve("projects", pid, "runs", rid);
          } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "工单不存在或不属于项目 " + pid);
            }
            throw e;
          }
          InboxEvaluation eval = evaluateInboxItem(findProjectView(pid), rid, runDir);
          if (!eval.stateVersion().equals(expectedVersion)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单状态已变化，请刷新页面后重试");
          }
          if (!eval.eligibleForArchive()) {
            if ("pending_approval".equals(eval.rawBucket()) || eval.baseItem().canApprove()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "待审批工单不允许归档");
            }
            if (!eval.decidedState().isEmpty()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "已有有效审批决定的工单不允许归档");
            }
            if ("running".equals(eval.rawBucket()) || eval.activeOrQueued()) {
              throw new ResponseStatusException(HttpStatus.CONFLICT, "正在运行或排队中的工单不允许归档");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "仅允许归档已停止的异常或待处理工单");
          }

          Optional<ExternalInboxArchiveStore.ArchiveRecord> existing =
              archiveStore.readForWrite(pid, rid);
          if (existing.isPresent() && isValidArchive(eval, existing.get())) {
            if (reason.equals(existing.get().reason())) {
              return applyArchiveToItem(eval, existing.get());
            }
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单已归档，请刷新页面后重试");
          }
          ExternalInboxArchiveStore.ArchiveRecord record =
              new ExternalInboxArchiveStore.ArchiveRecord(
                  1,
                  pid,
                  rid,
                  eval.stateVersion(),
                  eval.rawBucket(),
                  eval.baseItem().state(),
                  reason,
                  Instant.now().toString());
          ExternalInboxArchiveStore.ArchiveRecord saved = archiveStore.write(record);
          return applyArchiveToItem(eval, saved);
        });
  }

  /** 单张已归档工单恢复：仅移除独立归档标记，不重试、不调度、不改原始记录。 */
  public ExternalHubModels.InboxItem unarchiveInboxItem(
      String pid, String rid, ExternalHubModels.UnarchiveRequest req) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    if (req == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少恢复请求内容");
    }
    String expectedVersion = req.stateVersion() == null ? "" : req.stateVersion().trim();
    if (expectedVersion.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工单状态版本，请刷新页面后重试");
    }

    return archiveStore.withRunLock(
        pid,
        rid,
        () -> {
          Path runDir;
          try {
            runDir = safeResolve("projects", pid, "runs", rid);
          } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "工单不存在或不属于项目 " + pid);
            }
            throw e;
          }
          InboxEvaluation eval = evaluateInboxItem(findProjectView(pid), rid, runDir);
          Optional<ExternalInboxArchiveStore.ArchiveRecord> existing =
              archiveStore.readForWrite(pid, rid);
          if (existing.isEmpty() || !isValidArchive(eval, existing.get())) {
            if (!eval.eligibleForArchive()) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "当前工单未处于可恢复的已归档状态");
            }
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单状态已变化，请刷新页面后重试");
          }
          String currentArchiveVersion = archivedStateVersion(eval.stateVersion(), existing.get());
          if (!currentArchiveVersion.equals(expectedVersion)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "工单状态已变化，请刷新页面后重试");
          }
          archiveStore.delete(pid, rid);
          return applyArchiveToItem(eval, null);
        });
  }

  private static int bucketRank(String bucket) {
    return switch (bucket == null ? "" : bucket) {
      case "pending_approval" -> 0;
      case "running" -> 1;
      case "attention" -> 2;
      default -> 3;
    };
  }

  private static String inboxSortTime(ExternalHubModels.InboxItem item) {
    if (item.updatedAt() != null && !item.updatedAt().isBlank()) {
      return item.updatedAt();
    }
    return item.createdAt() == null ? "" : item.createdAt();
  }

  private static ExternalHubModels.DecisionView latestValidDecision(
      List<ExternalHubModels.DecisionView> decisionViews) {
    ExternalHubModels.DecisionView best = null;
    for (ExternalHubModels.DecisionView d : decisionViews) {
      if (!d.valid()) {
        continue;
      }
      if ("approve".equals(d.decision()) || "reject".equals(d.decision())) {
        best = d;
      }
    }
    return best;
  }

  private static String buildApprovalSummary(ExternalHubModels.DecisionView decided) {
    if (decided == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    sb.append("approve".equals(decided.decision()) ? "已同意" : "已驳回");
    if (decided.patchSha256() != null && !decided.patchSha256().isBlank()) {
      sb.append(" · 补丁 ").append(shortSha(decided.patchSha256()));
    }
    if (decided.reviewSha256() != null && !decided.reviewSha256().isBlank()) {
      sb.append(" · 复核 ").append(shortSha(decided.reviewSha256()));
    }
    if (decided.note() != null && !decided.note().isBlank()) {
      String note = decided.note().trim();
      if (note.length() > 60) {
        note = note.substring(0, 58) + "…";
      }
      sb.append(" · 意见：").append(note);
    }
    return sb.toString();
  }

  private static String shortDisplayFile(String repoPath) {
    if (repoPath == null || repoPath.isBlank()) {
      return "";
    }
    String s = repoPath.replace('\\', '/').trim();
    int idx = s.lastIndexOf('/');
    String base = idx >= 0 && idx + 1 < s.length() ? s.substring(idx + 1) : s;
    return base.length() > 48 ? base.substring(0, 45) + "…" : base;
  }

  private static String buildPatchSummary(Bundle bundle) {
    String patchSha = bundle.gate().patchSha256();
    if (patchSha == null || patchSha.isBlank()) {
      return "";
    }
    List<String> names = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (String p : bundle.sampleFiles()) {
      String shortName = shortDisplayFile(p);
      if (!shortName.isEmpty() && seen.add(shortName)) {
        names.add(shortName);
      }
    }
    String filesText = "";
    if (!names.isEmpty()) {
      filesText = String.join("、", names);
      if (bundle.files() > names.size()) {
        filesText += " 等 " + bundle.files() + " 个文件";
      }
    }
    String label = bundle.patchLabel() == null ? "" : bundle.patchLabel().trim();
    boolean genericLabel =
        label.isEmpty()
            || "开发补丁".equals(label)
            || "补丁".equals(label)
            || "patch".equalsIgnoreCase(label)
            || "diff".equalsIgnoreCase(label)
            || "git diff".equalsIgnoreCase(label);
    if (!genericLabel && !filesText.isEmpty()) {
      return label + " · " + filesText;
    }
    if (!filesText.isEmpty()) {
      return filesText;
    }
    if (!genericLabel) {
      return label;
    }
    return "补丁 " + shortSha(patchSha);
  }

  private static String buildChangeStat(Bundle bundle) {
    String patchSha = bundle.gate().patchSha256();
    if (patchSha == null || patchSha.isBlank()) {
      return "";
    }
    return bundle.files()
        + " 个文件 · +"
        + bundle.adds()
        + " / −"
        + bundle.dels()
        + (bundle.truncated() ? "（差异已截断）" : "");
  }

  private static ExternalHubModels.RunSummary summary(String pid, String rid, JsonNode m) {
    return summary(pid, rid, m, text(m, "state"), text(m, "currentStage"));
  }

  private static ExternalHubModels.RunSummary summary(
      String pid, String rid, JsonNode m, String state, String stage) {
    return new ExternalHubModels.RunSummary(
        pid,
        rid,
        text(m, "title"),
        state,
        stage,
        text(m, "createdAt"),
        text(m, "updatedAt"),
        text(m, "parentRunId"));
  }

  // ---------- 详情 ----------

  private record Bundle(
      ExternalHubModels.Gate gate,
      ExternalHubModels.ReviewView review,
      List<ExternalHubModels.DiffLine> diff,
      int files,
      int adds,
      int dels,
      boolean truncated,
      List<String> sampleFiles,
      String patchLabel) {}

  private record ArtifactRef(String kind, String sha256, String file, String stage, String label, long bytes, String createdAt) {}

  private static ArtifactRef latest(JsonNode manifest, String kind) {
    ArtifactRef best = null;
    for (JsonNode a : manifest.path("artifacts")) {
      if (!kind.equals(text(a, "kind"))) {
        continue;
      }
      ArtifactRef ref =
          new ArtifactRef(
              kind,
              text(a, "sha256"),
              text(a, "file"),
              text(a, "stage"),
              text(a, "label"),
              a.path("bytes").asLong(0),
              text(a, "createdAt"));
      if (best == null || ref.createdAt().compareTo(best.createdAt()) >= 0) {
        best = ref;
      }
    }
    return best;
  }

  private static boolean isExactInt(JsonNode parent, String field) {
    JsonNode v = parent.path(field);
    return v.isIntegralNumber() && v.canConvertToInt();
  }

  private static int exactInt(JsonNode parent, String field, int fallback) {
    JsonNode v = parent.path(field);
    return v.isIntegralNumber() && v.canConvertToInt() ? v.intValue() : fallback;
  }

  private Bundle review(Path runDir, JsonNode manifest) {
    return review(runDir, manifest, null, false, false);
  }

  private Bundle review(
      Path runDir, JsonNode manifest, List<ExternalHubModels.EventView> loadedEvents) {
    return review(runDir, manifest, loadedEvents, true, false);
  }

  /** 放行只依据回执产物与补丁真实字节；只读时间线导入事件不能伪造放行。 */
  private Bundle review(
      Path runDir,
      JsonNode manifest,
      List<ExternalHubModels.EventView> loadedEvents,
      boolean includeDiffLines,
      boolean allowPatchCache) {
    List<String> problems = new ArrayList<>();
    List<ExternalHubModels.DiffLine> diff = List.of();
    List<String> sampleFiles = List.of();
    String patchSha = "";
    String patchLabel = "";
    int files = 0;
    int adds = 0;
    int dels = 0;
    boolean truncated = false;

    ArtifactRef patch = latest(manifest, "patch");
    if (patch == null) {
      problems.add("缺少补丁产物");
    } else if (!ARTIFACT_FILE.matcher(patch.file()).matches()
        || patch.sha256().isBlank()
        || !patch.file().equalsIgnoreCase(patch.sha256() + ".diff")) {
      problems.add("补丁文件名非法");
    } else {
      patchLabel = patch.label() == null ? "" : patch.label();
      try {
        Path patchPath = safeChild(safeChild(runDir, "artifacts"), patch.file());
        if (includeDiffLines) {
          byte[] bytes = readBytes(patchPath);
          patchSha = sha256(bytes);
          if (!patch.sha256().equalsIgnoreCase(patchSha)) {
            problems.add("清单登记的补丁摘要与实际字节不一致");
          }
          ExternalDiffParser.Parsed parsed =
              ExternalDiffParser.parseAll(new String(bytes, StandardCharsets.UTF_8), maxDiffLines);
          diff = parsed.lines();
          files = parsed.files();
          adds = parsed.adds();
          dels = parsed.dels();
          truncated = parsed.truncated();
          List<String> extracted = new ArrayList<>();
          for (ExternalHubModels.DiffLine dl : diff) {
            if ("meta".equals(dl.kind()) && dl.text() != null && dl.text().startsWith("diff --git ")) {
              String name = ExternalDiffParser.extractFileName(dl.text());
              if (!name.isEmpty()) {
                extracted.add(name);
                if (extracted.size() >= 3) {
                  break;
                }
              }
            }
          }
          sampleFiles = List.copyOf(extracted);
        } else {
          PatchStat stat = null;
          String cacheKey = null;
          if (allowPatchCache) {
            try {
              BasicFileAttributes at =
                  Files.readAttributes(patchPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
              if (at.isRegularFile() && at.size() <= maxFileBytes) {
                cacheKey =
                    patchPath
                        + ":"
                        + at.size()
                        + ":"
                        + at.lastModifiedTime().toMillis()
                        + ":"
                        + maxDiffLines;
                stat = patchStatCache.get(cacheKey);
              }
            } catch (IOException ignored) {
              stat = null;
            }
          }
          if (stat == null) {
            byte[] bytes = readBytes(patchPath);
            String computedSha = sha256(bytes);
            ExternalDiffParser.Summary sum =
                ExternalDiffParser.summarize(
                    new String(bytes, StandardCharsets.UTF_8), maxDiffLines);
            stat =
                new PatchStat(
                    computedSha,
                    sum.files(),
                    sum.adds(),
                    sum.dels(),
                    sum.truncated(),
                    sum.sampleFiles());
            if (allowPatchCache && cacheKey != null) {
              if (patchStatCache.size() >= 1000) {
                patchStatCache.clear();
              }
              patchStatCache.put(cacheKey, stat);
            }
          }
          patchSha = stat.sha256();
          if (!patch.sha256().equalsIgnoreCase(patchSha)) {
            problems.add("清单登记的补丁摘要与实际字节不一致");
          }
          files = stat.files();
          adds = stat.adds();
          dels = stat.dels();
          truncated = stat.truncated();
          sampleFiles = stat.sampleFiles();
        }
        if (truncated) {
          problems.add("差异过长已截断，需人工查看完整补丁后再审批");
        }
      } catch (ResponseStatusException e) {
        problems.add("补丁产物不可读");
      }
    }

    ExternalHubModels.ReviewView review =
        new ExternalHubModels.ReviewView(false, "", "", "", "", "", 0, 0, 0, 0, 0, "", "", "", "");
    String reviewSha = "";
    boolean blocked = false;
    ArtifactRef rec = latest(manifest, "receipt");
    if (rec == null) {
      problems.add("缺少独立复核回执");
    } else if (!ARTIFACT_FILE.matcher(rec.file()).matches()
        || rec.sha256().isBlank()
        || !rec.file().equalsIgnoreCase(rec.sha256() + ".json")) {
      problems.add("回执文件名非法");
    } else if (!"review".equals(rec.stage())) {
      problems.add("回执未登记在复核阶段");
    } else {
      try {
        byte[] bytes = readBytes(safeChild(safeChild(runDir, "artifacts"), rec.file()));
        String actualReviewSha = sha256(bytes);
        boolean receiptDigestOk = rec.sha256().equalsIgnoreCase(actualReviewSha);
        if (!receiptDigestOk) {
          problems.add("清单登记的回执摘要与实际字节不一致");
        }
        JsonNode n = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
        String claimed = text(n, "patchSha256");
        boolean validClaimed = claimed.matches("^[a-f0-9]{64}$");
        if (patchSha.isBlank()) {
          if (!validClaimed) {
            problems.add("回执 patchSha256 非完整摘要");
          }
          problems.add("无法核对补丁摘要");
        } else if (!validClaimed) {
          problems.add("回执 patchSha256 非完整摘要，无法核对当前补丁，需重新复核");
        } else if (!claimed.equals(patchSha)) {
          problems.add(
              "最新独立复核回执对应另一份补丁 "
                  + claimed.substring(0, 12)
                  + "，当前补丁 "
                  + patchSha.substring(0, 12)
                  + " 需重新复核");
        } else if (receiptDigestOk) {
          reviewSha = actualReviewSha;
          String verdict = text(n, "verdict");
          String source = text(n, "source");
          String sessionId = text(n, "sessionId");
          String runtime = text(n, "runtime");
          String model = text(n, "model");
          String status = text(n, "status");
          boolean schedulerReceipt = "scheduler-review".equals(source);
          boolean nativeReceipt = "native-review".equals(source);
          boolean claudeNative = nativeReceipt && "CLAUDE_CODE".equals(runtime);
          boolean agyNative = nativeReceipt && "ANTIGRAVITY".equals(runtime);
          int turns = claudeNative ? exactInt(n, "turns", -1) : n.path("turns").asInt(-1);
          int tools = claudeNative ? exactInt(n, "tools", -1) : n.path("tools").asInt(-1);
          int denied = claudeNative ? exactInt(n, "denied", -1) : n.path("denied").asInt(-1);
          int exitCode = claudeNative ? exactInt(n, "exitCode", -1) : n.path("exitCode").asInt(-1);
          int blocking = claudeNative ? exactInt(n, "blocking", -1) : n.path("blocking").asInt(0);
          review =
              new ExternalHubModels.ReviewView(
                  true,
                  verdict,
                  claimed,
                  model,
                  sessionId,
                  runtime,
                  turns,
                  tools,
                  denied,
                  exitCode,
                  blocking,
                  text(n, "body"),
                  reviewSha,
                  text(n, "receivedAt"),
                  source);
          // 旧调度导入与旧 agy 原生规则不变；Claude 只接受本机 native-review，绝不放宽外部导入。
          if (!schedulerReceipt && !nativeReceipt) {
            problems.add("回执来源不可信");
          }
          if (schedulerReceipt && !"ANTIGRAVITY".equals(runtime)) {
            problems.add("调度导入回执 runtime 非 ANTIGRAVITY");
          }
          if (nativeReceipt && !agyNative && !claudeNative) {
            problems.add("本机回执 runtime 不受信任");
          }
          if (!UUID_RE.matcher(sessionId).matches()) {
            problems.add("回执 sessionId 非 UUID");
          }
          if (model.isBlank()) {
            problems.add("回执缺少 model");
          }
          if (!"SUCCESS".equals(status)) {
            problems.add("回执 status 非 SUCCESS");
          }
          if (turns != 1) {
            problems.add("回执 turns 非 1");
          }
          if (tools != 0) {
            problems.add("回执 tools 非 0");
          }
          if (denied != 0) {
            problems.add("回执 denied 非 0");
          }
          if (exitCode != 0) {
            problems.add("回执 execution.exitCode 非 0");
          }
          if (nativeReceipt) {
            // 本机回执与当前清单逐项对应；Claude 额外绑定项目、run、attempt、显式请求模型和独立会话。
            JsonNode rs = manifest.path("stages").path("review");
            String expectedClient = claudeNative ? "claude" : "agy";
            if (!"done".equals(text(rs, "status"))) {
              problems.add("清单复核阶段未完成");
            }
            if (!expectedClient.equals(text(rs, "client"))) {
              problems.add("清单复核阶段客户端非 " + expectedClient);
            }
            if (sessionId.isBlank() || !sessionId.equals(text(rs, "sessionId"))) {
              problems.add("回执会话与清单复核阶段不一致");
            }
            if (model.isBlank() || !model.equals(text(rs, "model"))) {
              problems.add("回执模型与清单复核阶段不一致");
            }
            if (rs.path("exitCode").asInt(-1) != 0) {
              problems.add("清单复核阶段退出码非 0");
            }
            if (!"result".equals(text(rs, "terminal"))) {
              problems.add("清单复核阶段终态非 result");
            }
            if (claudeNative) {
              String attemptId = text(n, "attemptId");
              if (!"claude".equals(text(n, "agent"))) {
                problems.add("Claude 回执 agent 非 claude");
              }
              if (text(manifest, "projectId").isBlank()
                  || !text(manifest, "projectId").equals(text(n, "projectId"))
                  || text(manifest, "runId").isBlank()
                  || !text(manifest, "runId").equals(text(n, "runId"))) {
                problems.add("Claude 回执未绑定当前项目与 run");
              }
              if (!UUID_RE.matcher(attemptId).matches()
                  || !attemptId.equals(text(rs, "attemptId"))) {
                problems.add("Claude 回执 attempt 与本轮清单不一致");
              }
              String requestedModel = text(n, "requestedModel");
              if (requestedModel.isBlank() || !requestedModel.equals(model)) {
                problems.add("Claude 回执真实模型与显式请求模型不一致");
              }
              if (!isExactInt(n, "blocking") || blocking < 0) {
                problems.add("Claude 回执缺少真实阻断项计数");
              }
              if (!isExactInt(rs, "exitCode")) {
                problems.add("清单复核阶段退出码非真实整数");
              }
              if (!sessionId.isBlank()) {
                Set<String> reusedStages = new java.util.LinkedHashSet<>();
                for (String earlier : List.of("design", "develop")) {
                  String earlierSession = text(manifest.path("stages").path(earlier), "sessionId");
                  if (sessionId.equals(earlierSession)) {
                    reusedStages.add(earlier);
                  }
                }
                if (reusedStages.isEmpty()) {
                  String manifestPid = text(manifest, "projectId");
                  String manifestRid = text(manifest, "runId");
                  List<ExternalHubModels.EventView> history =
                      loadedEvents != null
                          ? loadedEvents
                          : (!manifestPid.isBlank() && !manifestRid.isBlank()
                              ? events(runDir, manifestPid, manifestRid)
                              : List.of());
                  for (ExternalHubModels.EventView ev : history) {
                    String evStage = stageOf(ev);
                    if (("design".equals(evStage) || "develop".equals(evStage))
                        && sessionId.equals(ev.sessionId())) {
                      reusedStages.add(evStage);
                    }
                  }
                }
                for (String earlier : reusedStages) {
                  problems.add("Claude 复核复用了本任务" + earlier + "会话");
                }
              }
            }
          }
          if (!"PASS".equals(verdict)) {
            blocked = true;
            problems.add("复核结论为 " + (verdict.isBlank() ? "未知" : verdict));
          }
          if (blocking > 0) {
            blocked = true;
            problems.add("存在阻断项 " + blocking + " 条");
          }
        }
      } catch (IOException | ResponseStatusException e) {
        problems.add("回执产物不可读");
      }
    }
    String active = text(manifest, "activeAttemptId");
    if (!active.isBlank()) {
      problems.add("仍有进行中的尝试 " + active + "，尚未定稿");
    }
    // 只认 CLI 登记回执后写出的 awaiting_user：普通导入事件不能当审批凭证，新摘要到位前不准审批。
    if (!"awaiting_user".equals(text(manifest, "state"))) {
      problems.add("清单未处于待用户审批状态");
    }

    boolean ready = problems.isEmpty() && !blocked && !patchSha.isBlank() && !reviewSha.isBlank();
    String summary =
        "补丁 "
            + (patchSha.isBlank() ? "无" : patchSha.substring(0, 12))
            + " · 文件 "
            + files
            + " · +"
            + adds
            + " −"
            + dels
            + " · 评审 "
            + (review.present() ? review.verdict() : "无")
            + " · 阻断 "
            + review.blocking()
            + (truncated ? " · 差异已截断" : "");
    return new Bundle(
        new ExternalHubModels.Gate(ready, blocked, patchSha, reviewSha, summary, problems),
        review,
        diff,
        files,
        adds,
        dels,
        truncated,
        sampleFiles,
        patchLabel);
  }

  private static String decisionState(List<ExternalHubModels.DecisionView> decisionViews) {
    String state = "";
    for (ExternalHubModels.DecisionView d : decisionViews) {
      if (!d.valid()) {
        continue;
      }
      if ("approve".equals(d.decision())) {
        state = "approved";
      } else if ("reject".equals(d.decision())) {
        state = "rejected";
      }
    }
    return state;
  }

  private List<ExternalHubModels.DecisionView> decisions(
      String pid, String rid, String patchSha, String reviewSha, boolean ready) {
    List<ExternalHubModels.DecisionView> out = new ArrayList<>();
    Path dirPath;
    try {
      dirPath = safeResolve("decisions", pid, rid);
    } catch (ResponseStatusException e) {
      return out;
    }
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath)) {
      for (Path f : ds) {
        if (!DECISION_FILE.matcher(f.getFileName().toString()).matches()) {
          continue;
        }
        try {
          JsonNode n = readJson(f);
          if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
            continue; // 不读取其它项目或同名运行的决定
          }
          String ps = text(n, "patchSha256");
          String rs = text(n, "reviewSha256");
          boolean valid = ready && ps.equals(patchSha) && rs.equals(reviewSha);
          out.add(
              new ExternalHubModels.DecisionView(
                  text(n, "decisionId"),
                  text(n, "decision"),
                  text(n, "note"),
                  ps,
                  rs,
                  text(n, "createdAt"),
                  valid));
        } catch (RuntimeException ignored) {
          // 忽略损坏的决定文件
        }
      }
    } catch (IOException e) {
      return out;
    }
    out.sort(Comparator.comparing(ExternalHubModels.DecisionView::createdAt));
    return out;
  }

  private List<ExternalHubModels.EventView> events(Path runDir, String pid, String rid) {
    Map<String, ExternalHubModels.EventView> cache =
        eventCache.computeIfAbsent(pid + "/" + rid, k -> new ConcurrentHashMap<>());
    List<ExternalHubModels.EventView> all = new ArrayList<>();
    Path dirPath;
    try {
      dirPath = safeChild(runDir, "events");
    } catch (ResponseStatusException e) {
      return all;
    }
    if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
      return all;
    }
    if (maxEvents <= 0) {
      return all;
    }
    int maxScan =
        maxEvents >= 200_000
            ? maxEvents
            : (int) Math.min(200_000L, Math.max(50_000L, (long) maxEvents * 10L));
    int maxDirEntries = (int) Math.min(400_000L, (long) maxScan * 2L);
    int dirEntries = 0;
    int scanned = 0;
    boolean scanCapped = false;
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath)) {
      for (Path f : ds) {
        dirEntries += 1;
        if (dirEntries > maxDirEntries) {
          scanCapped = true;
          break;
        }
        String name = f.getFileName().toString();
        if (!EVENT_FILE.matcher(name).matches()) {
          continue;
        }
        String ck;
        try {
          BasicFileAttributes at =
              Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
          if (!at.isRegularFile() || at.size() > maxFileBytes) {
            continue;
          }
          ck = name + ":" + at.size() + ":" + at.lastModifiedTime().toMillis();
        } catch (IOException e) {
          continue;
        }
        scanned += 1;
        if (scanned > maxScan) {
          scanCapped = true;
          break;
        }
        ExternalHubModels.EventView v = cache.get(ck);
        if (v == null) {
          try {
            JsonNode n = readJson(f);
            String ep = text(n, "projectId");
            String er = text(n, "runId");
            if ((!ep.isEmpty() && !ep.equals(pid)) || (!er.isEmpty() && !er.equals(rid))) {
              if (cache.size() < maxScan) {
                cache.put(ck, SKIPPED_EVENT);
              }
              continue; // 事件不属于该项目或该运行
            }
            String type = text(n, "type");
            boolean meter = isCodexMeter(n);
            if (!EVENT_TYPES.contains(type) && !meter) {
              if (cache.size() < maxScan) {
                cache.put(ck, SKIPPED_EVENT);
              }
              continue; // 未知类型与普通 usage 不展示、不计费
            }
            String sessionId = text(n, "sessionId");
            String title = text(n, "title");
            String body = text(n, "body");
            if ("tool".equals(type)) {
              // 只展示工具名，不引入原始参数
              String raw = text(n, "tool");
              title = "工具 " + (raw.isBlank() ? toolTitleName(title) : toolName(raw));
              body = "";
            } else if ("message".equals(type)) {
              body = body.length() > 4000 ? body.substring(0, 4000) : body;
            } else if (meter) {
              title = title.isBlank() ? "Codex 计量" : title;
              body = "";
            }
            v =
                new ExternalHubModels.EventView(
                    text(n, "eventId"),
                    text(n, "time"),
                    canonicalAgent(text(n, "agent")),
                    text(n, "stage"),
                    text(n, "attemptId"),
                    type,
                    title,
                    body,
                    text(n, "model"),
                    tokens(n.path("tokens")),
                    sessionId,
                    n.path("nativeSession").asBoolean(!sessionId.isEmpty()),
                    text(n, "provenance"),
                    text(n, "source"),
                    text(n, "nativeId"),
                    text(n, "reasonCode"));
            if (cache.size() < maxScan) {
              cache.put(ck, v);
            }
          } catch (RuntimeException e) {
            if (cache.size() < maxScan) {
              cache.put(ck, SKIPPED_EVENT);
            }
            continue;
          }
        }
        if (v == SKIPPED_EVENT) {
          continue;
        }
        all.add(v);
      }
    } catch (IOException ignored) {
      // 已读取的有效事件仍按既定排序、去重与上限返回。
    }
    all.sort(
        Comparator.comparing(ExternalHubModels.EventView::time)
            .thenComparing(ExternalHubModels.EventView::eventId));
    // 同一 eventId 只保留一条，持久列表不重复。
    List<ExternalHubModels.EventView> uniq = new ArrayList<>();
    Set<String> seen = new java.util.HashSet<>();
    for (ExternalHubModels.EventView e : all) {
      String key =
          e.eventId().isBlank()
              ? ("k:"
                  + e.time()
                  + "\n"
                  + e.type()
                  + "\n"
                  + e.sessionId()
                  + "\n"
                  + e.attemptId()
                  + "\n"
                  + e.title())
              : ("id:" + e.eventId());
      if (seen.add(key)) {
        uniq.add(e);
      }
    }
    return limitEvents(uniq, rid, scanCapped);
  }

  private List<ExternalHubModels.EventView> limitEvents(
      List<ExternalHubModels.EventView> uniq, String rid, boolean scanCapped) {
    if (uniq.size() <= maxEvents && !scanCapped) {
      return uniq;
    }
    List<Integer> core = new ArrayList<>();
    List<Integer> secondary = new ArrayList<>();
    List<Integer> ordinary = new ArrayList<>();
    for (int i = 0; i < uniq.size(); i++) {
      ExternalHubModels.EventView e = uniq.get(i);
      if (isCoreEssentialEvent(e)) {
        core.add(i);
      } else if (isSecondaryEssentialEvent(e)) {
        secondary.add(i);
      } else {
        ordinary.add(i);
      }
    }
    boolean needNotice =
        maxEvents > 1
            && (uniq.size() > maxEvents || scanCapped)
            && (core.size() + secondary.size()) < maxEvents;
    int budget = needNotice ? maxEvents - 1 : maxEvents;
    boolean[] keep = new boolean[uniq.size()];
    int remaining = budget;
    remaining -= markTail(core, keep, remaining);
    remaining -= markTail(secondary, keep, remaining);
    remaining -= markTail(ordinary, keep, remaining);

    int keptCount = budget - remaining;
    int omittedEssential =
        (core.size() + secondary.size()) - countKept(core, keep) - countKept(secondary, keep);
    int omittedOrdinary = ordinary.size() - countKept(ordinary, keep);
    int omittedTotal = uniq.size() - keptCount;
    if ((scanCapped || omittedEssential > 0 || (!needNotice && omittedTotal > 0))
        && eventsTruncated.get() != null) {
      eventsTruncated.set(Boolean.TRUE);
    }
    String noticeTime = "";
    for (int i = 0; i < uniq.size(); i++) {
      if (!keep[i]) {
        noticeTime = uniq.get(i).time();
        break;
      }
    }
    if (noticeTime.isEmpty() && !uniq.isEmpty()) {
      noticeTime = uniq.get(0).time();
    }

    List<ExternalHubModels.EventView> out =
        new ArrayList<>(Math.min(maxEvents, keptCount + (needNotice ? 1 : 0)));
    for (int i = 0; i < uniq.size(); i++) {
      if (keep[i]) {
        out.add(uniq.get(i));
      }
    }
    if (needNotice) {
      String title =
          scanCapped
              ? (omittedTotal > 0
                  ? "事件列表已按上限裁剪且目录达扫描上限：有记录未显示，本页用量可能不全"
                  : "事件目录达到安全扫描上限：有记录未显示，本页用量可能不全")
              : (omittedEssential == 0
                  ? "事件列表已按上限裁剪：保留全部必要事件，省略 " + omittedOrdinary + " 条较早普通步骤"
                  : "事件列表已按上限裁剪：有记录未显示，本页用量可能不全");
      String body =
          "已扫描到 "
              + uniq.size()
              + " 条去重事件，当前上限 sayhi.hub.max-events="
              + maxEvents
              + (scanCapped ? "（目录已达安全扫描上限，未加载记录不一定是较早记录；有记录未显示，本页用量可能不全）" : "")
              + "；优先保留真实终态、复核、调度、计量、对话等必要事件"
              + (omittedOrdinary > 0 ? "，省略较早的 " + omittedOrdinary + " 条普通步骤" : "")
              + (omittedEssential > 0 ? "及 " + omittedEssential + " 条必要事件（有记录未显示，本页用量可能不全）" : "")
              + "。如需翻阅完整动作，请调大 sayhi.hub.max-events。";
      ExternalHubModels.EventView notice =
          new ExternalHubModels.EventView(
              "hub-events-limit-" + rid,
              noticeTime,
              "Hub",
              "",
              "",
              "meta",
              title,
              body,
              "",
              new ExternalHubModels.TokenView(false, 0, 0, 0, 0, 0, false, "列表超限提示无模型计量"),
              "",
              false,
              "hub",
              "hub-limit",
              "",
              "");
      int insertAt = 0;
      if (!out.isEmpty()) {
        int pos = out.size() - 1;
        for (int i = 0; i < out.size(); i++) {
          if (out.get(i).time().compareTo(noticeTime) > 0) {
            pos = i;
            break;
          }
        }
        insertAt = Math.min(pos, out.size() - 1);
      }
      out.add(insertAt, notice);
    }
    return out;
  }

  private static boolean isCoreEssentialEvent(ExternalHubModels.EventView e) {
    String type = e.type();
    return terminalEvent(e)
        || isStartEvent(e)
        || isCodexMeter(e)
        || "terminal".equals(type)
        || "review".equals(type)
        || "meta".equals(type)
        || "handoff".equals(type)
        || "usage".equals(type)
        || "hub-autonomy".equals(e.source())
        || (e.tokens() != null && e.tokens().known())
        || (e.reasonCode() != null && !e.reasonCode().isBlank());
  }

  private static boolean isSecondaryEssentialEvent(ExternalHubModels.EventView e) {
    String type = e.type();
    return "message".equals(type) || "file".equals(type);
  }

  private static int markTail(List<Integer> indices, boolean[] keep, int limit) {
    if (limit <= 0 || indices.isEmpty()) {
      return 0;
    }
    int take = Math.min(limit, indices.size());
    for (int i = indices.size() - take; i < indices.size(); i++) {
      keep[indices.get(i)] = true;
    }
    return take;
  }

  private static int countKept(List<Integer> indices, boolean[] keep) {
    int n = 0;
    for (int idx : indices) {
      if (keep[idx]) {
        n += 1;
      }
    }
    return n;
  }


  // ---------- 由真实终态推导阶段与用量（导入事件只用于展示，不作审批依据） ----------

  /** 统一归类：CLI 直调名与导入历史名映射到同一客户端。 */
  private static String canonicalAgent(String agent) {
    if (agent == null) {
      return "";
    }
    String a = agent.trim();
    switch (a.toLowerCase()) {
      case "claude":
      case "claude code":
      case "claude-code":
        return "Claude Code";
      case "mcode":
      case "minimax code":
      case "minimax-code":
        return "MiniMax Code";
      case "agy":
      case "antigravity":
        return "Antigravity";
      case "codex":
        return "Codex";
      default:
        return a;
    }
  }

  /** 只保留工具名，截断可能的原始参数。 */
  private static String toolName(String raw) {
    String s = raw == null ? "" : raw.trim();
    int cut = s.length();
    for (int i = 0; i < s.length(); i += 1) {
      char c = s.charAt(i);
      if (c == ' ' || c == '\t' || c == '(' || c == '{' || c == '[' || c == '=' || c == ':' || c == ',') {
        cut = i;
        break;
      }
    }
    s = s.substring(0, cut).trim();
    return s.length() > 64 ? s.substring(0, 64) : s;
  }

  /** 兼容“工具 1 · glob”和“工具 Read”，仍然只保留安全工具名。 */
  private static String toolTitleName(String title) {
    String s = title == null ? "" : title.trim();
    if (s.equals("工具") || s.startsWith("工具 ")) {
      s = s.substring(2).trim();
    }
    int separator = s.indexOf('·');
    if (separator >= 0) {
      s = s.substring(separator + 1).trim();
    }
    return toolName(s);
  }

  /** Codex PostModelRequest 公开计量：只有这一种 usage 放行。 */
  /** Codex 公开计量：真实 Hook 与受限导入用量（codex-meter）都只用于展示，不作审批凭证。 */
  private static boolean isCodexMeter(JsonNode n) {
    if (!"usage".equals(text(n, "type"))) {
      return false;
    }
    if (!"Codex".equals(canonicalAgent(text(n, "agent")))) {
      return false;
    }
    if (!"orchestrate".equals(text(n, "stage"))) {
      return false;
    }
    String prov = text(n, "provenance");
    String src = text(n, "source");
    if ("hook".equals(prov) && "codex-hook:PostModelRequest".equals(src)) {
      return true;
    }
    // 受限导入用量：必须带稳定 eventId；只展示，不更新阶段、不当审批凭证。
    return "import".equals(prov) && "codex-meter".equals(src) && !text(n, "eventId").isBlank();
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
    String prov = e.provenance();
    String src = e.source();
    if ("hook".equals(prov) && "codex-hook:PostModelRequest".equals(src)) {
      return true;
    }
    return "import".equals(prov) && "codex-meter".equals(src) && !e.eventId().isBlank();
  }

  /** 真实启动只认实时固定前缀、当前运行清单及导入桥接的固定标题。 */
  private static boolean isStartEvent(ExternalHubModels.EventView e) {
    String title = e.title() == null ? "" : e.title();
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

  /** 桥接 start 事件没有 stage 时按固定标题归阶段，其余按 stage。 */
  private static String stageOf(ExternalHubModels.EventView e) {
    String s = e.stage() == null ? "" : e.stage();
    if (STAGES.contains(s)) {
      return s;
    }
    String title = e.title() == null ? "" : e.title();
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

  private static boolean badText(String s) {
    if (s == null) {
      return false;
    }
    String t = s.toLowerCase();
    return t.contains("fail")
        || t.contains("error")
        || t.contains("abort")
        || t.contains("interrupt")
        || t.contains("cancel")
        || t.contains("timeout")
        || t.contains("失败")
        || t.contains("中断")
        || t.contains("超时");
  }

  /** 终态标题和正文首行可以给出明确结论，失败优先于需修改。 */
  private static boolean terminalEvent(ExternalHubModels.EventView e) {
    return "terminal".equals(e.type()) || "review".equals(e.type());
  }

  private static String firstLine(String s) {
    if (s == null) {
      return "";
    }
    String t = s.trim();
    int end = t.indexOf('\n');
    return end < 0 ? t : t.substring(0, end).trim();
  }

  private static boolean changesText(String s) {
    if (s == null) {
      return false;
    }
    String t = s.trim().toLowerCase();
    return t.matches("changes_requested|changes-requested|needs_changes|needs-changes|需修改|未通过");
  }

  private static boolean explicitFailureStatus(String s) {
    if (s == null) {
      return false;
    }
    String t = s.trim().toLowerCase();
    return t.matches("fail|failed|failure|error|abort|aborted|interrupt|interrupted|cancel|canceled|cancelled|timeout|timed_out|timed-out|失败|中断|超时");
  }

  /** 只接受明确结论或分隔符后的状态，不按普通标题中的 fail/error 猜测失败。 */
  private static boolean explicitFailureConclusion(String s) {
    String t = firstLine(s);
    if (explicitFailureStatus(t)) {
      return true;
    }
    int split = Math.max(t.lastIndexOf('：'), t.lastIndexOf(':'));
    return split >= 0 && explicitFailureStatus(t.substring(split + 1));
  }

  private static boolean badFinal(ExternalHubModels.EventView e) {
    return terminalEvent(e)
        && (explicitFailureConclusion(e.title()) || explicitFailureConclusion(e.body()));
  }

  private static boolean changesFinal(ExternalHubModels.EventView e) {
    if (!terminalEvent(e)) {
      return false;
    }
    String title = firstLine(e.title());
    int split =
        Math.max(Math.max(title.lastIndexOf('：'), title.lastIndexOf(':')), title.lastIndexOf('·'));
    String conclusion = split < 0 ? title : title.substring(split + 1);
    boolean review = "review".equals(e.type()) || "review".equals(stageOf(e));
    return changesText(firstLine(e.body())) || (review && changesText(conclusion));
  }

  /** 分组终态只代表局部结果，不能替代全量审批回执。 */
  private static int terminalRank(ExternalHubModels.EventView e) {
    if (badFinal(e)) {
      return 5;
    }
    if (changesFinal(e)) {
      return 4;
    }
    if (partialGroupFinal(e)) {
      return 1;
    }
    return "review".equals(e.type()) ? 3 : 2;
  }

  /** 同时刻让明确 review、需修改和失败优先于局部通过。 */
  private static boolean laterTerminal(
      ExternalHubModels.EventView e, ExternalHubModels.EventView current) {
    if (current == null) {
      return true;
    }
    int byTime = e.time().compareTo(current.time());
    return byTime > 0 || (byTime == 0 && terminalRank(e) > terminalRank(current));
  }

  private static boolean partialGroupFinal(ExternalHubModels.EventView e) {
    String title = e.title() == null ? "" : e.title();
    return terminalEvent(e) && title.matches(".*\\d+\\s*/\\s*\\d+\\s*(?:组|终态|[：:]).*");
  }

  /** 失败、需修改及局部组终态均不能当全量成功。 */
  private static boolean okFinal(ExternalHubModels.EventView e) {
    return isFinalEvent(e) && !badFinal(e) && !changesFinal(e) && !partialGroupFinal(e);
  }

  /** 清单里明确的失败、需修改等结论优先于事件推导。 */
  private static boolean manifestStatusWins(String status) {
    if (status == null || status.isBlank()) {
      return false;
    }
    String s = status.trim().toLowerCase();
    return !(s.equals("pending")
        || s.equals("running")
        || s.equals("waiting")
        || s.equals("done")
        || s.equals("completed")
        || s.equals("success")
        || s.equals("succeeded")
        || s.equals("finished"));
  }

  private static boolean isFinalEvent(ExternalHubModels.EventView e) {
    // 完成状态只看真实终态，不与用量是否上报耦合。
    return terminalEvent(e);
  }

  private static final class Sum {
    long total;
    long input;
    long output;
    long cacheRead;
    long cacheCreation;
    boolean cacheIncluded;
    int rows;
  }

  private static void add(Sum s, ExternalHubModels.TokenView t) {
    s.total += t.total();
    s.input += t.input();
    s.output += t.output();
    s.cacheRead += t.cacheRead();
    s.cacheCreation += t.cacheCreation();
    s.cacheIncluded = s.cacheIncluded || t.cacheIncluded();
    s.rows += 1;
  }

  private static ExternalHubModels.TokenView view(Sum s, String note) {
    return new ExternalHubModels.TokenView(
        true, s.total, s.input, s.output, s.cacheRead, s.cacheCreation, s.cacheIncluded, note);
  }

  private static boolean currentReview(Bundle bundle) {
    ExternalHubModels.ReviewView review = bundle.review();
    return review.present()
        && !bundle.gate().patchSha256().isBlank()
        && bundle.gate().patchSha256().equals(review.patchSha256())
        && !bundle.gate().reviewSha256().isBlank()
        && bundle.gate().reviewSha256().equals(review.sha256());
  }

  private static boolean currentReviewPassed(Bundle bundle) {
    String verdict = bundle.review().verdict() == null ? "" : bundle.review().verdict().trim();
    return bundle.gate().ready() && currentReview(bundle) && bundle.review().blocking() == 0 && "PASS".equalsIgnoreCase(verdict);
  }

  private static boolean currentReviewChanges(Bundle bundle) {
    String verdict = bundle.review().verdict() == null ? "" : bundle.review().verdict().trim();
    return currentReview(bundle)
        && ("CHANGES_REQUESTED".equalsIgnoreCase(verdict) || bundle.review().blocking() > 0);
  }

  /** 列表与详情共用同一套优先级；列表传空事件推导，避免逐任务读取全部历史。 */
  private static String runState(
      JsonNode m,
      Bundle bundle,
      String decidedState,
      List<ExternalHubModels.StageView> stages,
      ExternalHubModels.EventView tail) {
    if (!decidedState.isBlank()) {
      return decidedState;
    }
    if (bundle.gate().ready()) {
      return "awaiting-approval";
    }
    String manifestState = text(m, "state").trim();
    // 审批状态只凭绑定当前补丁与复核回执的有效决定输出，忽略清单中失去绑定的 approved/rejected。
    if ("approved".equalsIgnoreCase(manifestState) || "rejected".equalsIgnoreCase(manifestState)) {
      manifestState = "";
    }
    int done = 0;
    boolean failed = false;
    boolean changes = currentReviewChanges(bundle);
    boolean attemptActive = !text(m, "activeAttemptId").isBlank();
    boolean working =
        stages.isEmpty() && attemptActive && "running".equalsIgnoreCase(manifestState);
    for (ExternalHubModels.StageView sv : stages) {
      String st = sv.status() == null ? "" : sv.status().trim().toLowerCase();
      if (st.equals("done")
          || st.equals("completed")
          || st.equals("success")
          || st.equals("succeeded")
          || st.equals("finished")) {
        done += 1;
      } else if (st.equals("changes_requested")
          || st.equals("changes-requested")
          || st.equals("needs_changes")) {
        changes = true;
      } else if (explicitFailureStatus(st)) {
        failed = true;
      } else if (st.equals("running")) {
        working = true;
      }
    }
    if (explicitFailureStatus(manifestState) && (!working || !attemptActive)) {
      failed = true;
    }
    if (failed) {
      return "failed";
    }
    if (changes
        && tail != null
        && changesFinal(tail)
        && text(m, "activeAttemptId").isBlank()) {
      return "changes-requested";
    }
    if (working) {
      return "running";
    }
    if (changes) {
      return "changes-requested";
    }
    if (done == STAGES.size() && currentReviewPassed(bundle)) {
      return "completed";
    }
    if (done == STAGES.size() && latest(m, "patch") == null && !attemptActive) {
      return "discussion-complete";
    }
    if (latest(m, "patch") != null) {
      return "patch-unready";
    }
    if (manifestState.isBlank()) {
      return "created";
    }
    // 非活动阶段完成只表示等待下一步，不能沿用陈旧 in_progress 显示“进行中”。
    if (manifestState.equalsIgnoreCase("running") || manifestState.equalsIgnoreCase("in_progress")) {
      return "waiting";
    }
    return manifestState;
  }

  private static List<ExternalHubModels.StageView> deriveStages(
      JsonNode m,
      List<ExternalHubModels.EventView> all,
      List<ExternalHubModels.EventView> finals,
      boolean reviewPassed,
      boolean reviewChanges) {
    List<ExternalHubModels.StageView> out = new ArrayList<>();
    JsonNode stageNode = m.path("stages");
    boolean patchPresent = latest(m, "patch") != null;
    String activeAttemptId = text(m, "activeAttemptId");
    String currentStage = text(m, "currentStage");
    for (String name : STAGES) {
      JsonNode s = stageNode.path(name);
      String status = text(s, "status");
      String stageAttemptId = text(s, "attemptId");
      boolean currentReviewResult = name.equals("review") && (reviewPassed || reviewChanges);
      boolean hasActiveEvent = false;
      if (!activeAttemptId.isBlank()) {
        for (ExternalHubModels.EventView e : all) {
          if (name.equals(stageOf(e))
              && !isCodexMeter(e)
              && !"usage".equals(e.type())
              && activeAttemptId.equals(e.attemptId())) {
            hasActiveEvent = true;
            break;
          }
        }
      }
      boolean currentAttempt =
          !activeAttemptId.isBlank()
              && (activeAttemptId.equals(stageAttemptId)
                  || (stageAttemptId.isBlank() && (hasActiveEvent || name.equals(currentStage))));
      String attemptScope = currentAttempt ? activeAttemptId : stageAttemptId;
      boolean resetPending =
          !s.isMissingNode()
              && "pending".equalsIgnoreCase(status)
              && attemptScope.isBlank()
              && !currentReviewResult;
      ExternalHubModels.EventView last = null;
      ExternalHubModels.EventView lastStart = null;
      ExternalHubModels.EventView lastTerm = null;
      if (!resetPending) {
        for (ExternalHubModels.EventView e : all) {
          if (!name.equals(stageOf(e)) || isCodexMeter(e) || "usage".equals(e.type())) {
            continue;
          }
          if (!attemptScope.isBlank() && !attemptScope.equals(e.attemptId())) {
            continue;
          }
          if (last == null || e.time().compareTo(last.time()) >= 0) {
            last = e;
          }
          if (isStartEvent(e)
              && (lastStart == null || e.time().compareTo(lastStart.time()) >= 0)) {
            lastStart = e;
          }
          if (terminalEvent(e) && laterTerminal(e, lastTerm)) {
            lastTerm = e;
          }
        }
      }
      Sum acc = new Sum();
      for (ExternalHubModels.EventView e : finals) {
        if (name.equals(stageOf(e))) {
          add(acc, e.tokens()); // 阶段累计用量（含此前尝试）
        }
      }
      if (s.isMissingNode() && last == null) {
        continue;
      }
      String client = text(s, "client");
      String model = text(s, "model");
      String sessionId = text(s, "sessionId");
      String startedAt = text(s, "startedAt");
      String endedAt = text(s, "endedAt");
      Integer exit =
          s.path("exitCode").isNull() || s.path("exitCode").isMissingNode()
              ? null
              : s.path("exitCode").asInt();
      ExternalHubModels.TokenView tk = tokens(s.path("tokens"));
      String source = "";
      if (acc.rows > 0) {
        tk = view(acc, "阶段累计");
      }
      if (lastTerm != null) {
        if (client.isBlank()) {
          client = canonicalAgent(lastTerm.agent());
        }
        if (model.isBlank()) {
          model = lastTerm.model();
        }
        if (sessionId.isBlank()) {
          sessionId = lastTerm.sessionId();
        }
        if (endedAt.isBlank() && !partialGroupFinal(lastTerm)) {
          endedAt = lastTerm.time();
        }
        source = "import".equals(lastTerm.provenance()) ? "import" : "live";
      } else if (last != null) {
        if (client.isBlank()) {
          client = canonicalAgent(last.agent());
        }
        if (model.isBlank()) {
          model = last.model();
        }
        if (sessionId.isBlank()) {
          sessionId = last.sessionId();
        }
        source = "import".equals(last.provenance()) ? "import" : "live";
      }
      if (!client.isBlank()) {
        client = canonicalAgent(client);
      }
      boolean activeRunning =
          currentAttempt
              && ("running".equalsIgnoreCase(status)
                  || "running".equalsIgnoreCase(text(m, "state")));
      String startTime = lastStart == null ? "" : lastStart.time();
      if (activeRunning
          && !startedAt.isBlank()
          && (startTime.isBlank() || startedAt.compareTo(startTime) > 0)) {
        startTime = startedAt;
      }
      boolean doneStatus =
          "done".equalsIgnoreCase(status)
              || "completed".equalsIgnoreCase(status)
              || "success".equalsIgnoreCase(status)
              || "succeeded".equalsIgnoreCase(status)
              || "finished".equalsIgnoreCase(status);
      boolean manifestFailure =
          explicitFailureStatus(status) || explicitFailureStatus(text(m, "state"));
      boolean abnormalExit = exit != null && exit != 0;
      boolean newActivity =
          !activeRunning
              && !doneStatus
              && !startTime.isBlank()
              && (endedAt.isBlank() || startTime.compareTo(endedAt) > 0)
              && (lastTerm == null || startTime.compareTo(lastTerm.time()) > 0)
              && !manifestFailure
              && !abnormalExit
              && !currentReviewResult;
      if (activeRunning
          && (lastTerm == null
              || startTime.isBlank()
              || startTime.compareTo(lastTerm.time()) > 0
              || partialGroupFinal(lastTerm))) {
        // 真实新尝试不受旧终态约束；晚于开始的完整终态仍可结束阶段。
        newActivity = true;
      }
      if (last != null || activeRunning) {
        // 无活动尝试时，只有严格晚于既有结束且未受失败、异常退出和当前复核约束的开始能重开。
        if (newActivity && !(name.equals("review") && reviewPassed)) {
          status = "running";
        } else if (name.equals("review") && reviewPassed) {
          status = "done";
        } else if (explicitFailureStatus(status) || (lastTerm != null && badFinal(lastTerm))) {
          status = "failed";
        } else if (name.equals("review") && reviewChanges) {
          status = "changes-requested";
        } else if (!manifestStatusWins(status)) {
          if (lastTerm == null) {
            if (newActivity) {
              status = "running";
            } else if (!doneStatus) {
              status = "waiting";
            }
          } else if (doneStatus && !patchPresent) {
            // 无补丁的普通讨论不按终态正文猜测审核结论，也不因重发终态重开已完成阶段。
            status = "done";
          } else if (changesFinal(lastTerm)) {
            status = "changes-requested";
          } else if (okFinal(lastTerm)) {
            status = "done";
          } else {
            status = "waiting"; // 局部组或用量未知的终态不算全量完成
          }
        }
      } else if (name.equals("review") && reviewPassed && !explicitFailureStatus(status)) {
        status = "done";
      } else if (name.equals("review") && reviewChanges && !explicitFailureStatus(status)) {
        status = "changes-requested";
      } else if (status.isBlank()) {
        status = "pending";
      }
      if (exit != null
          && exit != 0
          && !newActivity
          && !(name.equals("review") && reviewPassed)) {
        status = "failed";
      }
      if (startedAt.isBlank() && last != null) {
        startedAt = lastStart == null ? last.time() : lastStart.time();
      }
      out.add(
          new ExternalHubModels.StageView(
              name,
              status,
              client,
              model,
              sessionId,
              attemptScope,
              startedAt,
              endedAt,
              exit,
              text(s, "terminal"),
              text(s, "reason"),
              tk,
              source,
              text(s, "reasonCode")));
    }
    return out;
  }

  private record AutonomyState(
      ExternalHubModels.AutonomyView view,
      String lastPatchSha256,
      String lastRequestCreatedAt,
      String pauseId) {}

  private ExternalHubModels.AutonomyView autonomy(String pid, String rid) {
    return autonomyState(pid, rid).view();
  }

  private AutonomyState autonomyState(String pid, String rid) {
    try {
      JsonNode n = readJson(safeResolve("autonomy", "state", pid, rid + ".json"));
      if (!pid.equals(text(n, "projectId")) || !rid.equals(text(n, "runId"))) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "调度状态不属于该运行");
      }
      return new AutonomyState(
          new ExternalHubModels.AutonomyView(
              true,
              text(n, "status"),
              text(n, "waitingOn"),
              text(n, "currentStage"),
              text(n.path("launch"), "action"),
              text(n, "reasonCode"),
              text(n, "route"),
              text(n, "pauseReason"),
              text(n, "updatedAt")),
          text(n, "lastPatchSha256"),
          text(n, "lastRequestCreatedAt"),
          text(n, "pauseId"));
    } catch (ResponseStatusException e) {
      return new AutonomyState(
          new ExternalHubModels.AutonomyView(false, "", "", "", "", "", "", "", ""), "", "", "");
    }
  }

  private static ExternalHubModels.AutonomyView viewOf(
      ExternalHubModels.AutonomyView base,
      String status,
      String waitingOn,
      String stage,
      String reasonCode,
      String detail) {
    return new ExternalHubModels.AutonomyView(
        true, status, waitingOn, stage, "", reasonCode, base.route(), detail, base.updatedAt());
  }

  private static boolean isOldPatchReviewPause(String reasonCode) {
    return "CHANGES_REQUESTED".equals(reasonCode)
        || "PATCH_INVALID".equals(reasonCode)
        || "RECEIPT_MISSING".equals(reasonCode)
        || "RECEIPT_STALE".equals(reasonCode)
        || "RECEIPT_INVALID".equals(reasonCode);
  }

  private static boolean hasPatchProblem(ExternalHubModels.Gate gate) {
    if (gate == null || gate.problems() == null) {
      return false;
    }
    for (String p : gate.problems()) {
      if (p != null && (p.startsWith("补丁") || p.contains("补丁产物") || p.contains("缺少补丁"))) {
        return true;
      }
    }
    return false;
  }

  private static String shortSha(String sha) {
    return sha.length() <= 12 ? sha : sha.substring(0, 12);
  }

  private static ExternalHubModels.AutonomyView reconcileAutonomyView(
      AutonomyState state,
      JsonNode m,
      Bundle bundle,
      List<ExternalHubModels.StageView> stages,
      String currentStage) {
    ExternalHubModels.AutonomyView autonomy = state.view();
    if (!autonomy.present()) {
      return autonomy;
    }
    String status = autonomy.status();
    if (!"awaiting_user".equals(status) && !"paused".equals(status)) {
      return autonomy;
    }
    String runningStage = "";
    boolean hasInterrupted = false;
    for (ExternalHubModels.StageView sv : stages) {
      if ("running".equalsIgnoreCase(sv.status())) {
        runningStage = sv.stage();
      } else if ("interrupted".equalsIgnoreCase(sv.status())) {
        hasInterrupted = true;
      }
    }
    JsonNode manifestStages = m.path("stages");
    for (String stageName : STAGES) {
      String st = text(manifestStages.path(stageName), "status");
      if ("running".equalsIgnoreCase(st) && runningStage.isBlank()) {
        runningStage = stageName;
      } else if ("interrupted".equalsIgnoreCase(st)) {
        hasInterrupted = true;
      }
    }
    boolean liveRunning = !text(m, "activeAttemptId").isBlank() || !runningStage.isBlank();
    boolean hasUnresolved = liveRunning || hasInterrupted;
    String activeStage =
        !runningStage.isBlank()
            ? runningStage
            : STAGES.contains(text(m, "currentStage")) ? text(m, "currentStage") : currentStage;
    boolean gatePassReady =
        !hasUnresolved
            && bundle.gate().ready()
            && !bundle.gate().blocked()
            && (bundle.gate().problems() == null || bundle.gate().problems().isEmpty())
            && currentReviewPassed(bundle);
    ArtifactRef latestPatch = latest(m, "patch");
    String verifiedPatchSha = bundle.gate().patchSha256();
    String lastPatchSha = state.lastPatchSha256();
    boolean validNewPatch =
        !lastPatchSha.isBlank()
            && !verifiedPatchSha.isBlank()
            && latestPatch != null
            && verifiedPatchSha.equals(latestPatch.sha256())
            && !hasPatchProblem(bundle.gate())
            && !lastPatchSha.equals(verifiedPatchSha);
    JsonNode reviewStage = manifestStages.path("review");
    boolean reviewPending =
        !hasUnresolved
            && "in_progress".equalsIgnoreCase(text(m, "state"))
            && "pending".equalsIgnoreCase(text(reviewStage, "status"))
            && text(reviewStage, "attemptId").isBlank()
            && !currentReview(bundle);

    if ("awaiting_user".equals(status)) {
      if (gatePassReady) {
        return autonomy;
      }
      if (liveRunning) {
        return viewOf(
            autonomy, "stale", "", activeStage, "LIVE_RUNNING", "本机已有进行中的阶段尝试，原待审批调度状态已过时；未自动触发自主调度");
      }
      if (reviewPending) {
        String detailText =
            validNewPatch
                ? "本机已登记新补丁（摘要 " + shortSha(verifiedPatchSha) + "），复核待开始；原待审批调度状态已过时，未自动触发自主调度"
                : "当前补丁复核待开始，原待审批调度状态已过时；未自动触发自主调度";
        return viewOf(autonomy, "stale", "", "review", "NEW_PATCH_PENDING", detailText);
      }
      return viewOf(
          autonomy, "stale", "", currentStage, "GATE_NOT_READY", "当前审批闸门未就绪，原待审批调度状态已过时；请以当前补丁与复核状态为准");
    }

    if (!autonomy.action().isEmpty()
        || !isOldPatchReviewPause(autonomy.reasonCode())
        || !validNewPatch) {
      return autonomy;
    }
    if (liveRunning) {
      return viewOf(
          autonomy,
          "stale",
          "",
          activeStage,
          "LIVE_RUNNING",
          "本机正在执行新补丁（摘要 " + shortSha(verifiedPatchSha) + "）阶段尝试，原旧补丁暂停状态已过时；未自动触发自主调度");
    }
    if (gatePassReady) {
      return viewOf(
          autonomy,
          "awaiting_user",
          "user",
          "review",
          "WAITING_APPROVAL",
          "新补丁（摘要 " + shortSha(verifiedPatchSha) + "）已通过独立复核与审批闸门校验，等待人工审批；原旧补丁暂停状态已过时");
    }
    if (reviewPending) {
      return viewOf(
          autonomy,
          "stale",
          "",
          "review",
          "NEW_PATCH_PENDING",
          "本机已登记新补丁（摘要 " + shortSha(verifiedPatchSha) + "），复核待开始；原旧补丁暂停状态已过时，未自动触发自主调度");
    }
    return autonomy;
  }

  List<ExternalHubModels.EventView> listAllEventsReadOnly(String pid, String rid) {
    requireEnabled();
    checkProjectAccess(pid);
    Path runDir = safeResolve("projects", pid, "runs", rid);
    eventsTruncated.set(Boolean.FALSE);
    try {
      return events(runDir, pid, rid);
    } finally {
      eventsTruncated.remove();
    }
  }

  public ExternalHubModels.RunDetail detail(String pid, String rid, String after) {
    requireEnabled();
    checkProjectAccess(pid);
    Path runDir;
    try {
      runDir = safeResolve("projects", pid, "runs", rid);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new ResponseStatusException(
            HttpStatus.NOT_FOUND, "工单不存在、已过期或不属于项目 " + pid);
      }
      throw e;
    }
    JsonNode m = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(m, pid, rid);

    List<ExternalHubModels.ArtifactView> artifacts = new ArrayList<>();
    for (JsonNode a : m.path("artifacts")) {
      artifacts.add(
          new ExternalHubModels.ArtifactView(
              text(a, "kind"),
              text(a, "sha256"),
              text(a, "file"),
              text(a, "stage"),
              text(a, "label"),
              a.path("bytes").asLong(0),
              text(a, "createdAt")));
    }

    eventsTruncated.set(Boolean.FALSE);
    List<ExternalHubModels.EventView> all;
    boolean incompleteRecords;
    try {
      all = events(runDir, pid, rid);
      incompleteRecords = Boolean.TRUE.equals(eventsTruncated.get());
    } finally {
      eventsTruncated.remove();
    }
    List<ExternalHubModels.EventView> finals =
        ExternalUsageLedgerBuilder.knownFinalEvents(pid, rid, all);
    Bundle bundle = review(runDir, m, all);
    boolean reviewPassed = currentReviewPassed(bundle);
    boolean reviewChanges = currentReviewChanges(bundle);
    List<ExternalHubModels.StageView> stages =
        deriveStages(m, all, finals, reviewPassed, reviewChanges);
    List<ExternalHubModels.DecisionView> decisionViews =
        decisions(
            pid,
            rid,
            bundle.gate().patchSha256(),
            bundle.gate().reviewSha256(),
            bundle.gate().ready());
    String decidedState = decisionState(decisionViews);

    ExternalHubModels.ProjectView project = new ExternalHubModels.ProjectView(pid, pid, "");
    for (ExternalHubModels.ProjectView p : listProjects()) {
      if (p.projectId().equals(pid)) {
        project = p;
        break;
      }
    }

    ExternalHubModels.EventView tail = null;
    for (ExternalHubModels.EventView e : all) {
      if ("usage".equals(e.type())
          || isCodexMeter(e)
          || (!isStartEvent(e) && !terminalEvent(e))
          || !STAGES.contains(stageOf(e))) {
        continue;
      }
      if (tail == null) {
        tail = e;
        continue;
      }
      int byTime = e.time().compareTo(tail.time());
      if (byTime > 0
          || (byTime == 0
              && terminalEvent(e)
              && (!terminalEvent(tail) || laterTerminal(e, tail)))) {
        tail = e;
      }
    }

    // 当前摘要已有有效决定时显示决定结果；其余状态与列表共用同一推导。
    String state = runState(m, bundle, decidedState, stages, tail);

    // 当前阶段只跟随最近的有效业务阶段，单纯调度计量不能覆盖开发或复核阶段。
    String currentStage = tail == null ? text(m, "currentStage") : stageOf(tail);
    if (!STAGES.contains(currentStage) && !stages.isEmpty()) {
      currentStage = stages.get(stages.size() - 1).stage();
    }

    String cursor =
        all.isEmpty()
            ? ""
            : all.get(all.size() - 1).time() + "|" + all.get(all.size() - 1).eventId();

    // 始终返回完整事件列表：晚到且时间早于游标的事件不会被漏掉，前端按 eventId 去重。
    AutonomyState autonomyState = autonomyState(pid, rid);
    ExternalHubModels.AutonomyView autonomy = autonomyState.view();
    String waitingOn;
    if (!decidedState.isEmpty()) {
      waitingOn = "";
      if (autonomy.present()) {
        String autonomyDetail =
            "USER_DECIDED".equals(autonomy.reasonCode()) && !autonomy.detail().isBlank()
                ? autonomy.detail()
                : "当前补丁与复核已有用户最终决定（" + decidedState + "），自主调度不再执行";
        autonomy =
            viewOf(autonomy, decidedState, "", autonomy.currentStage(), "USER_DECIDED", autonomyDetail);
      }
    } else if (autonomy.present()) {
      autonomy = reconcileAutonomyView(autonomyState, m, bundle, stages, currentStage);
      waitingOn =
          !autonomy.waitingOn().isBlank()
              ? autonomy.waitingOn()
              : "stale".equals(autonomy.status())
                  ? ""
                  : bundle.gate().ready() || "awaiting-approval".equals(state) ? "user" : "";
    } else {
      waitingOn = bundle.gate().ready() || "awaiting-approval".equals(state) ? "user" : "";
    }
    boolean archived = isRunArchivedReadOnly(pid, rid, m, bundle, decidedState, state);
    ResolvedBudget resolvedBudget = resolveEffectiveBudgetConfig(pid, rid, m);
    Long budgetLimit;
    if (resolvedBudget.config() != null) {
      budgetLimit = Long.valueOf(resolvedBudget.config().softLimitTokens());
    } else {
      budgetLimit = readOptionalBudgetTokens(m);
    }
    ExternalHubModels.UsageView usage =
        ExternalUsageLedgerBuilder.buildSingleUsage(
            new ExternalUsageLedgerBuilder.RunInput(
                pid,
                rid,
                text(m, "title"),
                false,
                archived,
                incompleteRecords,
                budgetLimit,
                stages,
                all));
    JsonNode rawAutonomyState = readRawAutonomyState(pid, rid);
    JsonNode projectJson = readProjectRecord(pid).orElse(null);
    boolean readOnly = isReadOnlyProject(pid, projectJson, "");
    boolean explicitReadOnly = isExplicitReadOnlyProject(projectJson);
    ExternalHubModels.BudgetSnapshot budgetSnapshot =
        evaluateBudgetSnapshotInternal(
            pid,
            rid,
            m,
            resolvedBudget,
            usage.ledger(),
            rawAutonomyState,
            autonomy,
            stages,
            all,
            decidedState,
            projectJson,
            "");
    ExternalHubModels.RecoveryView recovery =
        ExternalRecoveryEvaluator.evaluate(
            pid,
            rid,
            m,
            rawAutonomyState,
            autonomy,
            stages,
            all,
            bundle.gate(),
            bundle.review(),
            decisionViews,
            state,
            new ExternalRecoveryEvaluator.RuntimeContext(
                readOnly,
                false,
                false,
                false,
                false,
                ExternalBudgetEvaluator.isStageAllowed(
                    budgetSnapshot,
                    autonomy.present() && !autonomy.currentStage().isBlank()
                        ? autonomy.currentStage()
                        : currentStage)));
    return new ExternalHubModels.RunDetail(
        project,
        summary(pid, rid, m, state, currentStage),
        text(m, "brief"),
        stages,
        all,
        artifacts,
        bundle.diff(),
        bundle.review(),
        bundle.gate(),
        decisionViews,
        cursor,
        "/external.html?project=" + pid + "&run=" + rid,
        all.size(),
        usage,
        autonomy,
        waitingOn,
        recovery,
        budgetSnapshot,
        explicitReadOnly);
  }

  private record ResolvedBudget(
      ExternalBudgetStore.BudgetRecord config, boolean inheritedFromParent) {}

  private ResolvedBudget resolveEffectiveBudgetConfig(String pid, String rid, JsonNode manifest) {
    Optional<ExternalBudgetStore.BudgetRecord> own = budgetStore.read(pid, rid);
    if (own.isPresent()) {
      return new ResolvedBudget(own.get(), false);
    }
    String parentRunId = text(manifest, "parentRunId").trim();
    if (!parentRunId.isEmpty()
        && !parentRunId.equals(rid)
        && UUID_RE.matcher(parentRunId).matches()) {
      Optional<ExternalBudgetStore.BudgetRecord> parentCfg = budgetStore.read(pid, parentRunId);
      if (parentCfg.isPresent()
          && parentCfg.get().includeLinkedRevisions()
          && !isRunDecidedReadOnly(pid, parentRunId)) {
        return new ResolvedBudget(parentCfg.get(), true);
      }
    }
    return new ResolvedBudget(null, false);
  }

  private boolean isRunDecidedReadOnly(String pid, String rid) {
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      JsonNode m = readJson(safeChild(runDir, "manifest.json"));
      checkOwnership(m, pid, rid);
      String st = text(m, "state");
      if ("approved".equalsIgnoreCase(st) || "rejected".equalsIgnoreCase(st)) {
        return true;
      }
      Bundle b = review(runDir, m, null, false, true);
      List<ExternalHubModels.DecisionView> dvs =
          decisions(
              pid,
              rid,
              b.gate().patchSha256(),
              b.gate().reviewSha256(),
              b.gate().ready());
      return !decisionState(dvs).isEmpty();
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  private ExternalHubModels.UsageLedger buildLinkedBudgetLedger(
      String pid,
      String rootRunId,
      String currentRunId,
      ExternalUsageLedgerBuilder.RunInput currentRunInput) {
    try {
      Path runsDir = safeResolve("projects", pid, "runs");
      Map<String, JsonNode> manifests = new LinkedHashMap<>();
      List<String> childIds = new ArrayList<>();
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
        for (Path dirPath : ds) {
          String candidate = dirPath.getFileName().toString();
          if (!ID.matcher(candidate).matches()
              || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
            continue;
          }
          try {
            JsonNode manifest = readJson(safeChild(dirPath, "manifest.json"));
            checkOwnership(manifest, pid, candidate);
            manifests.put(candidate, manifest);
            if (rootRunId.equals(text(manifest, "parentRunId")) && !rootRunId.equals(candidate)) {
              childIds.add(candidate);
            }
          } catch (RuntimeException ignored) {
            // 忽略无关损坏 run
          }
        }
      }
      childIds.sort(
          Comparator.comparing((String id) -> text(manifests.get(id), "createdAt"))
              .thenComparing(id -> id));
      List<ExternalUsageLedgerBuilder.RunInput> inputs = new ArrayList<>();
      ExternalUsageLedgerBuilder.RunInput rootInput =
          rootRunId.equals(currentRunId) && currentRunInput != null
              ? currentRunInput
              : readRunInputForBudget(pid, rootRunId, false);
      if (rootInput == null) {
        return null;
      }
      inputs.add(rootInput);
      Set<String> visited = new java.util.HashSet<>();
      visited.add(rootRunId);
      for (String cid : childIds) {
        if (!visited.add(cid)) {
          continue;
        }
        ExternalUsageLedgerBuilder.RunInput childInput =
            cid.equals(currentRunId) && currentRunInput != null
                ? new ExternalUsageLedgerBuilder.RunInput(
                    currentRunInput.projectId(),
                    currentRunInput.runId(),
                    currentRunInput.runTitle(),
                    true,
                    currentRunInput.archived(),
                    currentRunInput.incompleteRecords(),
                    currentRunInput.budgetLimitTokens(),
                    currentRunInput.stages(),
                    currentRunInput.events())
                : readRunInputForBudget(pid, cid, true);
        if (childInput != null) {
          inputs.add(childInput);
        }
      }
      return ExternalUsageLedgerBuilder.buildGroupUsage(inputs).ledger();
    } catch (Exception ignored) {
      return null;
    }
  }

  private ExternalUsageLedgerBuilder.RunInput readRunInputForBudget(
      String pid, String rid, boolean isChildRun) {
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      JsonNode m = readJson(safeChild(runDir, "manifest.json"));
      checkOwnership(m, pid, rid);
      eventsTruncated.set(Boolean.FALSE);
      List<ExternalHubModels.EventView> all;
      boolean incomplete;
      try {
        all = events(runDir, pid, rid);
        incomplete = Boolean.TRUE.equals(eventsTruncated.get());
      } finally {
        eventsTruncated.remove();
      }
      List<ExternalHubModels.EventView> finals =
          ExternalUsageLedgerBuilder.knownFinalEvents(pid, rid, all);
      Bundle b = review(runDir, m, all, false, true);
      List<ExternalHubModels.StageView> stgs =
          deriveStages(m, all, finals, currentReviewPassed(b), currentReviewChanges(b));
      return new ExternalUsageLedgerBuilder.RunInput(
          pid, rid, text(m, "title"), isChildRun, false, incomplete, null, stgs, all);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private ExternalHubModels.BudgetSnapshot evaluateBudgetSnapshotInternal(
      String pid,
      String rid,
      JsonNode manifest,
      ResolvedBudget resolved,
      ExternalHubModels.UsageLedger singleLedger,
      JsonNode rawAutonomyState,
      ExternalHubModels.AutonomyView autonomy,
      List<ExternalHubModels.StageView> stages,
      List<ExternalHubModels.EventView> events,
      String decidedState,
      JsonNode projectJson,
      String autonomyAllowedProject) {
    boolean readOnly = isReadOnlyProject(pid, projectJson, autonomyAllowedProject);
    String manifestState = text(manifest, "state");
    boolean decided =
        !decidedState.isEmpty()
            || "approved".equalsIgnoreCase(manifestState)
            || "rejected".equalsIgnoreCase(manifestState);
    boolean writable = !readOnly && !decided;
    String writeBlockedReason = "";
    if (readOnly) {
      writeBlockedReason = "历史附加或只读项目不开放预算写入";
    } else if (decided) {
      writeBlockedReason = "已审批或已决定工单不开放预算写入";
    }
    ExternalHubModels.UsageLedger effectiveLedger = singleLedger;
    if (resolved.config() != null && resolved.config().includeLinkedRevisions()) {
      boolean incomplete =
          singleLedger != null
              && singleLedger.reconciliation() != null
              && singleLedger.reconciliation().incompleteRecords();
      ExternalUsageLedgerBuilder.RunInput curInput =
          new ExternalUsageLedgerBuilder.RunInput(
              pid,
              rid,
              text(manifest, "title"),
              false,
              false,
              incomplete,
              resolved.config().softLimitTokens(),
              stages,
              events);
      ExternalHubModels.UsageLedger groupLedger =
          buildLinkedBudgetLedger(pid, resolved.config().runId(), rid, curInput);
      if (groupLedger != null) {
        effectiveLedger = groupLedger;
      }
    }
    return ExternalBudgetEvaluator.evaluate(
        new ExternalBudgetEvaluator.EvalInput(
            pid,
            rid,
            resolved.config(),
            resolved.inheritedFromParent(),
            writable,
            writeBlockedReason,
            effectiveLedger,
            manifest,
            rawAutonomyState,
            autonomy,
            stages,
            events));
  }

  /** 只读获取单工单可追溯软预算快照（不修改任何状态或额度）。 */
  public ExternalHubModels.BudgetSnapshot budgetSnapshot(
      String pid, String rid, String autonomyAllowedProject) {
    ExternalHubModels.RunDetail d = detail(pid, rid, null);
    return budgetSnapshotForDetail(d, autonomyAllowedProject);
  }

  ExternalHubModels.BudgetSnapshot budgetSnapshotForDetail(
      ExternalHubModels.RunDetail detail, String autonomyAllowedProject) {
    if (detail == null || detail.project() == null || detail.run() == null) {
      return null;
    }
    String pid = detail.project().projectId();
    String rid = detail.run().runId();
    JsonNode manifest = readManifestReadOnly(pid, rid);
    JsonNode rawState = readRawAutonomyState(pid, rid);
    JsonNode projectJson = readProjectRecord(pid).orElse(null);
    String decidedState = decisionState(detail.decisions() == null ? List.of() : detail.decisions());
    ResolvedBudget resolved = resolveEffectiveBudgetConfig(pid, rid, manifest);
    ExternalHubModels.UsageLedger singleLedger =
        detail.usage() == null ? null : detail.usage().ledger();
    return evaluateBudgetSnapshotInternal(
        pid,
        rid,
        manifest,
        resolved,
        singleLedger,
        rawState,
        detail.autonomy(),
        detail.stages(),
        detail.events(),
        decidedState,
        projectJson,
        autonomyAllowedProject);
  }

  /** 单工单软预算显式调整（绝对值 + 乐观锁 expectedVersion + 变更依据 + 仅当前单生效）。 */
  public ExternalHubModels.BudgetSnapshot updateBudget(
      String pid,
      String rid,
      ExternalHubModels.BudgetUpdateRequest req,
      String autonomyAllowedProject) {
    requireEnabled();
    checkProjectAccess(pid);
    if (rid == null || !ID.matcher(rid).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非法工单标识");
    }
    JsonNode projectJson = readProjectRecord(pid).orElse(null);
    if (isReadOnlyProject(pid, projectJson, autonomyAllowedProject)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "历史附加或只读项目不开放预算写入");
    }
    if (req == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少预算调整参数");
    }
    if (req.softLimitTokens() == null
        || req.softLimitTokens() <= 0L
        || req.softLimitTokens() > ExternalBudgetStore.MAX_BUDGET_TOKENS) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "本单软上限必须为正整数（Token）");
    }
    long softLimit = req.softLimitTokens();
    long reviewReserve = req.reviewReserveTokens() == null ? 0L : req.reviewReserveTokens();
    if (reviewReserve < 0L || reviewReserve > softLimit) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "复核预留额度必须介于 0 与本单软上限之间");
    }
    if (req.expectedVersion() == null || req.expectedVersion() < 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少有效的预算版本号，请刷新后重试");
    }
    int expectedVersion = req.expectedVersion();
    String reason = ExternalBudgetStore.normalizeReason(req.reason());

    budgetStore.withRunLock(
        pid,
        rid,
        () -> {
          Path runDir;
          try {
            runDir = safeResolve("projects", pid, "runs", rid);
          } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
              throw new ResponseStatusException(
                  HttpStatus.NOT_FOUND, "工单不存在或不属于项目 " + pid);
            }
            throw e;
          }
          JsonNode m = readJson(safeChild(runDir, "manifest.json"));
          checkOwnership(m, pid, rid);
          String manifestState = text(m, "state");
          Bundle b = review(runDir, m, null, false, true);
          List<ExternalHubModels.DecisionView> dvs =
              decisions(
                  pid,
                  rid,
                  b.gate().patchSha256(),
                  b.gate().reviewSha256(),
                  b.gate().ready());
          if ("approved".equalsIgnoreCase(manifestState)
              || "rejected".equalsIgnoreCase(manifestState)
              || !decisionState(dvs).isEmpty()) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT, "已审批或已决定工单不开放预算写入");
          }

          Optional<ExternalBudgetStore.BudgetRecord> existingOpt =
              budgetStore.readForWrite(pid, rid);
          int currentVersion = existingOpt.map(ExternalBudgetStore.BudgetRecord::version).orElse(0);
          if (expectedVersion != currentVersion) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "本单预算已被更新（当前版本 v"
                    + currentVersion
                    + "），已阻止旧页面或并发重复修改；请刷新核对最新额度后再保存");
          }

          boolean includeScheduling =
              req.includeScheduling() != null
                  ? req.includeScheduling()
                  : existingOpt
                      .map(ExternalBudgetStore.BudgetRecord::includeScheduling)
                      .orElse(false);
          boolean includeLinked =
              req.includeLinkedRevisions() != null
                  ? req.includeLinkedRevisions()
                  : existingOpt
                      .map(ExternalBudgetStore.BudgetRecord::includeLinkedRevisions)
                      .orElse(false);

          if (existingOpt.isPresent()) {
            ExternalBudgetStore.BudgetRecord prev = existingOpt.get();
            if (prev.softLimitTokens() == softLimit
                && prev.reviewReserveTokens() == reviewReserve
                && prev.includeScheduling() == includeScheduling
                && prev.includeLinkedRevisions() == includeLinked) {
              throw new ResponseStatusException(
                  HttpStatus.CONFLICT, "本单预算数值与当前配置一致，未产生变更");
            }
          }

          int nextVersion = currentVersion + 1;
          String scope = ExternalBudgetStore.scopeFor(includeLinked);
          String now = Instant.now().toString();
          List<ExternalHubModels.BudgetHistoryEntry> history = new ArrayList<>();
          if (existingOpt.isPresent() && existingOpt.get().history() != null) {
            history.addAll(existingOpt.get().history());
          }
          history.add(
              new ExternalHubModels.BudgetHistoryEntry(
                  nextVersion,
                  now,
                  "local-user",
                  "web",
                  scope,
                  existingOpt.map(ExternalBudgetStore.BudgetRecord::softLimitTokens).orElse(null),
                  softLimit,
                  existingOpt.map(ExternalBudgetStore.BudgetRecord::reviewReserveTokens).orElse(null),
                  reviewReserve,
                  includeScheduling,
                  includeLinked,
                  reason));

          budgetStore.write(
              new ExternalBudgetStore.BudgetRecord(
                  ExternalBudgetStore.SCHEMA_VERSION,
                  pid,
                  rid,
                  scope,
                  softLimit,
                  reviewReserve,
                  includeScheduling,
                  includeLinked,
                  nextVersion,
                  now,
                  List.copyOf(history)));
          return null;
        });

    return budgetSnapshot(pid, rid, autonomyAllowedProject);
  }

  /** 仅用于队列任务显式声明软预算后首次派发到单个新工单时初始化；绝不覆盖已有配置或跨单继承。 */
  void initQueueRunSoftBudgetIfAbsent(
      String pid,
      String rid,
      long softLimitTokens,
      long reviewReserveTokens,
      boolean includeScheduling,
      String queueTaskId) {
    if (!budgetStore.isAvailable()
        || softLimitTokens <= 0L
        || softLimitTokens > ExternalBudgetStore.MAX_BUDGET_TOKENS
        || reviewReserveTokens < 0L
        || reviewReserveTokens > softLimitTokens) {
      return;
    }
    budgetStore.withRunLock(
        pid,
        rid,
        () -> {
          if (budgetStore.read(pid, rid).isPresent()) {
            return null;
          }
          String now = Instant.now().toString();
          String scope = ExternalBudgetStore.SCOPE_SINGLE_RUN;
          String reason =
              "队列任务 " + (queueTaskId == null ? "" : queueTaskId.trim()) + " 显式声明本单软上限与复核预留";
          List<ExternalHubModels.BudgetHistoryEntry> history =
              List.of(
                  new ExternalHubModels.BudgetHistoryEntry(
                      1,
                      now,
                      "queue-dispatch",
                      "queue",
                      scope,
                      null,
                      softLimitTokens,
                      null,
                      reviewReserveTokens,
                      includeScheduling,
                      false,
                      reason));
          budgetStore.write(
              new ExternalBudgetStore.BudgetRecord(
                  ExternalBudgetStore.SCHEMA_VERSION,
                  pid,
                  rid,
                  scope,
                  softLimitTokens,
                  reviewReserveTokens,
                  includeScheduling,
                  false,
                  1,
                  now,
                  history));
          return null;
        });
  }

  private boolean isRunArchivedReadOnly(
      String pid,
      String rid,
      JsonNode m,
      Bundle bundle,
      String decidedState,
      String state) {
    Optional<ExternalInboxArchiveStore.ArchiveRecord> loaded = archiveStore.read(pid, rid);
    if (loaded.isEmpty()) {
      return false;
    }
    ExternalInboxArchiveStore.ArchiveRecord rec = loaded.get();
    if (!pid.equals(rec.projectId())
        || !rid.equals(rec.runId())
        || !"attention".equals(rec.originalBucket())) {
      return false;
    }
    if (!decidedState.isEmpty()
        || bundle.gate().ready()
        || "running".equalsIgnoreCase(state)
        || !text(m, "activeAttemptId").isBlank()) {
      return false;
    }
    try {
      Path runDir = safeResolve("projects", pid, "runs", rid);
      InboxEvaluation eval = evaluateInboxItem(findProjectView(pid), rid, runDir);
      return isValidArchive(eval, rec);
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  private static Long readOptionalBudgetTokens(JsonNode m) {
    if (m == null) {
      return null;
    }
    JsonNode v = m.path("budgetTokens");
    if (v.isIntegralNumber() && v.asLong(-1L) >= 0L) {
      return v.asLong();
    }
    return null;
  }

  // ---------- 同项目单层主/子任务只读汇总 ----------

  private static ExternalHubModels.AggregateRun aggregateRun(ExternalHubModels.RunDetail d) {
    return new ExternalHubModels.AggregateRun(d.run(), d.gate(), d.url() + "#approval", d.eventsTotal());
  }

  private static ExternalUsageLedgerBuilder.RunInput toLedgerInput(
      ExternalHubModels.RunDetail detail, boolean isChildRun) {
    ExternalHubModels.UsageLedger existing =
        detail.usage() == null ? null : detail.usage().ledger();
    boolean archived =
        existing != null
            && existing.entries() != null
            && existing.entries().stream().anyMatch(ExternalHubModels.UsageTraceEntry::archived);
    boolean incomplete =
        existing != null
            && existing.reconciliation() != null
            && existing.reconciliation().incompleteRecords();
    Long budgetLimit =
        existing != null && existing.budget() != null && existing.budget().configured()
            ? existing.budget().limitTokens()
            : null;
    return new ExternalUsageLedgerBuilder.RunInput(
        detail.project() == null ? "" : detail.project().projectId(),
        detail.run().runId(),
        detail.run().title(),
        isChildRun,
        archived,
        incomplete,
        budgetLimit,
        detail.stages(),
        detail.events());
  }

  public ExternalHubModels.RunAggregate aggregate(String pid, String rid) {
    ExternalHubModels.RunDetail selected = detail(pid, rid, "");
    List<String> warnings = new ArrayList<>();
    Map<String, JsonNode> manifests = new LinkedHashMap<>();
    List<String> childIds = new ArrayList<>();
    Path runsDir = safeResolve("projects", pid, "runs");
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(runsDir)) {
      for (Path dirPath : ds) {
        String candidate = dirPath.getFileName().toString();
        if (!ID.matcher(candidate).matches()
            || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        try {
          JsonNode manifest = readJson(safeChild(dirPath, "manifest.json"));
          checkOwnership(manifest, pid, candidate);
          manifests.put(candidate, manifest);
          if (rid.equals(text(manifest, "parentRunId")) && !rid.equals(candidate)) {
            childIds.add(candidate);
          } else if (rid.equals(candidate) && rid.equals(text(manifest, "parentRunId"))) {
            warnings.add("主任务不能指向自身，已忽略这条坏关联");
          }
        } catch (RuntimeException e) {
          if (rid.equals(candidate)) {
            throw e;
          }
          // 与现有列表一致，忽略无关的损坏 run；已识别的直接子任务在 detail 读取时单独降级。
        }
      }
    } catch (IOException e) {
      warnings.add("关联清单目录不可读，仅显示当前任务");
    }
    childIds.sort(
        Comparator.comparing((String id) -> text(manifests.get(id), "createdAt")).thenComparing(id -> id));
    if (!childIds.isEmpty() && selected.run().parentRunId() != null && !selected.run().parentRunId().isBlank()) {
      warnings.add("当前工单同时具有主任务与子任务，已按单层视图截断更深层关系");
    }

    // 只沿直接子边读取一次；visited 使手工成环或多层清单不会递归、死循环或重复计量。
    Set<String> visited = new java.util.HashSet<>();
    visited.add(rid);
    List<ExternalHubModels.AggregateRun> runs = new ArrayList<>();
    List<ExternalUsageLedgerBuilder.RunInput> ledgerInputs = new ArrayList<>();
    List<ExternalHubModels.AggregateEvent> timeline = new ArrayList<>();
    runs.add(aggregateRun(selected));
    ledgerInputs.add(toLedgerInput(selected, false));
    for (ExternalHubModels.EventView e : selected.events()) {
      timeline.add(new ExternalHubModels.AggregateEvent(rid, e));
    }
    for (String childId : childIds) {
      if (!visited.add(childId)) {
        warnings.add("子任务 " + childId + " 形成回环，已截断该边");
        continue;
      }
      try {
        ExternalHubModels.RunDetail child = detail(pid, childId, "");
        runs.add(aggregateRun(child));
        ledgerInputs.add(toLedgerInput(child, true));
        for (ExternalHubModels.EventView e : child.events()) {
          timeline.add(new ExternalHubModels.AggregateEvent(childId, e));
        }
        for (Map.Entry<String, JsonNode> entry : manifests.entrySet()) {
          if (childId.equals(text(entry.getValue(), "parentRunId"))) {
            warnings.add("检测到多层关联，仅汇总当前主任务与直接子任务；" + entry.getKey() + " 未并入");
            break;
          }
        }
      } catch (RuntimeException e) {
        warnings.add("子任务 " + childId + " 不可读，已从汇总跳过");
      }
    }

    // 父链只用于诊断，不向上合并；正常子任务仍可打开自己的原页面并返回主任务。
    Set<String> chain = new java.util.HashSet<>();
    chain.add(rid);
    String parent = selected.run().parentRunId();
    while (parent != null && !parent.isBlank()) {
      if (!UUID_RE.matcher(parent).matches()) {
        warnings.add("主任务标识损坏，已忽略向上关联");
        break;
      }
      if (!chain.add(parent)) {
        warnings.add("检测到 parentRunId 回环，已截断向上关联");
        break;
      }
      JsonNode parentManifest = manifests.get(parent);
      if (parentManifest == null) {
        warnings.add("主任务不存在或不可读，已忽略向上关联");
        break;
      }
      String next = text(parentManifest, "parentRunId");
      if (!next.isBlank() && chain.contains(next)) {
        warnings.add("检测到 parentRunId 回环，已截断向上关联");
        break;
      }
      if (!next.isBlank()) {
        warnings.add("检测到多层 parentRunId，仅保留当前层级的汇总");
        break;
      }
      parent = next;
    }
    return new ExternalHubModels.RunAggregate(
        selected.run(), runs, timeline, ExternalUsageLedgerBuilder.buildGroupUsage(ledgerInputs), warnings);
  }

  // ---------- 审批 ----------

  public ExternalHubModels.DecisionView decide(
      String pid, String rid, ExternalHubModels.DecisionRequest req) {
    requireEnabled();
    checkProjectAccess(pid);
    if (req == null || req.decision() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 decision");
    }
    String decision = req.decision().trim();
    if (!decision.equals("approve") && !decision.equals("reject")) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "decision 必须是 approve 或 reject");
    }
    if (!Boolean.TRUE.equals(req.acknowledged())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "必须显式确认摘要");
    }
    if (req.patchSha256() == null || req.reviewSha256() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少完整摘要");
    }
    String note = req.note() == null ? "" : req.note().trim();
    if (note.length() > 500) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "意见过长");
    }

    // 服务端重新核对真实补丁与回执，确认期间被替换即拒绝。
    Path runDir = safeResolve("projects", pid, "runs", rid);
    JsonNode m = readJson(safeChild(runDir, "manifest.json"));
    checkOwnership(m, pid, rid);
    Bundle bundle = review(runDir, m);
    ExternalHubModels.Gate gate = bundle.gate();
    if (!gate.ready()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "当前不满足审批条件：" + String.join("；", gate.problems()));
    }
    if (!gate.patchSha256().equals(req.patchSha256())
        || !gate.reviewSha256().equals(req.reviewSha256())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "摘要已变化，请重新核对后再提交");
    }

    // 确定性文件名 + 不可覆盖写入：同一项目/运行/补丁/复核组合只会有第一份意见。
    String id =
        sha256(
            (pid + "\n" + rid + "\n" + gate.patchSha256() + "\n" + gate.reviewSha256())
                .getBytes(StandardCharsets.UTF_8));
    String createdAt = Instant.now().toString();
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("version", 1);
    doc.put("namespace", "external");
    doc.put("decisionId", id);
    doc.put("projectId", pid);
    doc.put("runId", rid);
    doc.put("decision", decision);
    doc.put("note", note);
    doc.put("patchSha256", gate.patchSha256());
    doc.put("reviewSha256", gate.reviewSha256());
    doc.put("createdAt", createdAt);
    doc.put("operator", "local-user");

    Path dirPath = safeResolveCreate("decisions", pid, rid);
    Path target = dirPath.resolve(id + ".json");
    try {
      Files.writeString(
          target,
          mapper.writeValueAsString(doc) + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE);
      try {
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
      } catch (Exception ignored) {
        // 非 POSIX 文件系统忽略
      }
    } catch (java.nio.file.FileAlreadyExistsException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "该摘要组合已有决定，不可覆盖");
    } catch (IOException e) {
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入决定失败");
    }
    if (!target.startsWith(root)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "越界写入");
    }
    return new ExternalHubModels.DecisionView(
        id, decision, note, gate.patchSha256(), gate.reviewSha256(), createdAt, true);
  }
}
